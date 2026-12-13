package dtv.mobile.sync

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import dtv.mobile.util.AppLog
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.call
import io.ktor.server.application.install
import io.ktor.server.cio.CIO
import io.ktor.server.engine.ApplicationEngine
import io.ktor.server.engine.embeddedServer
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.plugins.origin
import io.ktor.server.response.respond
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import io.ktor.serialization.kotlinx.json.json
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Collections
import java.util.Locale
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

private const val NSD_SERVICE_TYPE = "_dtv-lan-sync._tcp."

// 单次 mDNS 解析的超时：NsdManager 只允许串行解析，某个服务卡住不能堵死后面所有设备。
private const val NSD_RESOLVE_TIMEOUT_MS = 1_500L

// 配对码字符集：去掉容易看错的 0/O/1/I，长度 8（32^8 ≈ 40 bit）。
private const val TOKEN_ALPHABET = "23456789ABCDEFGHJKLMNPQRSTUVWXYZ"
private const val TOKEN_LENGTH = 8

private val serverJson = Json {
  ignoreUnknownKeys = true
  isLenient = true
}

private data class RunningServer(
  val engine: ApplicationEngine,
  val payload: LanSyncPayload,
  val token: String,
  val port: Int,
  val hosts: List<String>,
  val nsdManager: NsdManager,
  val registrationListener: NsdManager.RegistrationListener?,
)

private object AndroidLanSyncRuntime {
  private val lock = Any()
  private var running: RunningServer? = null

  suspend fun start(context: Context, payload: LanSyncPayload): LanSyncServerInfo {
    stop()

    val appContext = context.applicationContext
    // 网卡枚举与 engine.start(bind) 都是阻塞调用，别占主线程。
    val hosts = withContext(Dispatchers.IO) { buildHosts() }

    // 0.3.2：Token 不再使用全局常量 "dtv"，改为每次「开始共享」随机生成的配对码。
    // 固定常量意味着同网段任何设备（包括不知道 mDNS 的程序）都能直接拉走整份关注列表。
    val token = newSessionToken()

    val desiredPort = LAN_SYNC_FIXED_PORT
    var engine: ApplicationEngine? = null
    try {
      val created = withContext(Dispatchers.IO) {
        runCatching { startEngine(payload = payload, token = token, port = desiredPort) to desiredPort }
          .getOrElse {
            val fallback = pickFreePort()
            startEngine(payload = payload, token = token, port = fallback) to fallback
          }
      }
      engine = created.first
      val port = created.second

      val nsdManager = appContext.getSystemService(Context.NSD_SERVICE) as NsdManager
      // 注册 mDNS 与登记 running 之间不能有「可被取消」的挂起点：
      // 注册本身放在 NonCancellable 里，保证拿到 listener 后一定会被登记，
      // 否则 mDNS 记录会永久留在网络上却没有任何句柄能注销。
      val registrationListener = withContext(kotlinx.coroutines.NonCancellable) {
        registerMdns(nsdManager = nsdManager, port = port)
      }

      synchronized(lock) {
        running = RunningServer(
          engine = engine!!,
          payload = payload,
          token = token,
          port = port,
          hosts = hosts,
          nsdManager = nsdManager,
          registrationListener = registrationListener,
        )
      }

      return LanSyncServerInfo(port = port, hosts = hosts, token = token)
    } catch (c: kotlin.coroutines.cancellation.CancellationException) {
      // 「开始共享」在 engine 启动后、登记完成前被取消（返回上一页/离开同步页）时，
      // engine 已经 bind 好端口、线程也起来了。如果不回滚，`running` 永远不会被赋值，
      // stop() 便无从关闭 —— 服务会在后台继续对局域网提供数据，端口也一直被占。
      engine?.let { e ->
        withContext(kotlinx.coroutines.NonCancellable) {
          runCatching { e.stop(250, 750) }
        }
      }
      throw c
    }
  }

  suspend fun stop() {
    val previous = synchronized(lock) { running.also { running = null } } ?: return
    withContext(kotlinx.coroutines.NonCancellable) {
      runCatching {
        withContext(Dispatchers.Main) {
          previous.registrationListener?.let { listener ->
            runCatching { previous.nsdManager.unregisterService(listener) }
          }
        }
      }
      runCatching { withContext(Dispatchers.IO) { previous.engine.stop(250, 750) } }
    }
  }

  fun status(): LanSyncServerInfo? {
    val r = synchronized(lock) { running } ?: return null
    return LanSyncServerInfo(port = r.port, hosts = r.hosts, token = r.token)
  }

  // --- engine wiring ---
  private fun startEngine(payload: LanSyncPayload, token: String, port: Int): ApplicationEngine {
    val engine = embeddedServer(CIO, host = "0.0.0.0", port = port) {
      install(ContentNegotiation) { json(serverJson) }
      routing {
        get(LAN_SYNC_HTTP_PATH) {
          prepareResponse(call)
          if (!checkAuth(call, token)) return@get
          call.respond(buildManifest(payload))
        }
        get(LAN_SYNC_PAYLOAD_PATH) {
          prepareResponse(call)
          if (!checkAuth(call, token)) return@get
          call.respond(payload)
        }
      }
    }
    engine.start(wait = false)
    return engine
  }

  private fun prepareResponse(call: ApplicationCall) {
    // 关注列表属于个人数据：禁止任何中间层缓存。
    call.response.headers.append("Cache-Control", "no-store, no-cache, must-revalidate")
    call.response.headers.append("X-Content-Type-Options", "nosniff")
  }

  private suspend fun checkAuth(call: ApplicationCall, expectedToken: String): Boolean {
    // Token 既可以走 query（兼容桌面端），也可以走请求头（避免被代理/日志记录）。
    val provided = call.request.headers["X-DTV-Token"]?.trim()
      ?: call.request.queryParameters["token"].orEmpty()
    if (!tokenEquals(provided, expectedToken)) {
      call.respond(HttpStatusCode.Unauthorized, "Unauthorized.")
      return false
    }

    val host = call.request.origin.remoteHost
    val ip = runCatching { InetAddress.getByName(host) }.getOrNull()
    if (ip == null || !isPrivateIp(ip)) {
      call.respond(HttpStatusCode.Forbidden, "Forbidden: non-private network.")
      return false
    }

    return true
  }

  /** 定时比较，避免通过响应时间逐字节猜 Token。 */
  private fun tokenEquals(provided: String, expected: String): Boolean {
    if (provided.isEmpty() || expected.isEmpty()) return false
    return MessageDigest.isEqual(
      provided.toByteArray(Charsets.UTF_8),
      expected.toByteArray(Charsets.UTF_8),
    )
  }

  private fun newSessionToken(): String {
    val random = SecureRandom()
    return buildString(TOKEN_LENGTH) {
      repeat(TOKEN_LENGTH) { append(TOKEN_ALPHABET[random.nextInt(TOKEN_ALPHABET.length)]) }
    }
  }

  private fun buildManifest(payload: LanSyncPayload): LanSyncManifest {
    val entries = payload.entries
    val summary = LanSyncSummary(
      followedStreamers = countJsonArray(entries["followedStreamers"]),
      followFolders = countJsonArray(entries["followFolders"]),
      followListOrder = countJsonArray(entries["followListOrder"]),
      customCategories = countJsonArray(entries["dtv_custom_categories_v1"]),
      totalBytes = entries.entries.sumOf { (k, v) -> k.length + v.length },
    )
    return LanSyncManifest(
      kind = payload.kind,
      version = payload.version,
      exportedAt = payload.exportedAt,
      source = payload.source,
      summary = summary,
    )
  }

  private fun countJsonArray(raw: String?): Int {
    if (raw.isNullOrBlank()) return 0
    return runCatching {
      val el = serverJson.parseToJsonElement(raw)
      (el as? kotlinx.serialization.json.JsonArray)?.size ?: 0
    }.getOrElse { 0 }
  }

  private fun pickFreePort(): Int {
    val socket = java.net.ServerSocket(0)
    val port = socket.localPort
    socket.close()
    return port
  }

  private suspend fun registerMdns(nsdManager: NsdManager, port: Int): NsdManager.RegistrationListener? {
    val serviceInfo = NsdServiceInfo().apply {
      serviceName = buildInstanceName(port)
      serviceType = NSD_SERVICE_TYPE
      this.port = port
      setAttribute("kind", LAN_SYNC_KIND)
      setAttribute("ver", LAN_SYNC_VERSION.toString())
      setAttribute("path", LAN_SYNC_HTTP_PATH)
      // 0.3.2 起不再把配对码写进 mDNS TXT：
      // TXT 记录对同网段任何设备都是可读的，广播 Token 等于把门钥匙贴在门上。
      // 现在导入端必须输入共享端屏幕上显示的配对码（旧版服务端仍会广播 token，
      // 客户端仍然读取该字段，保证对旧版本的兼容）。
    }

    val listener = object : NsdManager.RegistrationListener {
      override fun onRegistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
        AppLog.w("DTV-LanSync", "mdns register failed code=$errorCode name=${serviceInfo.serviceName}")
      }

      override fun onServiceRegistered(serviceInfo: NsdServiceInfo) = Unit
      override fun onServiceUnregistered(serviceInfo: NsdServiceInfo) = Unit

      override fun onUnregistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
        AppLog.w("DTV-LanSync", "mdns unregister failed code=$errorCode")
      }
    }

    runCatching {
      // Must be on main thread. 这里必须**同步**完成：
      // 以前用 Handler.post 异步注册，而 stop() 里的 unregisterService 是同步执行的，
      // 「开始共享后立刻结束共享」时 post 的任务可能还没轮到，unregister 先跑完（对一个
      // 尚未注册的服务无效），注册随后却完成了 —— 从此再没人注销，mDNS 服务永久挂在网上，
      // 别的设备仍能搜到本机、也能连上来。改成同步后顺序必然是 register -> unregister。
      withContext(Dispatchers.Main.immediate) {
        runCatching { nsdManager.registerService(serviceInfo, NsdManager.PROTOCOL_DNS_SD, listener) }
      }
    }
    return listener
  }

  private fun buildInstanceName(port: Int): String {
    val model = android.os.Build.MODEL?.ifBlank { null } ?: "android"
    val sanitized = model
      .lowercase(Locale.ROOT)
      .map { c -> if (c.isLetterOrDigit() || c == '-' || c == '_') c else '-' }
      .joinToString("")
    return "dtv-sync-$sanitized-$port"
  }

  private fun buildHosts(): List<String> {
    val out = ArrayList<String>()
    out.add("127.0.0.1")
    out.add("localhost")

    val ifaces = runCatching { Collections.list(NetworkInterface.getNetworkInterfaces()) }.getOrElse { emptyList() }
    for (iface in ifaces) {
      val addrs = runCatching { Collections.list(iface.inetAddresses) }.getOrElse { emptyList() }
      for (addr in addrs) {
        if (addr is Inet4Address && !addr.isLoopbackAddress) {
          out.add(addr.hostAddress ?: continue)
        }
      }
    }
    return out.distinct().sorted()
  }

  private fun isPrivateIp(addr: InetAddress): Boolean {
    if (addr.isLoopbackAddress) return true
    if (addr is Inet4Address) {
      val bytes = addr.address
      val b0 = bytes[0].toInt() and 0xFF
      val b1 = bytes[1].toInt() and 0xFF
      // 10.0.0.0/8
      if (b0 == 10) return true
      // 172.16.0.0/12
      if (b0 == 172 && b1 in 16..31) return true
      // 192.168.0.0/16
      if (b0 == 192 && b1 == 168) return true
      // 169.254.0.0/16
      if (b0 == 169 && b1 == 254) return true
      return false
    }
    // IPv6: allow unique-local and link-local.
    return addr.isLinkLocalAddress || addr.isSiteLocalAddress
  }
}

private class AndroidLanSyncController(
  private val appContext: Context,
) : LanSyncController {
  // 同一时刻只允许一次发现：连续点「搜索设备」时第二次 discoverServices
  // 会以 FAILURE_ALREADY_ACTIVE 失败，用户看到的是一个莫名其妙的错误。
  private val discoveryLock = Mutex()

  override suspend fun discoverPeers(timeoutMs: Long): List<LanSyncDiscoveredPeer> {
    val nsdManager = appContext.getSystemService(Context.NSD_SERVICE) as NsdManager
    return discoveryLock.withLock {
      withContext(Dispatchers.Main.immediate) {
        discoverPeersInternal(nsdManager = nsdManager, timeoutMs = timeoutMs)
      }
    }
  }

  override suspend fun startServer(payload: LanSyncPayload): LanSyncServerInfo {
    return AndroidLanSyncRuntime.start(context = appContext, payload = payload)
  }

  override suspend fun stopServer() {
    AndroidLanSyncRuntime.stop()
  }

  override suspend fun serverStatus(): LanSyncServerInfo? = AndroidLanSyncRuntime.status()
}

private fun normalizeServiceType(type: String?): String =
  type?.trim()?.trimEnd('.')?.lowercase(Locale.ROOT).orEmpty()

private suspend fun discoverPeersInternal(nsdManager: NsdManager, timeoutMs: Long): List<LanSyncDiscoveredPeer> {
  return suspendCancellableCoroutine { cont ->
    val mainHandler = Handler(Looper.getMainLooper())
    // key = "host:port"：同一个服务被多次解析（或换了名字）时只保留一条。
    val found = LinkedHashMap<String, LanSyncDiscoveredPeer>()
    val scope = CoroutineScope(Dispatchers.Main.immediate + SupervisorJob())
    // NsdManager 同一时刻只允许一个 resolveService，并发调用会以 FAILURE_ALREADY_ACTIVE 失败。
    // 原实现对所有 onServiceFound 直接并发解析 —— 局域网里有两台以上设备时，只有第一台能解析出来。
    // 现在改为队列 + 逐个解析，每个解析都有独立超时，卡住不会堵死后面的设备。
    val pending = ArrayDeque<NsdServiceInfo>()
    val resolveTimeouts = ArrayList<Runnable>()
    var discoveryListener: NsdManager.DiscoveryListener? = null
    var resolving = false
    var finished = false

    // 整个发现窗口的截止时间：单次解析的超时不能超过「还剩多少时间」，
    // 否则 1.2s/3s 的窗口会在解析还没返回时就到期，用户看到「搜不到设备」。
    val windowMs = timeoutMs.coerceIn(800, 6000)
    val deadline = SystemClock.uptimeMillis() + windowMs

    fun stopDiscovery() {
      val listener = discoveryListener ?: return
      runCatching { nsdManager.stopServiceDiscovery(listener) }
        .onFailure { t -> AppLog.w("DTV-LanSync", "mdns stop discovery failed: ${t.message}") }
    }

    fun removeResolveTimeouts() {
      resolveTimeouts.forEach { runCatching { mainHandler.removeCallbacks(it) } }
      resolveTimeouts.clear()
    }

    fun finish(peers: List<LanSyncDiscoveredPeer>? = null, error: Throwable? = null) {
      if (finished) return
      finished = true
      removeResolveTimeouts()
      stopDiscovery()
      if (!cont.isActive) return
      if (error != null) cont.resumeWithException(error) else cont.resume(peers.orEmpty())
    }

    fun addPeer(serviceInfo: NsdServiceInfo) {
      val host = serviceInfo.host?.hostAddress?.trim()?.removePrefix("/") ?: return
      val port = serviceInfo.port
      if (host.isBlank() || port <= 0) return
      val kind = serviceInfo.attributes["kind"]?.toString(Charsets.UTF_8)
      val path = serviceInfo.attributes["path"]?.toString(Charsets.UTF_8)
      if (kind != LAN_SYNC_KIND || path != LAN_SYNC_HTTP_PATH) return

      // 本机广播的服务有时也会被解析回来，按「端口 + 本机地址」过滤掉。
      val self = AndroidLanSyncRuntime.status()
      if (self != null && self.port == port && host in self.hosts) return

      // 兼容旧版服务端：它们仍会把 token 放进 TXT，读到就自动带上，导入端保持一键导入。
      val token = serviceInfo.attributes["token"]?.toString(Charsets.UTF_8)?.takeIf { it.isNotBlank() }
      val name = serviceInfo.serviceName?.takeIf { it.isNotBlank() } ?: "$host:$port"
      found["$host:$port"] = LanSyncDiscoveredPeer(
        name = name,
        host = host,
        port = port,
        token = token,
        baseUrl = "http://$host:$port",
      )
    }

    fun resolveNext() {
      if (finished || resolving) return
      val next = pending.removeFirstOrNull() ?: return
      resolving = true
      var completed = false
      var timeoutRunnable: Runnable? = null

      fun done() {
        if (completed) return
        completed = true
        timeoutRunnable?.let { runnable ->
          runCatching { mainHandler.removeCallbacks(runnable) }
          resolveTimeouts.remove(runnable)
        }
        resolving = false
        resolveNext()
      }

      val timeout = Runnable {
        if (finished) return@Runnable
        AppLog.w("DTV-LanSync", "mdns resolve timeout name=${next.serviceName}")
        done()
      }
      timeoutRunnable = timeout
      resolveTimeouts.add(timeout)
      // 单次解析最多等 1.5s，但绝不超过整个发现窗口的剩余时间。
      val remaining = (deadline - SystemClock.uptimeMillis()).coerceAtLeast(500L)
      mainHandler.postDelayed(timeout, remaining.coerceAtMost(NSD_RESOLVE_TIMEOUT_MS))

      val resolveListener = object : NsdManager.ResolveListener {
        override fun onResolveFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
          if (finished) return
          // mDNS 解析失败原来是彻底静默的（= Unit）：用户点「搜索设备」永远搜不到，
          // 日志里又连一条记录都没有，线上无法区分是"发现失败"还是"解析失败"。
          AppLog.w(
            "DTV-LanSync",
            "mdns resolve failed code=$errorCode name=${serviceInfo.serviceName}",
          )
          done()
        }

        override fun onServiceResolved(serviceInfo: NsdServiceInfo) {
          if (finished) return
          addPeer(serviceInfo)
          done()
        }
      }

      runCatching { nsdManager.resolveService(next, resolveListener) }
        .onFailure { t ->
          AppLog.w("DTV-LanSync", "mdns resolve call failed name=${next.serviceName}: ${t.message}")
          done()
        }
    }

    var startAttempts = 0

    fun startDiscovery() {
      val listener = discoveryListener ?: return
      if (finished) return
      startAttempts++
      runCatching {
        nsdManager.discoverServices(NSD_SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, listener)
      }.onFailure { t ->
        finish(error = t)
      }
    }

    val listener = object : NsdManager.DiscoveryListener {
      override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
        // 上一次发现结束时 stopServiceDiscovery 是异步生效的，
        // 立刻再点「搜索设备」会拿到 FAILURE_ALREADY_ACTIVE；
        // 隔 600ms 重试一次即可，不必把这个内部状态报成用户可见的错误。
        if (errorCode == NsdManager.FAILURE_ALREADY_ACTIVE && startAttempts < 2) {
          val retry = Runnable { if (!finished) startDiscovery() }
          resolveTimeouts.add(retry)
          mainHandler.postDelayed(retry, 600L)
          return
        }
        finish(error = IllegalStateException("mDNS discover failed: $errorCode"))
      }

      override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {
        AppLog.w("DTV-LanSync", "mdns stop discovery failed code=$errorCode")
      }

      override fun onDiscoveryStarted(serviceType: String) = Unit

      override fun onDiscoveryStopped(serviceType: String) = Unit

      override fun onServiceFound(serviceInfo: NsdServiceInfo) {
        if (finished) return
        // 有的机型/系统版本返回的 serviceType 带 ".local." 后缀，用前缀比较避免把它们全过滤掉。
        if (!normalizeServiceType(serviceInfo.serviceType).startsWith(normalizeServiceType(NSD_SERVICE_TYPE))) return
        pending.addLast(serviceInfo)
        resolveNext()
      }

      override fun onServiceLost(serviceInfo: NsdServiceInfo) = Unit
    }
    discoveryListener = listener

    startDiscovery()

    cont.invokeOnCancellation {
      // 取消可能发生在任意线程，而 finished/pending/resolving/resolveTimeouts
      // 都只在主线程（NsdManager 回调）里读写 —— 统一 post 回主线程收尾，
      // 否则会和 onServiceFound/resolveNext 并发改集合（ConcurrentModificationException /
      // 队列错乱），也保证 stopServiceDiscovery 一定在主线程调用。
      mainHandler.post {
        if (!finished) {
          finished = true
          removeResolveTimeouts()
          stopDiscovery()
        }
        scope.cancel()
      }
    }

    // Finish after timeout.
    scope.launch {
      delay(windowMs)
      finish(peers = found.values.toList().sortedBy { it.name })
    }
  }
}

@Composable
actual fun rememberLanSyncController(): LanSyncController {
  val ctx = LocalContext.current.applicationContext
  return remember(ctx) { AndroidLanSyncController(ctx) }
}

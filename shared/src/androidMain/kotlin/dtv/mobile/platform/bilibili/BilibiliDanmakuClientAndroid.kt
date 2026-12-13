package dtv.mobile.platform.bilibili
import dtv.mobile.platform.Env4

import dtv.mobile.util.AppLog
import dtv.mobile.repo.DanmakuMessage
import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.request.headers
import io.ktor.client.statement.bodyAsText
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicReference
import java.util.zip.Inflater
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.isActive
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

class BilibiliDanmakuClientAndroid(
  private val httpClient: HttpClient,
  private val cookieProvider: () -> String?,
  // 弹幕 WS 专用客户端：readTimeout 关掉（长连接常态就是长时间没数据），并发 ping 做半开检测。
  // 不开 ping 时，网络切换 / 弱网丢包形成的半开连接（对方不回包、本端也不报错）不会触发
  // onFailure，心跳 send() 也照样返回 true，`sessionClosed` 会永久挂起 —— 弹幕从此静默
  // 且永不重连。OkHttp 会定期发 ping 帧，对端不回 pong 就主动以 onFailure 关闭连接，
  // 把控制权交回重连循环。（与抖音/虎牙客户端同款配置）
  private val okHttp: OkHttpClient = OkHttpClient.Builder()
    .connectTimeout(10, TimeUnit.SECONDS)
    .readTimeout(0, TimeUnit.MILLISECONDS)
    .writeTimeout(10, TimeUnit.SECONDS)
    .pingInterval(20, TimeUnit.SECONDS)
    .build(),
) {
  companion object {
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    // 握手/鉴权回执的超时：连上了但服务端一条包都不回（半开连接、鉴权被静默丢弃）时，
    // 原来会一直 await，表现为「弹幕永久空白且不重连」。
    private const val SESSION_AUTH_TIMEOUT_MS = 10_000L

    // 单个 zlib 包解压后的上限：防止畸形/恶意包把内存打满。
    private const val MAX_INFLATED_BYTES = 8 * 1024 * 1024
  }

  // WBI 签名收口到独立类：弹幕与直播搜索共用同一套实现（各自的 signer 实例
  // 各持一份 6 小时 nav 缓存，不是共享缓存）。
  private val wbi = BilibiliWbiSigner(httpClient, cookieProvider)

  private data class DanmuInfo(
    val roomId: Int,
    val uid: Long,
    val token: String,
    val endpoints: List<Endpoint>,
  )

  private data class Endpoint(
    val host: String,
    val wssPort: Int,
  )

  private suspend fun fetchDanmuInfo(roomId: String): DanmuInfo {
    val query = wbi.signQuery(
      listOf(
        "id" to roomId,
        "type" to "0",
        "web_location" to "444.8",
      ),
    )
    val url = "${Env4.DANMU_INFO}$query"
    val cookie = cookieProvider()
    val text = httpClient.get(url) {
      headers {
        append("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/122.0.0.0 Safari/537.36")
        append("Referer", Env4.LIVE_HOST + "/")
        if (!cookie.isNullOrBlank()) append("Cookie", cookie)
      }
    }.bodyAsText()

    val root = runCatching { json.parseToJsonElement(text) as? JsonObject }.getOrNull()
      ?: error("B站弹幕参数解析失败")
    val code = (root["code"] as? JsonPrimitive)?.content?.toIntOrNull() ?: -1
    if (code != 0) {
      val msg = (root["message"] as? JsonPrimitive)?.content
      AppLog.w("DTV-Bilibili", "getDanmuInfo failed code=$code msg=$msg roomId=$roomId")
      error("B站弹幕参数获取失败(code=$code)")
    }

    val data = root["data"] as? JsonObject ?: error("B站弹幕参数为空")
    val token = (data["token"] as? JsonPrimitive)?.content?.trim().orEmpty()
    val realRoomId = (data["roomid"] as? JsonPrimitive)?.content?.toIntOrNull() ?: roomId.toIntOrNull() ?: 0

    val hostList = data["host_list"] as? JsonArray ?: JsonArray(emptyList())
    val endpoints =
      hostList.asSequence()
        // 强制转换（jsonObject）在字段类型变化时会抛异常，直接把整次取参打成失败；
        // 这里改为安全转换，单条脏数据只跳过自己。
        .mapNotNull { it as? JsonObject }
        .mapNotNull { obj ->
          val host = (obj["host"] as? JsonPrimitive)?.content?.trim().orEmpty()
          val port = (obj["wss_port"] as? JsonPrimitive)?.content?.toIntOrNull() ?: 0
          if (host.isBlank() || port <= 0) null else Endpoint(host = host, wssPort = port)
        }
        .distinctBy { "${it.host}:${it.wssPort}" }
        .sortedWith(compareBy<Endpoint>({ if (it.wssPort == 443) 0 else 1 }, { it.host }))
        .toList()
    if (token.isBlank()) error("B站弹幕 token 为空")

    val resolvedEndpoints = endpoints.ifEmpty { listOf(Endpoint(host = "broadcastlv.chat.bilibili.com", wssPort = 443)) }
    val uid = runCatching { wbi.navMid() }.getOrNull() ?: 0L
    return DanmuInfo(roomId = realRoomId, uid = uid, token = token, endpoints = resolvedEndpoints)
  }

  private fun buildPacket(op: Int, body: ByteArray = ByteArray(0), ver: Int = 1, seq: Int = 1): ByteArray {
    val packetLen = 16 + body.size
    val buf = ByteBuffer.allocate(packetLen).order(ByteOrder.BIG_ENDIAN)
    buf.putInt(packetLen)
    buf.putShort(16)
    buf.putShort(ver.toShort())
    buf.putInt(op)
    buf.putInt(seq)
    buf.put(body)
    return buf.array()
  }

  private data class Packet(val ver: Int, val op: Int, val body: ByteArray)

  private fun parsePackets(bytes: ByteArray): List<Packet> {
    val out = ArrayList<Packet>()
    var offset = 0
    while (offset + 16 <= bytes.size) {
      val len = ByteBuffer.wrap(bytes, offset, 4).order(ByteOrder.BIG_ENDIAN).int
      // len 比协议头（16 字节）还短说明数据流已经错位：继续按它跳会读到垃圾长度，
      // 甚至原地打转，直接停止解析这一包。
      if (len < 16 || offset + len > bytes.size) break
      val headerLenRaw = ByteBuffer.wrap(bytes, offset + 4, 2).order(ByteOrder.BIG_ENDIAN).short.toInt()
      val ver = ByteBuffer.wrap(bytes, offset + 6, 2).order(ByteOrder.BIG_ENDIAN).short.toInt()
      val op = ByteBuffer.wrap(bytes, offset + 8, 4).order(ByteOrder.BIG_ENDIAN).int
      val headerLen = if (headerLenRaw in 16..len) headerLenRaw else 16
      val bodyStart = offset + headerLen
      val bodyEnd = offset + len
      val body = if (bodyStart in 0..bodyEnd && bodyEnd <= bytes.size) bytes.copyOfRange(bodyStart, bodyEnd) else ByteArray(0)
      out.add(Packet(ver = ver, op = op, body = body))
      offset += len
    }
    return out
  }

  private fun inflateZlib(data: ByteArray): ByteArray? {
    val inflater = Inflater()
    // end() 必须放 finally：inflate() 遇到损坏数据会抛 DataFormatException，
    // 原来的写法会跳过 end()，Inflater 持有的 native 内存不释放。
    // 弹幕解压是高频路径，服务端偶发推一包坏数据就会持续泄漏。
    try {
      inflater.setInput(data)
      val out = ByteArrayOutputStream()
      val buf = ByteArray(8 * 1024)
      while (!inflater.finished()) {
        val n = runCatching { inflater.inflate(buf) }.getOrElse { return null }
        if (n <= 0) break
        out.write(buf, 0, n)
        // 防御 zip bomb / 畸形包：弹幕批量包正常只有几十 KB。
        if (out.size() > MAX_INFLATED_BYTES) {
          AppLog.w("DTV-Bilibili", "danmaku inflate exceeded ${MAX_INFLATED_BYTES}B, drop packet")
          return null
        }
      }
      return out.toByteArray()
    } finally {
      runCatching { inflater.end() }
    }
  }

  private fun decodeChatMessageOrNull(packetBody: ByteArray): DanmakuMessage? {
    val root = runCatching { json.parseToJsonElement(packetBody.decodeToString()) as? JsonObject }.getOrNull()
      ?: return null
    val cmd = (root["cmd"] as? JsonPrimitive)?.content.orEmpty()
    if (!cmd.startsWith("DANMU_MSG")) return null

    // DANMU_MSG 有多个变体，info[1] / info[2][1] 并不总是字符串。
    // 旧实现用 jsonPrimitive 强转，一条结构不同的弹幕就会抛异常并打崩 OkHttp 读线程
    // （之后既没有 onFailure 也没有心跳，弹幕静默断流）。这里全部改为安全转换。
    val info = root["info"] as? JsonArray ?: return null
    val content = (info.getOrNull(1) as? JsonPrimitive)?.content?.trim().orEmpty()
    val user = ((info.getOrNull(2) as? JsonArray)?.getOrNull(1) as? JsonPrimitive)?.content?.trim().orEmpty()
    if (content.isBlank()) return null
    return DanmakuMessage(roomId = "", user = user.ifBlank { "匿名" }, content = content)
  }

  private fun cookieFlagsForLog(cookieHeader: String?): String {
    val raw = cookieHeader?.lowercase().orEmpty()
    val hasSessdata = raw.contains("sessdata=")
    val hasBiliJct = raw.contains("bili_jct=")
    return "sess=$hasSessdata jct=$hasBiliJct len=${cookieHeader?.length ?: 0}"
  }

  fun observe(roomId: String): Flow<DanmakuMessage> = callbackFlow {
    val socketRef = AtomicReference<WebSocket?>(null)

    val job = launch(Dispatchers.IO) {
      var backoffMs = 1_200L
      while (isActive) {
        // 取弹幕服务器参数（token + 端点列表）必须能重试，不能失败一次就结束整条 flow。
        // 原实现是 `?: return@launch`：首次请求一旦失败（网络抖动 / 风控 / 某个区域端点异常），
        // 这个协程直接结束，之后既不重连也不再产出任何弹幕，表现为「进房间后 B 站弹幕永久空白」，
        // 只能退出直播间重进。抖音/斗鱼/Twitch 客户端都是在重连循环里重试的，这里补齐。
        val info = runCatching { fetchDanmuInfo(roomId) }
          .onFailure { AppLog.e("DTV-Bilibili", "fetch danmu info failed roomId=$roomId", it) }
          .getOrNull()
        if (info == null) {
          delay(backoffMs)
          backoffMs = (backoffMs * 2).coerceAtMost(12_000L)
          continue
        }

        val authJson =
          // protover=1 requests plain JSON (avoid zlib/brotli differences across regions).
          """{"uid":${info.uid.coerceAtLeast(0L)},"roomid":${info.roomId},"protover":1,"platform":"web","type":2,"key":"${info.token}"}""".encodeToByteArray()
        val authPacket = buildPacket(op = 7, body = authJson, ver = 1, seq = 1)
        val heartbeatPacket = buildPacket(op = 2, body = ByteArray(0), ver = 1, seq = 1)

        // sessionEstablished 由 OkHttp 回调线程/本协程写、本协程读，用 Atomic 保证可见性。
        // 只有「真正通过鉴权、收到过 op=8 code=0」的连接才把重连退避重置成 1.6 秒。
        // 旧实现用 connectedOnce（onOpen 就置 true）：鉴权被永久拒绝（-101/-400/风控）时
        // 每 1.6 秒重连一次、一分钟几十次请求，反而更容易被风控进一步封禁。
        val sessionEstablished = AtomicBoolean(false)

        for (ep in info.endpoints) {
          if (!isActive) break
          val wsUrl = if (ep.wssPort == 443) "wss://${ep.host}/sub" else "wss://${ep.host}:${ep.wssPort}/sub"
          val cookieForWs = cookieProvider()?.trim().orEmpty().ifBlank { "" }
          AppLog.i(
            "DTV-Bilibili",
            "danmaku ws connecting url=$wsUrl roomId=$roomId(real=${info.roomId}) cookie(${cookieFlagsForLog(cookieForWs)})",
          )

          val sessionClosed = CompletableDeferred<Throwable?>()
          // 鉴权回执（op=8）单独用一个信号等待。
          // sessionClosed 只有在断开/失败时才完成 —— 拿它当 10 秒超时的等待对象，
          // 会把一条健康的弹幕连接每 10 秒主动掐断重连（0.3.2 首版的回归）。
          val authSignal = CompletableDeferred<Boolean>()

          val req = Request.Builder()
            .url(wsUrl)
            .addHeader("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/122.0.0.0 Safari/537.36")
            .addHeader("Referer", Env4.LIVE_HOST + "/")
            .addHeader("Origin", Env4.LIVE_HOST)
            .build()

          val listener = object : WebSocketListener() {
            var msgCount = 0

            override fun onOpen(webSocket: WebSocket, response: Response) {
              socketRef.set(webSocket)
              AppLog.i("DTV-Bilibili", "danmaku ws opened roomId=$roomId url=$wsUrl")
              webSocket.send(ByteString.of(*authPacket))
            }

            // 整个解析过程包在 runCatching 里：单条畸形/变体弹幕抛异常会直接打崩
            // OkHttp 的读线程，连接既不会有 onFailure 也不会再有心跳，弹幕从此静默。
            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
              runCatching {
                for (p in parsePackets(bytes.toByteArray())) {
                  when (p.op) {
                    8 -> {
                      // 8 号包是鉴权回执。code != 0（-101 未登录、-400 房间号错误等）时
                      // 服务端**不会断连接**，旧实现会一直 await —— 表现为「已连接但一条弹幕都没有」
                      // 且永远不换下一个弹幕服务器。这里主动结束本会话，交给端点循环重试。
                      val body = runCatching {
                        json.parseToJsonElement(p.body.decodeToString()) as? JsonObject
                      }.getOrNull()
                      val code = (body?.get("code") as? JsonPrimitive)?.content?.toIntOrNull()
                      if (code != null && code != 0) {
                        AppLog.w(
                          "DTV-Bilibili",
                          "danmaku auth rejected roomId=$roomId url=$wsUrl code=$code msg=${(body?.get("message") as? JsonPrimitive)?.content}",
                        )
                        authSignal.complete(false)
                        sessionClosed.complete(IllegalStateException("danmaku auth rejected: $code"))
                        return@runCatching
                      }
                      authSignal.complete(true)
                      AppLog.i("DTV-Bilibili", "danmaku auth ok roomId=$roomId ver=${p.ver} bodyLen=${p.body.size}")
                    }
                    5 -> {
                      msgCount++
                      if (msgCount == 1 || msgCount % 50 == 0) {
                        AppLog.i("DTV-Bilibili", "danmaku messages received roomId=$roomId count=$msgCount ver=${p.ver} bodyLen=${p.body.size}")
                      }
                      if (p.ver == 2) {
                        val inflated = inflateZlib(p.body) ?: continue
                        for (inner in parsePackets(inflated)) {
                          if (inner.op != 5) continue
                          val msg = decodeChatMessageOrNull(inner.body) ?: continue
                          trySend(msg.copy(roomId = roomId))
                        }
                      } else {
                        // protover=1 时应为明文 JSON；ver=3（brotli）等暂不支持，
                        // 解码失败只是丢这一包，不会影响后续消息与心跳。
                        val msg = decodeChatMessageOrNull(p.body) ?: continue
                        trySend(msg.copy(roomId = roomId))
                      }
                    }
                  }
                }
              }.onFailure { t ->
                AppLog.e("DTV-Bilibili", "danmaku parse failure roomId=$roomId url=$wsUrl", t)
              }
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
              AppLog.e("DTV-Bilibili", "bilibili danmaku ws failure roomId=$roomId url=$wsUrl", t)
              authSignal.complete(false)
              sessionClosed.complete(t)
            }

            // 服务端主动发起关闭：OkHttp 只有「双方都发过 close 帧」才会回调 onClosed。
            // 本端不回 close 时 onClosed 永不触发，sessionClosed 会永久挂起 ——
            // 表现为连接实际已死、心跳 send() 返回 false，但协程卡在 await 不动，弹幕永不重连。
            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
              AppLog.w("DTV-Bilibili", "danmaku ws closing roomId=$roomId url=$wsUrl code=$code reason=$reason")
              authSignal.complete(false)
              sessionClosed.complete(null)
              // 回一个 close 帧完成关闭握手，OkHttp 随即回调 onClosed 并释放连接。
              runCatching { webSocket.close(1000, "server closing") }
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
              AppLog.w("DTV-Bilibili", "danmaku ws closed roomId=$roomId url=$wsUrl code=$code reason=$reason")
              authSignal.complete(false)
              sessionClosed.complete(null)
            }
          }

          val socket = okHttp.newWebSocket(req, listener)
          socketRef.set(socket)

          val heartbeatJob = launch(Dispatchers.IO) {
            while (isActive) {
              delay(30_000)
              val s = socketRef.get() ?: break
              if (s != socket) break
              val ok = s.send(ByteString.of(*heartbeatPacket))
              if (!ok) break
            }
          }

          // 10 秒只用来等「鉴权回执」：连上了却既不回 op=8、也不报错（半开连接）时，
          // 换下一个弹幕服务器；鉴权通过之后不再设超时，长连接由 30s 心跳维持。
          val authed = withTimeoutOrNull(SESSION_AUTH_TIMEOUT_MS) { authSignal.await() }
          if (authed != true) {
            AppLog.w(
              "DTV-Bilibili",
              "danmaku auth not confirmed roomId=$roomId url=$wsUrl authed=$authed",
            )
            runCatching { socket.cancel() }
            heartbeatJob.cancel()
            continue
          }

          sessionEstablished.set(true)
          sessionClosed.await()
          heartbeatJob.cancel()
          runCatching { socket.close(1000, "reconnect") }
          // This endpoint worked. Break endpoint loop and reconnect with backoff when needed.
          break
        }

        // 只有鉴权成功过（说明凭据/房间有效、网络可用）才把退避重置回 1.6 秒；
        // 反复连不上或鉴权一直被拒时按 1.2s→2.4s→…→12s 指数退避，避免高频重试。
        backoffMs = if (sessionEstablished.get()) 1_600L else (backoffMs * 2).coerceAtMost(12_000L)
        if (!isActive) break
        // If we had a successful session before, wait a bit before reconnecting.
        delay(backoffMs)
      }
    }

    awaitClose {
      // 用 cancel() 而不是 close(1000, ...)：close 是「关闭握手」，会等对端回 close 帧，
      // 对端不回时靠 OkHttp RealWebSocket 内部 60s FINALIZE_TIMEOUT 才强制断开 ——
      // 用户关掉弹幕/退出直播间后连接仍最长滞留 60s。
      // 其它平台（抖音/Twitch/斗鱼/虎牙）用的都是 cancel()，这里对齐。
      runCatching { socketRef.getAndSet(null)?.cancel() }
      job.cancel()
    }
  }
}

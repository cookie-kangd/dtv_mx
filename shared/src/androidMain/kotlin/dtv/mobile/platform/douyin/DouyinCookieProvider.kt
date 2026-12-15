package dtv.mobile.platform.douyin

import android.content.Context
import dtv.mobile.platform.Env3
import dtv.mobile.util.AppLog
import dtv.mobile.util.currentTimeMillis
import java.net.HttpURLConnection
import java.net.URL
import kotlin.concurrent.Volatile
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** 抖音 Web 凭据源：运行时获取、可缓存、可回写。需为 public，作为 WebApi 的构造参数类型。 */
interface DouyinCookieSource {
  suspend fun get(): String?

  /**
   * 只读快照：有就用、没有就返回 null，绝不触发 WebView 抓取。
   * 进房请求要的是「尽快发出」，不能为了拿最新凭据在本地干等最多 8 秒。
   */
  fun peek(): String? = null

  /** 忽略缓存与失败冷却，强制重新获取一次；默认等价于 [get]。 */
  suspend fun refresh(): String? = get()

  fun remember(cookie: String)
}

/**
 * 动态获取抖音直播间 Cookie（ttwid / __ac_nonce / msToken），替代硬编码凭据。
 *
 * 原先 `DouyinWebApiAndroid.DEFAULT_COOKIE` 里固化了一个 ttwid，其内嵌时间戳
 * 为 2025-10-21，属于会随平台风控失效的静态凭据；仓库里虽然已有
 * `DouyinWebViewCookieAndroid`，但没有任何调用点。这里把它接入请求链：
 *
 * 1. WebView 访问直播间域名，取得真实浏览器下发的 Cookie；
 * 2. 结果在进程内缓存 20 分钟，并用 Mutex 做 single-flight，避免并发进房
 *    时重复创建 WebView（每次最多等待 8 秒）；
 * 3. HTTP 响应里的 Set-Cookie 可通过 [remember] 回写，形成自愈；
 * 4. 获取失败时返回 null —— 请求不带 Cookie，让服务端下发新凭据，
 *    不再回退到过期的硬编码值。
 *
 * 参考 SlotSun/dart_simple_live 的 `douyin_site.dart:_getWebCookie`。
 */
internal class DouyinCookieProvider(
  private val appContext: Context,
) : DouyinCookieSource {
  private companion object {
    const val TAG = "DTV-Douyin"
    // ttwid 是月级稳定的设备身份，把它按 20 分钟过期是「打开直播间要等很久」的根因：
    // 每 20 分钟就强制重新开一次 WebView 抓凭据（最长 8 秒），进房被整体卡住。
    // 改为 12 小时：冷启动之后 ttwid 直接从内存/磁盘命中，进房请求立刻发出；
    // msToken / __ac_nonce 较短的有效期由每次进房响应的 Set-Cookie 通过 remember() 持续刷新。
    const val TTL_MILLIS = 12 * 60 * 60 * 1000L
    const val FETCH_TIMEOUT_MILLIS = 8_000L

    // 取凭据失败后的冷却时间。
    // 缓存为 null 时每次 get() 都不会命中快路径，而一次 WebView 抓取最多要等 8 秒；
    // 抖音首页/进房会连续发多个请求，失败态下会变成一串 8 秒的串行等待（界面像卡死）。
    // 失败后 60 秒内直接返回 null（请求不带 Cookie，由服务端下发新凭据），
    // 期间只要收到 Set-Cookie 就会通过 remember() 立刻恢复。
    const val FAILURE_BACKOFF_MILLIS = 60_000L

    // 0.3.5：凭据落盘。ttwid 是稳定的设备身份（有效期以月计），
    // 之前只放内存，进程一重启就要重新建 WebView 抓取 —— 位置就在「打开直播间
    // 等很久才出画面」的那几秒里。落盘后冷启动直接命中，进房立刻发请求。
    const val PERSIST_TTL_MILLIS = 12 * 60 * 60 * 1000L
    const val PREFS_NAME = "dtv_douyin_cookie"
    const val KEY_COOKIE = "cookie"
    const val KEY_AT = "cookie_at"
  }

  private val lock = Mutex()

  private val prefs by lazy { appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE) }

  // 只在 load() 里读写一次，避免在构造函数里做磁盘 IO。
  @Volatile private var restoredFromDisk = false

  @Volatile private var cached: String? = null
  @Volatile private var cachedAtMillis: Long = 0L
  @Volatile private var failedAtMillis: Long = 0L

  // 凭据版本号：remember() 每次写入都会 +1。
  // WebView 抓取最长要 8 秒，期间接口可能已经回传了更新的 Set-Cookie；
  // 抓取结果回来时必须先看版本号，不能用旧的（甚至失败的）结果覆盖新凭据。
  @Volatile private var version: Long = 0L

  override suspend fun get(): String? = load(force = false)

  /** 忽略 TTL 与失败冷却强制重抓；用于「接口返回空响应」后的凭据自救。 */
  override suspend fun refresh(): String? = load(force = true)

  private suspend fun load(force: Boolean): String? {
    restoreFromDiskIfNeeded()
    if (!force) {
      val snapshot = cached
      if (!snapshot.isNullOrBlank() && currentTimeMillis() - cachedAtMillis < TTL_MILLIS) {
        return snapshot
      }
      if (snapshot.isNullOrBlank() && currentTimeMillis() - failedAtMillis < FAILURE_BACKOFF_MILLIS) {
        return null
      }
    }
    return lock.withLock {
      if (!force) {
        val again = cached
        if (!again.isNullOrBlank() && currentTimeMillis() - cachedAtMillis < TTL_MILLIS) {
          return@withLock again
        }
        if (again.isNullOrBlank() && currentTimeMillis() - failedAtMillis < FAILURE_BACKOFF_MILLIS) {
          return@withLock null
        }
      }

      val versionAtStart = version
      val fresh = try {
        // 0.3.9：用 HTTP HEAD 请求拿 ttwid（毫秒级），替代原来的 WebView 抓取（秒级，
        // 最长 8 秒）。抖音服务端在首个响应就会下发 ttwid，这是进房/取流的设备身份。
        // 参考 SlotSun/dart_simple_live 的 _getWebCookie / getRequestHeaders。
        fetchCookieByHead()
      } catch (c: CancellationException) {
        // 切房/退出导致的取消不是「抓取失败」：绝不能写 60 秒冷却，
        // 否则用户下一次进房会在没有任何凭据的情况下裸奔请求。
        throw c
      } catch (t: Throwable) {
        AppLog.w(TAG, "douyin dynamic cookie failed: ${t.message}")
        null
      }?.trim()
        ?.takeIf { it.isNotBlank() }

      // 抓取期间 remember() 已写入更新的凭据：以它为准，直接返回，不覆盖。
      if (version != versionAtStart) {
        return@withLock cached
      }

      if (fresh == null) {
        cached = null
        cachedAtMillis = currentTimeMillis()
        failedAtMillis = cachedAtMillis
        AppLog.w(TAG, "douyin cookie unavailable, sending request without Cookie")
      } else {
        // 合并而不是整体替换：抓取结果与接口回传的字段互补。
        cached = mergeCookieHeader(cached, fresh)
        cachedAtMillis = currentTimeMillis()
        failedAtMillis = 0L
        persistToDisk()
        AppLog.i(TAG, "douyin dynamic cookie refreshed len=${fresh.length}")
      }
      cached
    }
  }

  /**
   * 用一次 HTTP HEAD 请求 `https://live.douyin.com` 拿 ttwid / __ac_nonce / msToken。
   *
   * 之前用 WebView 抓凭据：WebView 初始化 + 页面加载 + 轮询 CookieManager，最快也要
   * 1~2 秒、慢则吃满 8 秒超时 —— 这正是「抖音点进直播间要等很久才出画面」的元凶。
   * 抖音服务端在首个响应就会下发 ttwid（它是设备身份，月级稳定），HEAD 请求毫秒级返回。
   * 参考 SlotSun/dart_simple_live 的 `_getWebCookie` / `getRequestHeaders`。
   */
  private suspend fun fetchCookieByHead(): String? = withContext(Dispatchers.IO) {
    val conn = runCatching {
      (URL(Env3.HOST + "/").openConnection() as HttpURLConnection).apply {
        requestMethod = "HEAD"
        setRequestProperty("User-Agent", DouyinWebApiAndroid.DEFAULT_USER_AGENT)
        setRequestProperty("Referer", Env3.HOST)
        connectTimeout = 5_000
        readTimeout = 5_000
        instanceFollowRedirects = false
      }
    }.getOrNull() ?: return@withContext null

    try {
      conn.connect()
      val cookies = mutableListOf<String>()
      conn.headerFields.forEach { (key, values) ->
        if (key == null || !key.equals("Set-Cookie", ignoreCase = true)) return@forEach
        values.forEach { v ->
          val kv = v.substringBefore(';').trim()
          if (kv.contains("ttwid=") || kv.contains("__ac_nonce=") ||
            kv.contains("msToken=") || kv.contains("tt_scid=")
          ) {
            cookies.add(kv)
          }
        }
      }
      cookies.joinToString("; ").takeIf { it.isNotBlank() }
    } catch (t: Throwable) {
      AppLog.w(TAG, "douyin head cookie failed: ${t.message}")
      null
    } finally {
      runCatching { conn.disconnect() }
    }
  }

  private fun restoreFromDiskIfNeeded() {
    if (restoredFromDisk) return
    restoredFromDisk = true
    runCatching {
      val cookie = prefs.getString(KEY_COOKIE, null)
      val at = prefs.getLong(KEY_AT, 0L)
      if (!cookie.isNullOrBlank() &&
        at > 0L &&
        currentTimeMillis() - at < PERSIST_TTL_MILLIS
      ) {
        // 只在内存里还没有更新的凭据时恢复，避免覆盖本轮刚拿到的结果。
        if (cached.isNullOrBlank()) {
          cached = cookie
          cachedAtMillis = at
          failedAtMillis = 0L
          AppLog.i(TAG, "douyin cookie restored from disk len=${cookie.length}")
        }
      }
    }.onFailure { t -> AppLog.w(TAG, "douyin cookie restore failed: ${t.message}") }
  }

  private fun persistToDisk() {
    val value = cached ?: return
    runCatching {
      prefs.edit()
        .putString(KEY_COOKIE, value)
        .putLong(KEY_AT, cachedAtMillis)
        .apply()
    }.onFailure { t -> AppLog.w(TAG, "douyin cookie persist failed: ${t.message}") }
  }

  private fun mergeCookieHeader(base: String?, update: String): String {
    val merged = LinkedHashMap<String, String>()
    base?.split(';')?.forEach { part ->
      val idx = part.indexOf('=')
      if (idx > 0) merged[part.substring(0, idx).trim()] = part.substring(idx + 1).trim()
    }
    update.split(';').forEach { part ->
      val idx = part.indexOf('=')
      if (idx <= 0) return@forEach
      val name = part.substring(0, idx).trim()
      val value = part.substring(idx + 1).trim()
      if (name.isEmpty()) return@forEach
      if (value.isEmpty()) merged.remove(name) else merged[name] = value
    }
    return merged.entries.joinToString("; ") { "${it.key}=${it.value}" }
  }

  override fun peek(): String? = cached

  /**
   * 把接口响应里的 Set-Cookie 合并回当前凭据。
   *
   * 0.3.2 修复：原实现是**整体覆盖** —— 服务端在房号接口里常常只回一两个
   * 字段（`ttwid=...` 或删除型的 `xxx=;`），覆盖后 WebView 抓到的
   * `__ac_nonce` / `msToken` 全被丢掉，后续请求的 Cookie 反而更差。
   * 现在按 name 合并：新值覆盖旧值，空值视为服务端删除该 key。
   */
  override fun remember(cookie: String) {
    val raw = cookie.trim()
    if (raw.isEmpty()) return

    val merged = mergeCookieHeader(cached, raw)
    if (merged.isEmpty()) return

    // 先写缓存再递增版本：get() 用版本号判断「抓取期间是否被更新」，
    // 顺序反过来会出现 get() 误判为已更新、直接返回旧 cached 的窗口。
    cached = merged
    cachedAtMillis = currentTimeMillis()
    failedAtMillis = 0L
    version++
    persistToDisk()
  }
}

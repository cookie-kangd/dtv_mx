package dtv.mobile.platform.douyin
import dtv.mobile.platform.Env3
import dtv.mobile.util.AppLog
import dtv.mobile.util.currentTimeMillis

import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.request.headers
import io.ktor.client.statement.bodyAsText
import io.ktor.http.encodeURLQueryComponent
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.intOrNull

class DouyinWebApiAndroid(
  private val client: HttpClient,
  private val cookieSource: DouyinCookieSource? = null,
) {
  companion object {
    // Cookie 不再硬编码：ttwid / __ac_nonce / msToken 由 DouyinCookieSource
    // 运行时获取。旧的 DEFAULT_COOKIE 内嵌时间戳为 2025-10-21，已移除。

    // Align UA with the working sample.
    const val DEFAULT_USER_AGENT =
      "Mozilla/5.0 (Windows NT 10.0; WOW64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/116.0.5845.97 Safari/537.36 Core/1.116.567.400 QQBrowser/19.7.6764.400"

    private val json = Json { ignoreUnknownKeys = true; isLenient = true }
  }

  /** 当前有效 Cookie；无可用凭据时返回 null，调用方应省略 Cookie 头。 */
  suspend fun currentCookie(): String? =
    try {
      cookieSource?.get()
    } catch (c: kotlin.coroutines.cancellation.CancellationException) {
      // 取消必须原样抛出：否则被吞掉后，已取消的协程会继续发请求。
      throw c
    } catch (t: Throwable) {
      null
    }?.takeIf { it.isNotBlank() }

  /**
   * 只读凭据快照，绝不触发 WebView 抓取。
   * 弹幕握手用这个：进房响应已经把 ttwid/msToken 通过 remember() 写回缓存，
   * 这里直接复用即可，不能再为了「拿最新凭据」同步开 WebView 等最多 8 秒。
   */
  fun peekCookie(): String? = cookieSource?.peek()?.takeIf { it.isNotBlank() }

  data class PartitionResult(
    val rooms: List<DouyinRoom>,
    val hasMore: Boolean,
  )

  data class DouyinRoom(
    val webRid: String,
    val title: String,
    val ownerNickname: String,
    val coverUrl: String?,
    val avatarUrl: String?,
    val userCountStr: String,
  )

  data class EnterRoomResult(
    val title: String?,
    val anchorName: String?,
    val avatarUrl: String?,
    val coverUrl: String?,
    val viewerCountStr: String?,
    val roomId: String?,
    val msToken: String?,
    val hlsPullUrlMap: Map<String, String>,
    val flvPullUrlMap: Map<String, String>,
    /**
     * live_core_sdk_data 里的 sdk_key -> 拉流地址。web 的 hls/flv_pull_url_map
     * 经常只到 1080p，真原画（origin）要从这里取。
     */
    val sdkHlsUrlMap: Map<String, String> = emptyMap(),
    val sdkFlvUrlMap: Map<String, String> = emptyMap(),
    /** sdk_key 按画质 level 从高到低排列（origin / FULL_HD1 / HD1 / SD1 ...）。 */
    val sdkQualityOrder: List<String> = emptyList(),
  )

  private fun buildQuery(params: List<Pair<String, String>>): String {
    return params.joinToString("&") { (k, v) ->
      "${k.encodeURLQueryComponent()}=${v.encodeURLQueryComponent()}"
    }
  }

  private fun JsonElement?.stringValueOrNull(): String? {
    val p = this as? kotlinx.serialization.json.JsonPrimitive ?: return null
    if (p is JsonNull) return null
    return p.content
  }

  private fun JsonObject.string(path: List<String>): String? {
    var cur: JsonElement = this
    for (p in path) {
      cur = (cur as? JsonObject)?.get(p) ?: return null
    }
    return cur.stringValueOrNull()
  }

  private fun JsonObject.obj(path: List<String>): JsonObject? {
    var cur: JsonElement = this
    for (p in path) {
      cur = (cur as? JsonObject)?.get(p) ?: return null
    }
    return cur as? JsonObject
  }

  private fun JsonObject.arr(path: List<String>): JsonArray? {
    var cur: JsonElement = this
    for (p in path) {
      cur = (cur as? JsonObject)?.get(p) ?: return null
    }
    return cur as? JsonArray
  }

  // 同一房间在「解析播放地址 / 订阅弹幕 / 刷新关注卡片 / 判定在播」里会被连续请求多次，
  // 每次都要算一遍 ABogus 签名（5 次 SM3 + RC4）再走一次网络。20 秒内复用同一份结果，
  // 进房更快、服务端压力更小；直播状态 20 秒的滞后无实际影响。
  private data class CachedRoom(val atMillis: Long, val value: EnterRoomResult)

  private val roomCache = LinkedHashMap<String, CachedRoom>()
  private val roomCacheLock = Mutex()
  private val roomCacheTtlMillis = 20_000L

  private suspend fun roomCacheGet(webRid: String): EnterRoomResult? = roomCacheLock.withLock {
    val entry = roomCache[webRid] ?: return@withLock null
    if (currentTimeMillis() - entry.atMillis > roomCacheTtlMillis) {
      roomCache.remove(webRid)
      null
    } else {
      entry.value
    }
  }

  private suspend fun roomCachePut(webRid: String, value: EnterRoomResult) {
    roomCacheLock.withLock {
      if (roomCache.size >= 16) roomCache.clear()
      roomCache[webRid] = CachedRoom(currentTimeMillis(), value)
    }
  }

  // 强制重抓凭据的节流时间戳（见 fetchRoomEnter 的空响应自愈分支）。
  @Volatile private var lastForcedCookieRefreshAtMillis: Long = 0L

  private fun shouldForceRefreshCookie(): Boolean {
    val now = currentTimeMillis()
    if (now - lastForcedCookieRefreshAtMillis < 30_000L) return false
    lastForcedCookieRefreshAtMillis = now
    return true
  }

  /**
   * 接口响应解析统一入口。
   *
   * 0.3.3 修复：之前直接 `json.parseToJsonElement(bodyAsText())`，
   * 服务端被风控/重定向时返回空 body，kotlinx.serialization 会抛出
   * 「cannot read json element because of unexpected end of the input at path: $」，
   * 这条原始异常一路冒到播放页错误提示里，用户完全看不懂。
   * 现在空响应/HTML 都转换成带接口名和 HTTP 状态码的中文错误。
   */
  private fun parseJsonRoot(text: String, api: String, httpStatus: Int): JsonObject {
    if (text.isBlank()) {
      throw IllegalStateException("抖音${api}接口返回空响应(HTTP $httpStatus)，可能被风控拦截，请稍后重试")
    }
    val parsed = try {
      json.parseToJsonElement(text)
    } catch (t: Exception) {
      val snippet = text.trim().replace('\n', ' ').take(120)
      throw IllegalStateException("抖音${api}接口返回非 JSON 内容(HTTP $httpStatus)：$snippet")
    }
    return parsed as? JsonObject
      ?: throw IllegalStateException("抖音${api}接口返回异常（根节点不是 JSON 对象，HTTP $httpStatus）")
  }

  private suspend fun requestRoomEnter(url: String, webRid: String, cookie: String?) =
    client.get(url) {
      headers {
        append("User-Agent", DEFAULT_USER_AGENT)
        append("Referer", Env3.HOST + "/$webRid")
        append("Accept-Encoding", "identity")
        if (!cookie.isNullOrBlank()) append("Cookie", cookie)
      }
    }

  suspend fun fetchPartitionRooms(
    partition: String,
    partitionType: String,
    offset: Int,
    limit: Int,
    msToken: String,
  ): PartitionResult {
    val params = listOf(
      "aid" to "6383",
      "app_name" to "douyin_web",
      "live_id" to "1",
      "device_platform" to "web",
      "language" to "zh-CN",
      "enter_from" to "web_homepage_hot",
      "cookie_enabled" to "true",
      "screen_width" to "1920",
      "screen_height" to "1080",
      "browser_language" to "zh-CN",
      "browser_platform" to "Win32",
      "browser_name" to "Chrome",
      "browser_version" to "116.0.0.0",
      "count" to limit.toString(),
      "offset" to offset.toString(),
      "partition" to partition,
      "partition_type" to partitionType,
      "req_from" to "2",
      "msToken" to msToken,
    )
    val query = buildQuery(params)
    val sign = withContext(Dispatchers.Default) { generateABogus(query, DEFAULT_USER_AGENT) }
    val url = "${Env3.PARTITION_DETAIL}$query&a_bogus=${sign.encodeURLQueryComponent()}"
    val cookie = currentCookie()

    val response = client.get(url) {
      headers {
        append("User-Agent", DEFAULT_USER_AGENT)
        if (!cookie.isNullOrBlank()) append("Cookie", cookie)
      }
    }
    val text = response.bodyAsText()

    // 网络响应不可信（风控页会返回 HTML、data 可能是 null/字符串）：
    // 这里全部用安全转换，否则一次异常响应会让整个分区列表变成空。
    val root = parseJsonRoot(text, "分区列表", response.status.value)
    val status = (root["status_code"] as? JsonPrimitive)?.intOrNull ?: -1
    if (status != 0) {
      val msg = root.obj(listOf("data"))?.string(listOf("message"))
      throw IllegalStateException(msg ?: "抖音分区列表接口错误: status_code=$status")
    }

    val wrapper = root["data"] as? JsonObject ?: return PartitionResult(emptyList(), hasMore = false)
    val dataArr = wrapper["data"] as? JsonArray ?: return PartitionResult(emptyList(), hasMore = false)
    val rooms = dataArr.mapNotNull { entry ->
      val obj = entry as? JsonObject ?: return@mapNotNull null
      val webRid = obj["web_rid"].stringValueOrNull()?.trim().orEmpty()
      val room = (obj["room"] as? JsonObject) ?: return@mapNotNull null
      val title = room["title"].stringValueOrNull()?.trim().orEmpty()
      val owner = room.obj(listOf("owner"))
      val ownerNickname = owner?.string(listOf("nickname"))?.trim().orEmpty()
      val coverUrl = room.arr(listOf("cover", "url_list"))?.firstOrNull().stringValueOrNull()
      val avatarUrl = owner?.arr(listOf("avatar_thumb", "url_list"))?.firstOrNull().stringValueOrNull()
      val stats = room.obj(listOf("stats"))
      val userCountStr = (stats?.string(listOf("user_count_str")) ?: stats?.string(listOf("total_user_str"))).orEmpty()

      if (webRid.isBlank()) return@mapNotNull null
      DouyinRoom(
        webRid = webRid,
        title = title.ifBlank { "直播中" },
        ownerNickname = ownerNickname.ifBlank { "抖音主播" },
        coverUrl = coverUrl,
        avatarUrl = avatarUrl,
        userCountStr = userCountStr.ifBlank { "直播中" },
      )
    }

    val apiHasMore = (wrapper["has_more"] as? JsonPrimitive)?.booleanOrNull
    val hasMore = apiHasMore ?: (rooms.size == limit)
    return PartitionResult(rooms = rooms, hasMore = hasMore)
  }

  suspend fun fetchRoomEnter(webRid: String): EnterRoomResult {
    roomCacheGet(webRid)?.let { return it }

    val params = listOf(
      "aid" to "6383",
      "app_name" to "douyin_web",
      "live_id" to "1",
      "device_platform" to "web",
      "language" to "zh-CN",
      "browser_language" to "zh-CN",
      "browser_platform" to "Win32",
      "browser_name" to "Chrome",
      "browser_version" to "116.0.0.0",
      "web_rid" to webRid,
      "msToken" to "",
    )
    val query = buildQuery(params)
    val sign = withContext(Dispatchers.Default) { generateABogus(query, DEFAULT_USER_AGENT) }
    val url = "${Env3.ROOM_ENTER}$query&a_bogus=${sign.encodeURLQueryComponent()}"
    // 先用内存/磁盘里的凭据快照立刻发请求：get() 在 TTL 过期或上次失败时会同步去建
    // WebView（最多 8 秒），进房/出画就被它整体拖慢了。只有当彻底没有凭据时，
    // 才退回到 get() 等一次抓取。
    val cookieAtStart = cookieSource?.peek()
    var cookie = cookieAtStart ?: currentCookie()
    val startedAt = System.currentTimeMillis()

    var response = requestRoomEnter(url, webRid, cookie)
    var text = response.bodyAsText()
    // 进房耗时打点：区分「本地等凭据」和「服务端慢」，手机上没有 logcat 也能从
    // 应用内日志看出是哪一段慢（cookieLen=0 说明这次是裸请求）。
    AppLog.i(
      "DTV-Douyin",
      "room enter webRid=$webRid status=${response.status.value} len=${text.length} " +
        "cost=${System.currentTimeMillis() - startedAt}ms cookieLen=${cookie?.length ?: 0}",
    )

    // 空响应自愈：抖音不会对无效请求回 JSON 错误，而是直接给空 body / 风控页。
    // 这时先强制重抓一次 WebView 凭据（绕过 60 秒冷却）再重试一次，
    // 比直接把「空响应」抛给用户更有机会自动恢复。
    if (text.isBlank()) {
      AppLog.w("DTV-Douyin", "room enter empty body, refresh cookie & retry webRid=$webRid")
      // 整个进程 30 秒内只强制重抓一次：解析播放地址失败时会按画质连续重试多次，
      // 每次都建 WebView 重抓会把失败路径拖成几十秒（每次最多 8 秒）。
      if (shouldForceRefreshCookie()) {
        cookie = cookieSource?.refresh() ?: cookie
      }
      if (!cookie.isNullOrBlank()) {
        response = requestRoomEnter(url, webRid, cookie)
        text = response.bodyAsText()
      }
    }

    val msToken = response.headers["x-ms-token"]?.trim()?.takeIf { it.isNotBlank() }

    // 服务端下发的新凭据优先级最高：即使 WebView 取 Cookie 失败，一次接口
    // 响应也能把 ttwid / msToken 补回来，避免下次请求继续裸奔。
    val responseCookie = response.headers.getAll("Set-Cookie").orEmpty()
      .map { it.substringBefore(';').trim() }
      .filter { it.isNotBlank() }
      .joinToString("; ")
    if (responseCookie.isNotBlank()) cookieSource?.remember(responseCookie)

    val root = parseJsonRoot(text, "进房", response.status.value)
    val room = root.arr(listOf("data", "data"))?.firstOrNull() as? JsonObject
    val user = root.obj(listOf("data", "user"))
    val anchorName = user?.string(listOf("nickname"))
    val avatarUrl = user?.obj(listOf("avatar_thumb"))?.arr(listOf("url_list"))?.firstOrNull().stringValueOrNull()
    val title = room?.string(listOf("title"))
    val coverUrl = room?.obj(listOf("cover"))?.arr(listOf("url_list"))?.firstOrNull().stringValueOrNull()
    val stats = room?.obj(listOf("stats"))
    val viewerCountStr = (stats?.string(listOf("user_count_str")) ?: stats?.string(listOf("total_user_str")))
    val roomId = room?.get("id_str").stringValueOrNull()
      ?: room?.get("id").stringValueOrNull()

    val streamUrl = room?.obj(listOf("stream_url"))
    val hlsMap = streamUrl?.obj(listOf("hls_pull_url_map"))?.mapValues { it.value.stringValueOrNull().orEmpty() }.orEmpty()
    val flvMap = streamUrl?.obj(listOf("flv_pull_url"))?.mapValues { it.value.stringValueOrNull().orEmpty() }.orEmpty()

    // 参考 simple_live_core/douyin_site.dart 与 Simple-live 的 DouyinPlatform：
    // 画质清单在 stream_url.live_core_sdk_data.pull_data.options.qualities，
    // 具体地址在 pull_data.stream_data（一个 JSON 字符串）里按 sdk_key 分组。
    // 注意 live_core_sdk_data 挂在 stream_url 下面，不是房间对象的顶层字段。
    val sdkHls = linkedMapOf<String, String>()
    val sdkFlv = linkedMapOf<String, String>()
    val sdkOrder = mutableListOf<String>()
    runCatching {
      val pullData = streamUrl?.obj(listOf("live_core_sdk_data", "pull_data"))
      val rawStreamData = pullData?.string(listOf("stream_data")).orEmpty()
      if (rawStreamData.startsWith("{")) {
        val sdkData = json.parseToJsonElement(rawStreamData).jsonObject["data"]?.jsonObject
        val qualities = pullData
          ?.arr(listOf("options", "qualities"))
          .orEmpty()
          .mapNotNull { it as? JsonObject }
          .sortedByDescending { it["level"]?.jsonPrimitive?.intOrNull ?: 0 }
          .mapNotNull { it["sdk_key"].stringValueOrNull()?.trim()?.takeIf(String::isNotEmpty) }

        // qualities 偶尔为空（老版本页面），退化成 stream_data 里出现过的 key，
        // 顺序按 origin/uhd/hd/sd/ld 优先。
        val keys = if (qualities.isNotEmpty()) {
          qualities
        } else {
          val preferred = listOf("origin", "uhd", "hd", "sd", "ld")
          val present = sdkData?.keys.orEmpty()
          preferred.filter { present.contains(it) } + present.filterNot { preferred.contains(it) }
        }

        for (key in keys.distinct()) {
          val node = sdkData?.get(key)?.jsonObject ?: continue
          val main = node["main"]?.jsonObject
          val backup = node["backup"]?.jsonObject
          val hls = sequenceOf(main, backup)
            .mapNotNull { it?.get("hls").stringValueOrNull()?.trim()?.takeIf(String::isNotEmpty) }
            .firstOrNull()
            .orEmpty()
          val flv = sequenceOf(main, backup)
            .mapNotNull { it?.get("flv").stringValueOrNull()?.trim()?.takeIf(String::isNotEmpty) }
            .firstOrNull()
            .orEmpty()
          if (hls.isNotEmpty()) sdkHls[key] = hls
          if (flv.isNotEmpty()) sdkFlv[key] = flv
          if (hls.isNotEmpty() || flv.isNotEmpty()) sdkOrder.add(key)
        }
      }
    }

    val result = EnterRoomResult(
      title = title,
      anchorName = anchorName,
      avatarUrl = avatarUrl,
      coverUrl = coverUrl,
      viewerCountStr = viewerCountStr,
      roomId = roomId,
      msToken = msToken,
      hlsPullUrlMap = hlsMap.filterValues { it.isNotBlank() },
      flvPullUrlMap = flvMap.filterValues { it.isNotBlank() },
      sdkHlsUrlMap = sdkHls,
      sdkFlvUrlMap = sdkFlv,
      sdkQualityOrder = sdkOrder,
    )
    // 只缓存成功结果：失败/空响应不缓存，下一次进房必须重新请求。
    roomCachePut(webRid, result)
    return result
  }
}

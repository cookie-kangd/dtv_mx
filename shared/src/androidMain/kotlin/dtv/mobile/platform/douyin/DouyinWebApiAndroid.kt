package dtv.mobile.platform.douyin
import dtv.mobile.platform.Env3

import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.request.headers
import io.ktor.client.statement.bodyAsText
import io.ktor.http.encodeURLQueryComponent
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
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

    val text = client.get(url) {
      headers {
        append("User-Agent", DEFAULT_USER_AGENT)
        if (!cookie.isNullOrBlank()) append("Cookie", cookie)
      }
    }.bodyAsText()

    // 网络响应不可信（风控页会返回 HTML、data 可能是 null/字符串）：
    // 这里全部用安全转换，否则一次异常响应会让整个分区列表变成空。
    val root = json.parseToJsonElement(text) as? JsonObject
      ?: throw IllegalStateException("抖音分区列表接口返回异常（非 JSON 对象）")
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
    val cookie = currentCookie()

    val response = client.get(url) {
      headers {
        append("User-Agent", DEFAULT_USER_AGENT)
        append("Referer", Env3.HOST + "/$webRid")
        append("Accept-Encoding", "identity")
        if (!cookie.isNullOrBlank()) append("Cookie", cookie)
      }
    }
    val text = response.bodyAsText()
    val msToken = response.headers["x-ms-token"]?.trim()?.takeIf { it.isNotBlank() }

    // 服务端下发的新凭据优先级最高：即使 WebView 取 Cookie 失败，一次接口
    // 响应也能把 ttwid / msToken 补回来，避免下次请求继续裸奔。
    val responseCookie = response.headers.getAll("Set-Cookie").orEmpty()
      .map { it.substringBefore(';').trim() }
      .filter { it.isNotBlank() }
      .joinToString("; ")
    if (responseCookie.isNotBlank()) cookieSource?.remember(responseCookie)

    val root = json.parseToJsonElement(text) as? JsonObject
      ?: throw IllegalStateException("抖音进房接口返回异常（非 JSON 对象）")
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

    return EnterRoomResult(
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
  }
}

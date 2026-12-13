package dtv.mobile.platform.bilibili
import dtv.mobile.platform.Env4
import dtv.mobile.util.AppLog

import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.request.headers
import io.ktor.client.statement.bodyAsText
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull

class BilibiliStreamUrlResolverAndroid(
  private val client: HttpClient,
  private val cookieProvider: () -> String?,
) {
  private val json = Json { ignoreUnknownKeys = true; isLenient = true }

  private fun JsonElement?.stringValueOrNull(): String? {
    val p = this as? kotlinx.serialization.json.JsonPrimitive ?: return null
    if (p is JsonNull) return null
    return p.content
  }

  private fun JsonElement?.longValueOrNull(): Long? {
    return (this as? kotlinx.serialization.json.JsonPrimitive)?.longOrNull
  }

  suspend fun resolve(roomId: String, qn: Int? = null): String {
    var root = parseRoot(requestPlayInfo(roomId, qn ?: DEFAULT_QN))
    // 未指定画质、或请求的是「原画/最高」（qn=10000）时，都有必要看一眼服务端
    // accept_qn 里是否还有 4K(20000)/杜比(30000)：
    // 固定 10000 的话，登录且账号有权限时也永远拿不到 4K。
    // 判定抽到 BilibiliQualityPolicy（纯逻辑 + 单测），未登录时不会再白打一次请求。
    if (qn == null || qn >= BilibiliQualityPolicy.ORIGINAL_QN) {
      val summary = qualitySummary(root)
      val best = summary.acceptQn.maxOrNull() ?: DEFAULT_QN
      if (BilibiliQualityPolicy.shouldUpgrade(qn, best, summary.currentQn)) {
        val upgraded = runCatching { parseRoot(requestPlayInfo(roomId, best)) }.getOrNull()
        // 未登录时服务端会无视 qn、照样下发 current_qn=250（超清）。只有确认
        // 这次请求真的升档成功、且确实拿到了流，才替换第一次的结果，
        // 避免白跑一次请求还把可用流换没。
        val upgradedQn = upgraded?.let { qualitySummary(it).currentQn } ?: 0
        if (upgraded != null &&
          upgradedQn > (summary.currentQn ?: 0) &&
          upgraded.hasPlayStream()
        ) {
          root = upgraded
        } else {
          AppLog.i(
            "DTV-Bili",
            "qn upgrade skipped roomId=$roomId requested=$best current=${summary.currentQn} upgraded=$upgradedQn",
          )
        }
      }
    }

    val streams =
      root["data"]?.jsonObject
        ?.get("playurl_info")?.jsonObject
        ?.get("playurl")?.jsonObject
        ?.get("stream")?.jsonArray
        ?: error("B站播放数据为空")

    data class Candidate(val baseUrl: String, val host: String, val extra: String)

    fun candidatesOfStream(stream: JsonObject): List<Candidate> {
      val formats = stream["format"]?.jsonArray ?: return emptyList()
      return formats.flatMap { f ->
        val formatObj = f.jsonObject
        val codecs = formatObj["codec"]?.jsonArray ?: return@flatMap emptyList()
        codecs.mapNotNull { c ->
          val codecObj = c.jsonObject
          val baseUrl = codecObj["base_url"].stringValueOrNull()?.trim().orEmpty()
          if (baseUrl.isBlank()) return@mapNotNull null
          val urlInfo0 = codecObj["url_info"]?.jsonArray?.firstOrNull()?.jsonObject
          val host = urlInfo0?.get("host").stringValueOrNull()?.trim().orEmpty()
          val extra = urlInfo0?.get("extra").stringValueOrNull()?.trim().orEmpty()
          if (host.isBlank()) return@mapNotNull null
          Candidate(baseUrl = baseUrl, host = host, extra = extra)
        }
      }
    }

    val all = streams.flatMap { candidatesOfStream(it.jsonObject) }
    if (all.isEmpty()) error("B站未解析到播放地址")

    fun score(c: Candidate): Int {
      val b = c.baseUrl.lowercase()
      return when {
        b.contains("index.m3u8") -> 0
        b.contains(".m3u8") -> 1
        b.contains(".flv") -> 2
        else -> 9
      }
    }

    val best = all.minBy { score(it) }
    val extraPart = best.extra.trimStart('?', '&')
    val base = best.baseUrl
    val joiner = when {
      extraPart.isEmpty() -> ""
      base.endsWith("?") || base.endsWith("&") -> ""
      base.contains("?") -> "&"
      else -> "?"
    }
    return buildString {
      append(best.host.trimEnd('/'))
      append(base)
      if (extraPart.isNotEmpty()) {
        append(joiner)
        append(extraPart)
      }
    }
  }

  private suspend fun requestPlayInfo(roomId: String, qn: Int): String =
    client.get(
      "${Env4.ROOM_PLAY_INFO}$roomId&protocol=0,1&format=0,1,2&codec=0,1&qn=$qn&platform=web",
    ) {
      headers {
        append("User-Agent", "Mozilla/5.0")
        append("Referer", Env4.LIVE_HOST + "/")
        val cookie = cookieProvider()?.trim().orEmpty()
        if (cookie.isNotEmpty()) append("Cookie", cookie)
      }
    }.bodyAsText()

  private fun parseRoot(text: String): JsonObject {
    // 0.3.4：空响应/风控页不再把序列化库的原始异常抛到播放页，
    // 统一成用户能看懂的中文提示（同时保留日志里的接口上下文）。
    if (text.isBlank()) error("B站播放地址接口返回空响应，请稍后重试")
    val root = try {
      json.parseToJsonElement(text).jsonObject
    } catch (t: Exception) {
      error("B站播放地址接口返回异常，请稍后重试")
    }
    val code = root["code"].longValueOrNull() ?: -1L
    if (code != 0L) error("B站播放地址获取失败: code=$code")
    return root
  }

  /** 服务端是否真的下发了可用的 stream（用于判断“升档”请求是否白跑一趟）。 */
  private fun JsonObject.hasPlayStream(): Boolean {
    val streams = this["data"]?.jsonObject
      ?.get("playurl_info")?.jsonObject
      ?.get("playurl")?.jsonObject
      ?.get("stream")?.jsonArray
      ?: return false
    return streams.any { stream ->
      stream.jsonObject["format"]?.jsonArray.orEmpty().any { format ->
        format.jsonObject["codec"]?.jsonArray.orEmpty().any { codec ->
          !codec.jsonObject["base_url"].stringValueOrNull().isNullOrBlank()
        }
      }
    }
  }

  /** 从 playurl_info 里取 accept_qn / current_qn，决定还能不能要到更高档。 */
  private fun qualitySummary(root: JsonObject): QualitySummary {
    val playurl = root["data"]?.jsonObject
      ?.get("playurl_info")?.jsonObject
      ?.get("playurl")?.jsonObject
      ?: return QualitySummary(emptyList(), null)
    var current: Int? = null
    val accept = mutableListOf<Int>()
    playurl["stream"]?.jsonArray?.forEach { streamElement ->
      streamElement.jsonObject["format"]?.jsonArray?.forEach { formatElement ->
        formatElement.jsonObject["codec"]?.jsonArray?.forEach { codecElement ->
          val codec = codecElement.jsonObject
          (codec["current_qn"] as? JsonPrimitive)?.intOrNull?.let { current = it }
          codec["accept_qn"]?.jsonArray?.forEach { qnElement ->
            (qnElement as? JsonPrimitive)?.intOrNull?.let { accept.add(it) }
          }
        }
      }
    }
    return QualitySummary(acceptQn = accept.distinct().sorted(), currentQn = current)
  }

  private data class QualitySummary(val acceptQn: List<Int>, val currentQn: Int?)

  private companion object {
    const val DEFAULT_QN = 10000
  }
}

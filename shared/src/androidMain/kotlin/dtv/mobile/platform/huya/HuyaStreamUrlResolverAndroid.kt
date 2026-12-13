package dtv.mobile.platform.huya
import dtv.mobile.platform.Env2

import dtv.mobile.util.AppLog
import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.request.headers
import io.ktor.client.statement.bodyAsText
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.net.URLDecoder
import java.security.MessageDigest
import java.util.Base64
import kotlin.math.abs
import kotlin.random.Random

class HuyaStreamUrlResolverAndroid(
  private val client: HttpClient,
  private val config: HuyaSourceConfig = HuyaSourceConfig(),
) {
  companion object {
    // 直播间页面里 stream 块的截取正则：原先在 hasCandidates / parseCandidates
    // 里各写了一份，每次调用（含每次重试）都要重新编译一次，而且这是 DOTALL 的
    // .*? 要扫整页 HTML。提到 companion 复用一份。
    private val STREAM_BLOCK_REGEX = Regex("(?s)stream:\\s*(\\{\"data\".*?),\"iWebDefaultBitRate\"")
  }

  private val json = Json { ignoreUnknownKeys = true; isLenient = true }

  private fun JsonElement?.stringValueOrNull(): String? {
    val p = this as? kotlinx.serialization.json.JsonPrimitive ?: return null
    if (p is JsonNull) return null
    return p.content
  }

  private fun md5Hex(input: String): String {
    val bytes = MessageDigest.getInstance("MD5").digest(input.toByteArray())
    val sb = StringBuilder(bytes.size * 2)
    for (b in bytes) sb.append(String.format("%02x", b))
    return sb.toString()
  }

  private fun enforceHttps(url: String): String {
    return when {
      url.startsWith("https://") -> url
      url.startsWith("http://") -> "https://${url.removePrefix("http://")}"
      else -> url
    }
  }

  private fun enforceHttp(url: String): String {
    return when {
      url.startsWith("http://") -> url
      url.startsWith("https://") -> "http://${url.removePrefix("https://")}"
      else -> url
    }
  }

  private fun parseQuery(qs: String): Map<String, String> {
    val trimmed = qs.trim().trimStart('?', '&')
    if (trimmed.isBlank()) return emptyMap()
    return trimmed.split('&')
      .mapNotNull { kv ->
        val idx = kv.indexOf('=')
        if (idx <= 0) return@mapNotNull null
        val k = kv.substring(0, idx)
        val v = kv.substring(idx + 1)
        k to v
      }.toMap()
  }

  private fun urlDecodeOnce(s: String): String {
    return runCatching { URLDecoder.decode(s, "UTF-8") }.getOrDefault(s)
  }

  private fun currentMillis(): Long = System.currentTimeMillis()

  suspend fun isLive(roomId: String): Boolean {
    suspend fun fetchHtml(useMobileHeaders: Boolean): String {
      val url = "${Env2.HOST}/$roomId"
      return client.get(url) {
        headers {
          if (useMobileHeaders) {
            append("User-Agent", config.iosUserAgent)
            append("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
            append("Referer", Env2.MOBILE_HOST + "/")
          } else {
            append("User-Agent", config.desktopUserAgent)
            append("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,image/avif,image/webp,*/*;q=0.8")
            append("Referer", Env2.HOST + "/")
          }
          append("Accept-Language", "zh-CN,zh;q=0.9,en-US;q=0.6,en;q=0.4")
          append("Cookie", config.webH5Cookie)
        }
      }.bodyAsText()
    }

    fun hasCandidates(html: String): Boolean {
      val re = STREAM_BLOCK_REGEX
      val match = re.find(html) ?: return false
      val jsonStr = match.groupValues[1] + "}"
      val value = runCatching { json.parseToJsonElement(jsonStr).jsonObject }.getOrNull() ?: return false
      val dataList = value["data"]?.jsonArray ?: return false
      val first = dataList.firstOrNull()?.jsonObject ?: return false
      val streamInfoList = first["gameStreamInfoList"]?.jsonArray ?: return false
      return streamInfoList.isNotEmpty()
    }

    val htmlDesktop = fetchHtml(useMobileHeaders = false)
    if (hasCandidates(htmlDesktop)) return true
    val htmlMobile = fetchHtml(useMobileHeaders = true)
    return hasCandidates(htmlMobile)
  }

  private fun generateWebAntiCode(streamName: String, antiCode: String): String {
    val sanitized = antiCode.replace("&amp;", "&")
    val params = parseQuery(sanitized)
    val fmValue = params["fm"] ?: error("虎牙播放地址解析失败（anti-code 缺少 fm）")
    val ctype = params["ctype"] ?: error("虎牙播放地址解析失败（anti-code 缺少 ctype）")
    val fs = params["fs"] ?: error("虎牙播放地址解析失败（anti-code 缺少 fs）")

    val fmDecoded = urlDecodeOnce(fmValue)
    val fmPlain = String(Base64.getDecoder().decode(fmDecoded))
    val wsPrefix = fmPlain.split('_').firstOrNull().orEmpty()
    if (wsPrefix.isBlank()) error("虎牙播放地址解析失败（anti-code 无法解析）")

    val paramsT = config.paramsT
    val sdkVersion = config.sdkVersion
    val t13 = currentMillis()
    val sdkSid = t13

    val uid = 1_400_000_000_000L + abs(Random.nextLong()) % 10_000_000_000L
    val seqId = uid + sdkSid
    val wsTime = java.lang.Long.toHexString((t13 + 110_624L) / 1000L)

    val uuidSeed = (t13 % 10_000_000_000L) * 1000L + (abs(Random.nextLong()) % 1000L)
    val initUuid = uuidSeed % 4_294_967_295L

    val wsSecretHash = md5Hex("$seqId|$ctype|$paramsT")
    val wsSecretPlain = "${wsPrefix}_${uid}_${streamName}_${wsSecretHash}_${wsTime}"
    val wsSecretMd5 = md5Hex(wsSecretPlain)

    val parts = listOf(
      "wsSecret" to wsSecretMd5,
      "wsTime" to wsTime,
      "seqid" to seqId.toString(),
      "ctype" to ctype,
      "ver" to "1",
      "fs" to fs,
      "uuid" to initUuid.toString(),
      "u" to uid.toString(),
      "t" to paramsT.toString(),
      "sv" to sdkVersion.toString(),
      "sdk_sid" to sdkSid.toString(),
      "codec" to "264",
    )
    return parts.joinToString("&") { (k, v) -> "$k=$v" }
  }

  private fun adjustTxStreamUrl(url: String, cdn: String): String {
    if (!cdn.equals("tx", ignoreCase = true)) return enforceHttp(url)
    val replacedCtype = url.replace("&ctype=tars_mp", "&ctype=huya_webh5")
    val replacedFs = replacedCtype.replace("&fs=bhct", "&fs=bgct")
    return enforceHttp(replacedFs)
  }

  suspend fun resolve(roomId: String, quality: String? = null): String {
    suspend fun fetchHtml(useMobileHeaders: Boolean): String {
      val url = "${Env2.HOST}/$roomId"
      return client.get(url) {
        headers {
          if (useMobileHeaders) {
            append("User-Agent", config.iosUserAgent)
            append("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
            append("Referer", Env2.MOBILE_HOST + "/")
          } else {
            append("User-Agent", config.desktopUserAgent)
            append("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,image/avif,image/webp,*/*;q=0.8")
            append("Referer", Env2.HOST + "/")
          }
          append("Accept-Language", "zh-CN,zh;q=0.9,en-US;q=0.6,en;q=0.4")
          append("Cookie", config.webH5Cookie)
        }
      }.bodyAsText()
    }

    fun parseCandidates(html: String): HuyaParsed {
      val re = STREAM_BLOCK_REGEX
      val match = re.find(html) ?: return HuyaParsed()
      val jsonStr = match.groupValues[1] + "}"
      // 必须 runCatching：同文件 hasCandidates() 做了保护、这里却没有。
      // 页面结构一变（正则截出的片段不是合法 JSON）就会直接抛异常，
      // 把整个「解析虎牙画质」流程打断，而不是安静地返回空列表走兜底。
      val value = runCatching { json.parseToJsonElement(jsonStr).jsonObject }.getOrNull()
        ?: return HuyaParsed()
      // 画质档位来自页面顶层的 vMultiStreamInfo：iBitRate 就是播放地址里的 ratio。
      // 参考 simple_live_core/huya_site.dart，原画 iBitRate=0，蓝光4M=4000 以此类推。
      val qualities = value["vMultiStreamInfo"]?.jsonArray.orEmpty().mapNotNull { item ->
        val obj = item as? JsonObject ?: return@mapNotNull null
        val bitRate = obj["iBitRate"]?.jsonPrimitive?.intOrNull ?: return@mapNotNull null
        val label = obj["sDisplayName"].stringValueOrNull()?.trim().orEmpty()
        HuyaQuality(
          id = bitRate.toString(),
          label = when {
            label.isNotEmpty() -> label
            bitRate == 0 -> "原画"
            else -> "${bitRate / 1000}M"
          },
          bitRate = bitRate,
        )
      }.distinctBy { it.bitRate }

      val dataList = value["data"]?.jsonArray ?: return HuyaParsed(qualities = qualities)
      val first = dataList.firstOrNull()?.jsonObject ?: return HuyaParsed(qualities = qualities)
      val streamInfoList = first["gameStreamInfoList"]?.jsonArray
        ?: return HuyaParsed(qualities = qualities)

      val candidates = streamInfoList.mapNotNull { item ->
        val obj = item.jsonObject
        val cdn = obj["sCdnType"].stringValueOrNull().orEmpty()
        val flvUrl = obj["sFlvUrl"].stringValueOrNull().orEmpty()
        val streamName = obj["sStreamName"].stringValueOrNull().orEmpty()
        val suffix = obj["sFlvUrlSuffix"].stringValueOrNull().orEmpty()
        val anti = obj["sFlvAntiCode"].stringValueOrNull().orEmpty()
        if (flvUrl.isBlank() || streamName.isBlank() || suffix.isBlank() || anti.isBlank()) return@mapNotNull null
        val antiParams = generateWebAntiCode(streamName, anti)
        val base = enforceHttp("${flvUrl.trimEnd('/')}/$streamName.$suffix?$antiParams")
        cdn to base
      }
      return HuyaParsed(candidates = candidates, qualities = qualities)
    }

    val htmlDesktop = fetchHtml(useMobileHeaders = false)
    val desktopParsed = parseCandidates(htmlDesktop)
    val parsed = if (desktopParsed.candidates.isNotEmpty()) {
      desktopParsed
    } else {
      val htmlMobile = fetchHtml(useMobileHeaders = true)
      parseCandidates(htmlMobile)
    }

    AppLog.i(
      "DTV-Huya",
      "stream candidates roomId=$roomId: " + parsed.candidates.joinToString { (cdn, u) -> "$cdn=${u.take(64)}" },
    )

    // 择优规则抽到 HuyaStreamPolicy（纯逻辑 + 单测），并支持按配置屏蔽失效 CDN。
    val selected = HuyaStreamPolicy.select(parsed.candidates, config.excludedCdns)
      ?: error("虎牙未找到可用播放地址")

    val bitRate = HuyaQualityPolicy.resolveBitRate(
      quality = quality,
      options = parsed.qualities.map { HuyaQualityOption(label = it.label, bitRate = it.bitRate) },
    )
    val adjusted = adjustTxStreamUrl(selected.second, selected.first)
    // Workaround: prefer http to avoid TLS/SNI host validation issues on some CDN redirects.
    val finalUrl = buildString {
      append(enforceHttp(adjusted))
      // 不要在这里再追加 codec=264：generateWebAntiCode() 生成的 anti-code 里已经带了。
      // 实测重复参数会让部分 CDN 直接 403（同一路流只带一次时 200）。
      //
      // ratio 才是真正决定码率的参数：页面 iBitRate=0 的「原画」档实际是默认 2500K，
      // 显式 ratio=8000/20000 才有 8M/20M 码率（见 HuyaQualityPolicy）。
      if (bitRate > 0) append("&ratio=").append(bitRate)
    }
    AppLog.i(
      "DTV-Huya",
      "selected stream roomId=$roomId cdn=${selected.first} bitRate=$bitRate " +
        "options=${parsed.qualities.joinToString { "${it.label}:${it.bitRate}" }} url=${finalUrl.take(96)}",
    )
    return finalUrl
  }

  data class HuyaQuality(val id: String, val label: String, val bitRate: Int)

  private data class HuyaParsed(
    val candidates: List<Pair<String, String>> = emptyList(),
    val qualities: List<HuyaQuality> = emptyList(),
  )
}

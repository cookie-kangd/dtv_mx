package dtv.mobile.platform.douyu
import dtv.mobile.platform.Env1

import android.content.Context
import dtv.mobile.repo.DouyuPlayInfo
import dtv.mobile.repo.DouyuPlayVariant
import dtv.mobile.util.AppLog
import dtv.mobile.util.decodeHtmlEntities
import dtv.mobile.util.jsonElementToInt
import dtv.mobile.util.jsonElementToString
import io.ktor.client.HttpClient
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.request.get
import io.ktor.client.request.headers
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.contentType
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import java.net.URLEncoder
import java.security.MessageDigest
import kotlin.math.roundToLong

class DouyuStreamUrlResolverAndroid(
  private val appContext: Context,
  private val client: HttpClient,
  private val config: DouyuSourceConfig = DouyuSourceConfig(),
) {
  private val signer = DouyuJsSignerAndroid(appContext)
  private val json = Json {
    ignoreUnknownKeys = true
    isLenient = true
  }

  suspend fun resolve(
    roomId: String,
    quality: String? = null,
    cdn: String? = null,
  ): String = withContext(Dispatchers.IO) {
    val (realRoomId, isLive) = fetchRoomDetail(roomId)
    if (!isLive) error("主播未开播")

    val sign = signParams(realRoomId)
    val playInfo = getPlayQualities(realRoomId, sign)

    val selectedRate = resolveRate(quality, playInfo.variants)
      // Douyu uses rate=0 for "原画" (best). Treat empty quality (auto) as "原画" first.
      ?: playInfo.variants.firstOrNull { it.rate == 0 }?.rate
      ?: playInfo.variants.maxOfOrNull { it.rate }
      ?: 0
    val selectedCdn = selectCdn(cdn, playInfo.cdns)

    getPlayUrl(realRoomId, sign, selectedRate, selectedCdn)
  }

  suspend fun fetchPlayInfo(roomId: String): DouyuPlayInfo = withContext(Dispatchers.IO) {
    val (realRoomId, isLive) = fetchRoomDetail(roomId)
    if (!isLive) error("主播未开播")
    val sign = signParams(realRoomId)
    val playInfo = getPlayQualities(realRoomId, sign)
    DouyuPlayInfo(
      cdns = playInfo.cdns,
      variants = playInfo.variants.map { DouyuPlayVariant(name = it.name, rate = it.rate, bit = it.bit) },
    )
  }

  suspend fun isLive(roomId: String): Boolean = withContext(Dispatchers.IO) {
    fetchRoomDetail(roomId).second
  }

  /**
   * 斗鱼接口响应统一解析：空响应 / 风控 HTML 时给出可读中文提示，
   * 不把 kotlinx.serialization 的原始异常文案抛到播放页。
   */
  private fun <T> decodeDouyu(api: String, text: String, decode: () -> T): T {
    if (text.isBlank()) error("斗鱼${api}接口返回空响应，请稍后重试")
    return try {
      decode()
    } catch (t: Exception) {
      error("斗鱼${api}接口返回异常，请稍后重试")
    }
  }

  private suspend fun fetchRoomDetail(roomId: String): Pair<String, Boolean> {
    val url = "${Env1.BETARD}$roomId"
    val httpResp = client.get(url) { douyuHeaders(roomId) }
    val text = httpResp.bodyAsText().trim()
    val resp = decodeDouyu("房间信息", text) { json.decodeFromString(DouyuBetardResponse.serializer(), text) }
    val room = resp.room ?: error("Missing room data")
    val realRoomId = jsonElementToString(room.roomId)?.trim().orEmpty()
    if (realRoomId.isEmpty()) error("Invalid room_id")
    val showStatus = jsonElementToInt(room.showStatus) ?: 0
    return realRoomId to (showStatus == 1)
  }

  /**
   * 签名参数。优先走新版 `websec/getEncryption` + `getH5PlayV1`
   * （与 SlotSun/dart_simple_live 的 `DouyuUtils.sign` 一致：`ver=Douyu_new`、`hevc=1`），
   * 新版任何一步失败就回退旧 `homeH5Enc` + JS 签名，保证至少还能播。
   */
  private suspend fun signParams(roomId: String): DouyuSign {
    // 不能用 runCatching：它会把 CancellationException 也吞掉，导致切房/退出时
    // 请求协程被取消却「成功回退」到 legacy 签名，继续跑完整条旧链路（白耗流量与 JS 线程）。
    val modern = try {
      modernSign(roomId)
    } catch (c: kotlin.coroutines.cancellation.CancellationException) {
      throw c
    } catch (t: Throwable) {
      AppLog.w(TAG, "douyu modern sign failed: ${t.message}")
      null
    }
    if (modern != null) return DouyuSign(base = modern, useV1 = true)
    return DouyuSign(base = legacySign(roomId), useV1 = false)
  }

  private suspend fun legacySign(roomId: String): String {
    val script = getHomeH5Enc(roomId)
    val ts = (System.currentTimeMillis() / 1000.0).roundToLong()
    val signed = signer.signParams(
      homeH5EncScript = script,
      roomId = roomId,
      did = config.did,
      tsSeconds = ts,
    )
    return "$signed&ver=${config.webVer}&iar=1&ive=1&hevc=0&fa=0"
  }

  /** 新版签名：secret 叠 enc_time 次 md5(secret + key)，auth = md5(secret + key + salt)。 */
  private suspend fun modernSign(roomId: String): String {
    val enc = fetchEncryption()
    val key = enc.key?.trim().orEmpty()
    val rand = enc.randStr?.trim().orEmpty()
    val encData = enc.encData?.trim().orEmpty()
    if (key.isEmpty() || rand.isEmpty() || encData.isEmpty()) error("douyu enc data incomplete")

    var secret = rand
    repeat(enc.encTime.coerceIn(1, 10)) { secret = md5Hex(secret + key) }
    val ts = System.currentTimeMillis() / 1000L
    val salt = if (enc.isSpecial == 1) "" else "$roomId$ts"
    val auth = md5Hex(secret + key + salt)
    val encodedEncData = URLEncoder.encode(encData, "UTF-8")
    return buildString {
      append("enc_data=").append(encodedEncData)
      append("&tt=").append(ts)
      append("&did=").append(config.did)
      append("&auth=").append(auth)
      append("&ver=Douyu_new&hevc=1&fa=0&ive=0")
    }
  }

  private suspend fun fetchEncryption(): DouyuEncData {
    val now = System.currentTimeMillis()
    cachedEnc?.let { cached ->
      if (now - cachedEncAtMillis < ENC_CACHE_MILLIS) return cached
    }
    val text = client.get("${Env1.WEBSEC_ENC}${config.did}") { douyuHeaders("") }
      .bodyAsText().trim()
    val resp = decodeDouyu("签名参数", text) { json.decodeFromString(DouyuEncResponse.serializer(), text) }
    val data = resp.data ?: error("douyu getEncryption error ${resp.error}")
    cachedEnc = data
    cachedEncAtMillis = now
    return data
  }

  private suspend fun postPlay(roomId: String, payload: String, useV1: Boolean): DouyuH5PlayResponse {
    val endpoint = if (useV1) Env1.H5_PLAY_V1 else Env1.H5_PLAY
    val text = client.post("$endpoint$roomId") {
      contentType(ContentType.Application.FormUrlEncoded)
      douyuHeaders(roomId)
      setBody(payload)
    }.bodyAsText().trim()
    return decodeDouyu("播放信息", text) { json.decodeFromString(DouyuH5PlayResponse.serializer(), text) }
  }

  /** 取一次播放信息；新版签名被服务端拒绝（error != 0）时退回旧签名重试一次。 */
  private suspend fun fetchPlay(roomId: String, sign: DouyuSign, suffix: String): DouyuH5PlayResponse {
    val modern = postPlay(roomId, sign.base + suffix, sign.useV1)
    if (!sign.useV1 || modern.error == 0) return modern
    AppLog.w(TAG, "douyu v1 play failed (${modern.error}), falling back to legacy sign")
    val legacy = DouyuSign(base = legacySign(roomId), useV1 = false)
    return postPlay(roomId, legacy.base + suffix, false)
  }

  private suspend fun getHomeH5Enc(roomId: String): String {
    val url = "${Env1.HOME_H5_ENC}$roomId"
    val httpResp = client.get(url) { douyuHeaders(roomId) }
    val text = httpResp.bodyAsText().trim()
    val resp = decodeDouyu("签名脚本", text) { json.decodeFromString(DouyuHomeH5EncResponse.serializer(), text) }
    if (resp.error != 0) error("homeH5Enc error: ${resp.error}")
    val key = "room$roomId"
    return resp.data?.get(key) ?: error("Missing homeH5Enc data")
  }

  private suspend fun getPlayQualities(roomId: String, sign: DouyuSign): InternalPlayInfo {
    val resp = fetchPlay(roomId, sign, "&cdn=&rate=-1")
    if (resp.error != 0) error("getH5Play error ${resp.error}: ${resp.msg ?: "failed"}")
    val data = resp.data ?: error("No data field in response")

    val cdns = data.cdnsWithName.orEmpty().mapNotNull { it.cdn?.trim() }.filter { it.isNotEmpty() }
      .sortedWith(compareBy({ it.startsWith("scdn") }, { it }))
    val variants = data.multirates.orEmpty().mapNotNull { raw ->
      val name = raw.name?.trim().orEmpty()
      val rate = raw.rate
      if (name.isEmpty() || rate == null) return@mapNotNull null
      DouyuRateVariant(name = name, rate = rate, bit = raw.bit)
    }
    return InternalPlayInfo(
      variants = variants,
      cdns = if (cdns.isNotEmpty()) cdns else listOf(config.defaultCdn),
    )
  }

  private suspend fun getPlayUrl(roomId: String, sign: DouyuSign, rate: Int, cdn: String): String {
    val resp = fetchPlay(roomId, sign, "&cdn=$cdn&rate=$rate")
    if (resp.error != 0) error("getH5Play error ${resp.error}: ${resp.msg ?: "failed"}")
    val data = resp.data ?: error("No data field in response")
    val rtmpUrl = data.rtmpUrl ?: error("No rtmp_url field")
    val rtmpLive = data.rtmpLive?.let(::decodeHtmlEntities) ?: error("No rtmp_live field")
    val playUrl = "$rtmpUrl/$rtmpLive"
    // fcdn=ws + expire=300 的临时直链会在 5 分钟后被切断，追加 expire=0 兜底。
    // 见 DouyuPlayUrlPolicy（参考 simple_live_core/douyu_site.dart 的同名处理）。
    val stabilized = DouyuPlayUrlPolicy.stabilize(playUrl)
    if (stabilized != playUrl) {
      AppLog.i(TAG, "douyu short-lease ws cdn stabilized with expire=0")
    }
    return stabilized
  }

  private fun md5Hex(input: String): String {
    val bytes = MessageDigest.getInstance("MD5").digest(input.toByteArray(Charsets.UTF_8))
    return buildString(bytes.size * 2) {
      for (b in bytes) {
        val v = b.toInt() and 0xFF
        append(HEX_CHARS[v ushr 4])
        append(HEX_CHARS[v and 0x0F])
      }
    }
  }

  private fun HttpRequestBuilder.douyuHeaders(roomId: String) {
    headers {
      set(HttpHeaders.Referrer, Env1.HOST + "/$roomId")
      set(HttpHeaders.UserAgent, config.userAgent)
      // 显式注入的 cookie 优先（登录态 / 刷新后的凭据）；
      // 未注入时用匿名态标准 cookie —— 参考 SlotSun/dart_simple_live 的
      // `DouyuUtils.requestHeader`，它对所有请求都带 `dy_did=<did>; acf_did=<did>`，
      // 而旧实现完全不带 Cookie，风控更容易把会话判定为无设备。
      // did 从 config 读，保证 config.copy(did = ...) 后的 cookie 与签名参数一致。
      val cookie = config.cookieProvider()?.trim()?.takeIf { it.isNotEmpty() }
        ?: "dy_did=${config.did}; acf_did=${config.did}"
      set(HttpHeaders.Cookie, cookie)
    }
  }

  private fun selectCdn(requested: String?, available: List<String>): String {
    val target = requested?.trim()?.lowercase().orEmpty()
    if (target.isNotEmpty()) {
      available.firstOrNull { it.lowercase() == target }?.let { return it }
    }
    return available.firstOrNull() ?: config.defaultCdn
  }

  private fun resolveRate(quality: String?, variants: List<DouyuRateVariant>): Int? {
    if (variants.isEmpty()) return null
    val q = quality?.trim().orEmpty()
    if (q.isEmpty()) return null
    val lower = q.lowercase()

    q.toIntOrNull()?.let { requested ->
      return variants.firstOrNull { it.rate == requested }?.rate ?: requested
    }

    variants.firstOrNull { it.name.equals(q, ignoreCase = true) }?.let { return it.rate }

    val canonical = when {
      q.contains('原') || lower == "origin" -> "原画"
      q.contains('高') || lower == "high" -> "高清"
      q.contains('标') || lower == "standard" -> "标清"
      else -> q
    }
    variants.firstOrNull { it.name.equals(canonical, ignoreCase = true) }?.let { return it.rate }

    fun findByKeyword(vararg keywords: String): Int? {
      for (k in keywords) {
        variants.firstOrNull { it.name.contains(k) }?.let { return it.rate }
      }
      return null
    }

    return when (canonical) {
      "原画" -> {
        variants.firstOrNull { it.rate == 0 }?.rate
          ?: findByKeyword("原画", "蓝光8M", "蓝光")
          ?: variants.minOfOrNull { it.rate }
      }
      "高清" -> {
        findByKeyword("高清")
          ?: variants.firstOrNull { it.rate == 2 }?.rate
          ?: variants.firstOrNull { it.rate == 4 }?.rate
          ?: findByKeyword("蓝光4M", "蓝光")
          ?: findByKeyword("超清")
          ?: variants.filter { it.rate != 0 }.maxByOrNull { it.bit ?: 0 }?.rate
          ?: variants.filter { it.rate != 0 }.maxOfOrNull { it.rate }
      }
      "标清" -> {
        findByKeyword("标清")
          ?: findByKeyword("流畅")
          ?: findByKeyword("普清")
          ?: variants.firstOrNull { it.rate == 1 }?.rate
          ?: variants.filter { it.rate != 0 }.minByOrNull { it.bit ?: Int.MAX_VALUE }?.rate
          ?: variants.filter { it.rate != 0 }.minOfOrNull { it.rate }
      }
      else -> findByKeyword(canonical)
    }
  }

  private data class DouyuRateVariant(
    val name: String,
    val rate: Int,
    val bit: Int?,
  )

  private data class InternalPlayInfo(
    val variants: List<DouyuRateVariant>,
    val cdns: List<String>,
  )

  /** 一次签名结果：base 是可直接拼 `&cdn=..&rate=..` 的公共参数，useV1 表示是否走新接口。 */
  private data class DouyuSign(
    val base: String,
    val useV1: Boolean,
  )

  private var cachedEnc: DouyuEncData? = null
  private var cachedEncAtMillis: Long = 0L

  private companion object {
    const val TAG = "DTV-Douyu"
    const val ENC_CACHE_MILLIS = 5 * 60 * 1000L
    const val HEX_CHARS = "0123456789abcdef"
  }
}

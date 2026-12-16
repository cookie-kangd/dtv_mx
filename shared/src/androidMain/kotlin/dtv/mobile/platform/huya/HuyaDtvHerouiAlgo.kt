package dtv.mobile.platform.huya
import dtv.mobile.platform.Env2

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.Request
import java.net.URI
import java.nio.charset.Charset

internal data class HuyaWsInfo(
  val wsUrl: String,
  val registerPayload: ByteArray,
  val ayyuid: String,
)

internal data class HuyaChatDecoded(
  val user: String,
  val content: String,
)

/**
 * Huya danmaku algorithm ported 1:1 from `huya-danmaku-kotlin` (DTV-heroui aligned).
 */
internal object HuyaDtvHerouiAlgo {
  private const val WS_URL = Env2.DANMU_WS

  private val json = Json { ignoreUnknownKeys = true; isLenient = true }

  // resolveAyyuid 里逐条内联的 Regex：进房/回退都会走一遍，其中两条还带 [\s\S]*? 要扫整页 HTML，
  // 每次都重新编译纯属浪费。提到 object 里预编译（与 BilibiliLiveListApiAndroid.accessIdRegex 同款做法）。
  private val TT_PROFILE_INFO_REGEX = Regex("""var\s+TT_PROFILE_INFO\s*=\s*(\{[\s\S]*?\});""")
  private val LP_ESCAPED_REGEX = Regex("""\\\"lp\\\"\s*:\s*\\\"?(\d+)\\\"?""")
  private val AYYUID_ESCAPED_REGEX = Regex("""\\\"ayyuid\\\"\s*:\s*\\\"?(\d+)\\\"?""")
  private val YYUID_ESCAPED_REGEX = Regex("""\\\"yyuid\\\"\s*:\s*\\\"?(\d+)\\\"?""")

  suspend fun fetchWsInfo(client: OkHttpClient, roomIdOrUrl: String): HuyaWsInfo {
    val rid = roomIdOrUrl.toRoomId()
    val page = fetchText(
      client,
      "${Env2.HOST}/$rid",
      headers = mapOf(
        "User-Agent" to genUa(),
        "Referer" to (Env2.HOST + "/"),
      ),
    )

    val ayyuid = resolveAyyuid(client, rid, page)
    val topics = listOf("live:$ayyuid", "chat:$ayyuid")

    val inner = Tars.Output()
      .writeStringList(0, topics)
      .writeString(1, "")
      .toByteArray()

    val reg = Tars.Output()
      .writeInt32(0, 16)
      .writeBytes(1, inner)
      .toByteArray()

    return HuyaWsInfo(wsUrl = WS_URL, registerPayload = reg, ayyuid = ayyuid)
  }

  private const val URI_CHAT = 1400
  private const val URI_ENTER_V1 = 6110
  private const val URI_ENTER_V2 = 6111
  private const val URI_GIFT = 6501
  private const val ENTER_CONTENT = "进入了直播间"

  /**
   * 解析一帧推送里的可上屏事件。
   *
   * 虎牙聊天区在网页版里不只显示聊天：实测 3.6M 人气房间 14 秒内
   * 进场（6110/6111）32 条、礼物（6501）29 条、聊天（1400）只有 8 条。
   * 之前客户端只解析 1400，等于只显示了网页版的十分之一，看起来就是
   * 「十几万人的直播间只有零星几条弹幕」。这里统一产出：
   * - chatmsg  → 聊天原文
   * - 6110/6111 → 「xxx 进入了直播间」
   * - 6501     → 「xxx 送出了 虎粮」
   *
   * V1（cmd 7）一帧一条事件；V2（cmd 22）一帧可带列表多条（同种结构）。
   * 没有可展示内容或格式不认识时返回空列表，不抛异常。
   */
  fun decodeEvents(data: ByteArray): List<HuyaChatDecoded> {
    val ios = Tars.Input(data)
    val top = runCatching { ios.readInt32(0, required = false, defaultValue = -1) }.getOrDefault(-1)
    return when (top) {
      7 -> listOfNotNull(decodeV1(ios))
      22 -> decodeV2(ios)
      else -> emptyList()
    }
  }

  private fun decodeV1(ios: Tars.Input): HuyaChatDecoded? {
    val b1 = runCatching { ios.readBytes(1, required = false, defaultValue = ByteArray(0)) }.getOrDefault(ByteArray(0))
    if (b1.isEmpty()) return null

    val inner = Tars.Input(b1)
    val uri = runCatching { inner.readInt32(1, required = false, defaultValue = -1) }.getOrDefault(-1)
    val msg = runCatching { inner.readBytes(2, required = false, defaultValue = ByteArray(0)) }.getOrDefault(ByteArray(0))
    if (msg.isEmpty()) return null
    return decodeByUri(uri, msg)
  }

  private fun decodeV2(ios: Tars.Input): List<HuyaChatDecoded> {
    val b1 = runCatching { ios.readBytes(1, required = false, defaultValue = ByteArray(0)) }.getOrDefault(ByteArray(0))
    if (b1.isEmpty()) return emptyList()
    val items = runCatching { Tars.Input(b1).readStructList(1, required = false) }.getOrDefault(emptyList())
    if (items.isEmpty()) return emptyList()

    val out = ArrayList<HuyaChatDecoded>(items.size)
    for (item in items) {
      val ir = Tars.Input(item)
      val uri = runCatching { ir.readInt32(0, required = false, defaultValue = -1) }.getOrDefault(-1)
      val msg = runCatching { ir.readBytes(1, required = false, defaultValue = ByteArray(0)) }.getOrDefault(ByteArray(0))
      if (msg.isEmpty()) continue
      runCatching { decodeByUri(uri, msg) }.getOrNull()?.let { out.add(it) }
    }
    return out
  }

  private fun decodeByUri(uri: Int, msg: ByteArray): HuyaChatDecoded? = when (uri) {
    URI_CHAT -> decodeChatNotice(msg)
    URI_ENTER_V1, URI_ENTER_V2 -> decodeEnter(msg)
    URI_GIFT -> decodeGift(msg)
    else -> null
  }

  /** uri 1400：MessageNotice{ tag0=userInfo{tag2=sNickName}, tag3=sContent }。 */
  private fun decodeChatNotice(b2: ByteArray): HuyaChatDecoded? {
    val user = runCatching {
      val p = Tars.Input(b2)
      p.readStruct(0, required = false) { sr ->
        val nameBytes = sr.readStringBytes(2, defaultValue = ByteArray(0))
        decodeBestEffort(nameBytes)
      } ?: ""
    }.getOrDefault("")

    val text = runCatching {
      val p = Tars.Input(b2)
      val bytes = p.readStringBytes(3, required = false, defaultValue = ByteArray(0))
      decodeBestEffort(bytes)
    }.getOrDefault("")

    if (text.isBlank()) return null
    val nick = if (user.isNotBlank()) user else "匿名"
    return HuyaChatDecoded(user = nick, content = text)
  }

  /**
   * uri 6110（V1 进场，带进场气泡/座驾）/ 6111（V2 进场）：
   * tag0=用户 uid（int），tag1=用户昵称（string），其余是粉丝牌/贵族等信息，这里不用。
   */
  private fun decodeEnter(msg: ByteArray): HuyaChatDecoded? {
    val nick = runCatching {
      val p = Tars.Input(msg)
      decodeBestEffort(p.readStringBytes(1, required = false, defaultValue = ByteArray(0))).trim()
    }.getOrDefault("")
    if (nick.isBlank()) return null
    return HuyaChatDecoded(user = nick, content = ENTER_CONTENT)
  }

  /**
   * uri 6501（礼物）：
   * tag4=送礼人 uid，tag5=主播昵称（收礼方），tag6=送礼人昵称，tag20=礼物名称（如「虎粮」）。
   * 只取 tag6 与 tag20；主题/连击数等字段在不同礼物下含义不稳定，不展示避免误导。
   */
  private fun decodeGift(msg: ByteArray): HuyaChatDecoded? {
    val nick = runCatching {
      val p = Tars.Input(msg)
      decodeBestEffort(p.readStringBytes(6, required = false, defaultValue = ByteArray(0))).trim()
    }.getOrDefault("")
    if (nick.isBlank()) return null
    val gift = runCatching {
      val p = Tars.Input(msg)
      decodeBestEffort(p.readStringBytes(20, required = false, defaultValue = ByteArray(0))).trim()
    }.getOrDefault("")
    val content = if (gift.isNotBlank()) "送出了 $gift" else "送出了礼物"
    return HuyaChatDecoded(user = nick, content = content)
  }

  fun peekCmds(data: ByteArray): Pair<Int?, Int?> {
    val ios = Tars.Input(data)
    val top = runCatching { ios.readInt32(0, required = false, defaultValue = -1) }.getOrDefault(-1)
    // V2 帧的 tag1 是 list 不是 int，这里对非 V1 帧返回 null，避免日志里刷无意义的异常。
    val nested = runCatching {
      val b1 = ios.readBytes(1, required = false, defaultValue = ByteArray(0))
      if (b1.isEmpty() || top != 7) {
        null
      } else {
        Tars.Input(b1).readInt32(1, required = false, defaultValue = -1)
      }
    }.getOrNull()
    return top to nested
  }

  private fun decodeBestEffort(bytes: ByteArray): String {
    if (bytes.isEmpty()) return ""
    val utf8 = bytes.toString(Charsets.UTF_8)
    if (!utf8.contains('\uFFFD')) return utf8
    val gbk = bytes.toString(Charset.forName("GBK"))
    val utf8Bad = utf8.count { it == '\uFFFD' }
    val gbkBad = gbk.count { it == '\uFFFD' }
    return if (gbkBad < utf8Bad) gbk else utf8
  }

  private suspend fun resolveAyyuid(client: OkHttpClient, rid: String, page: String): String {
    TT_PROFILE_INFO_REGEX
      .find(page)
      ?.groupValues
      ?.getOrNull(1)
      ?.let { raw ->
        runCatching {
          val j = json.parseToJsonElement(raw)
          (j as? JsonObject)?.get("lp")?.asString()?.takeIf { it.isNotBlank() }
        }.getOrNull()
      }
      ?.let { return it }

    LP_ESCAPED_REGEX
      .find(page)
      ?.groupValues
      ?.getOrNull(1)
      ?.takeIf { it.isNotBlank() }
      ?.let { return it }

    AYYUID_ESCAPED_REGEX.find(page)?.groupValues?.getOrNull(1)?.let { return it }
    YYUID_ESCAPED_REGEX.find(page)?.groupValues?.getOrNull(1)?.let { return it }

    val api = "${Env2.PROFILE_ROOM}$rid"
    val body = fetchText(client, api, headers = mapOf("User-Agent" to genUa()))
    runCatching {
      val j = json.parseToJsonElement(body)
      findUidInJson(j)
    }.getOrNull()?.let { return it }

    return rid
  }

  private fun findUidInJson(v: JsonElement): String? {
    return when (v) {
      is JsonObject -> {
        for ((k, value) in v) {
          val key = k.lowercase()
          if (key == "ayyuid" || key == "yyuid" || key == "lp" || key == "uid") {
            value.asString()?.takeIf { it.isNotBlank() }?.let { return it }
          }
          findUidInJson(value)?.let { return it }
        }
        null
      }
      is JsonArray -> v.firstNotNullOfOrNull { findUidInJson(it) }
      else -> null
    }
  }

  private fun JsonElement.asString(): String? = when (this) {
    is JsonPrimitive -> if (isString) content else content
    else -> null
  }

  private fun genUa(): String =
    "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36"

  private suspend fun fetchText(client: OkHttpClient, url: String, headers: Map<String, String> = emptyMap()): String {
    return withContext(Dispatchers.IO) {
      val reqBuilder = Request.Builder().url(url)
      headers.forEach { (k, v) -> reqBuilder.header(k, v) }
      client.newCall(reqBuilder.build()).execute().use { resp ->
        if (!resp.isSuccessful) error("HTTP ${resp.code} for $url")
        resp.body?.string() ?: ""
      }
    }
  }

  private fun String.toRoomId(): String {
    if (startsWith("http", ignoreCase = true)) {
      val u = URI(this)
      val p = u.path.trim('/').split('/').lastOrNull().orEmpty()
      if (p.isNotBlank()) return p
    }
    return this.trim().trim('/').ifBlank { error("Invalid room id/url: $this") }
  }
}


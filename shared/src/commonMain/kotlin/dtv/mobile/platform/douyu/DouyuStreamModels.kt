package dtv.mobile.platform.douyu

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement

@Serializable
data class DouyuBetardResponse(
  val room: DouyuBetardRoom? = null,
)

@Serializable
data class DouyuBetardRoom(
  @SerialName("room_id") val roomId: JsonElement? = null,
  @SerialName("show_status") val showStatus: JsonElement? = null,
)

@Serializable
data class DouyuHomeH5EncResponse(
  val error: Int = -1,
  val msg: String? = null,
  val data: Map<String, String>? = null,
)

/**
 * 新版签名密钥。字段含义参考 SlotSun/dart_simple_live 的 `DouyuUtils.sign`：
 * secret = rand_str 连乘 enc_time 次 md5(secret + key)，auth = md5(secret + key + salt)。
 */
@Serializable
data class DouyuEncResponse(
  val error: Int = 0,
  val msg: String? = null,
  val data: DouyuEncData? = null,
)

@Serializable
data class DouyuEncData(
  @SerialName("enc_data") val encData: String? = null,
  @SerialName("rand_str") val randStr: String? = null,
  @SerialName("enc_time") val encTime: Int = 1,
  @SerialName("is_special") val isSpecial: Int = 0,
  val key: String? = null,
)

@Serializable
data class DouyuH5PlayResponse(
  val error: Int = -1,
  val msg: String? = null,
  val data: DouyuH5PlayData? = null,
)

@Serializable
data class DouyuH5PlayData(
  @SerialName("rtmp_url") val rtmpUrl: String? = null,
  @SerialName("rtmp_live") val rtmpLive: String? = null,
  @SerialName("cdnsWithName") val cdnsWithName: List<DouyuCdnItem>? = null,
  @SerialName("multirates") val multirates: List<DouyuRateItem>? = null,
)

@Serializable
data class DouyuCdnItem(
  val cdn: String? = null,
)

@Serializable
data class DouyuRateItem(
  val name: String? = null,
  val rate: Int? = null,
  val bit: Int? = null,
)


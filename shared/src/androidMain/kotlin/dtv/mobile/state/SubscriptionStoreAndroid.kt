package dtv.mobile.state

import android.content.Context
import dtv.mobile.model.Streamer
import dtv.mobile.util.AppLog
import kotlinx.serialization.KSerializer
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray

class SubscriptionStoreAndroid(
  appContext: Context,
) : SubscriptionStore {
  private companion object {
    private const val TAG = "DTV-Store"
    const val KEY_FOLLOWED = "followed_streamers"
    // 原始串备份：只保留最近一次损坏的内容，避免无限增长。
    const val KEY_FOLLOWED_BACKUP = "followed_streamers_corrupt_backup_v1"
    const val KEY_PARTITIONS = "subscribed_partitions"
    const val KEY_PARTITIONS_BACKUP = "subscribed_partitions_corrupt_backup_v1"
  }

  private val prefs = appContext.getSharedPreferences("dtv_subscriptions", Context.MODE_PRIVATE)
  private val json = Json { ignoreUnknownKeys = true }

  /**
   * 容错解码列表。
   *
   * 0.3.2 修复：原来整体解码失败（老版本写入的未知平台/缺字段、写入过程被杀的半截 JSON）
   * 会直接 `getOrElse { emptyList() }` 返回空列表，而启动后的首页刷新 / 关注页
   * 紧接着就把这份空列表**写回** SharedPreferences —— 用户的关注列表被永久清空，
   * 原始数据再也没机会恢复。
   *
   * 现在的处理：
   * 1. 先按整体解码（正常路径，一次解析）；
   * 2. 整体失败时逐条解码，能救回多少救多少（坏一条不影响其余几百条）；
   * 3. 无论救回多少，都把损坏的原始串原样备份到 [backupKey]，
   *    后续写回即使只剩部分数据，用户仍然可以从备份里找回原文。
   */
  private fun <T> loadListResilient(
    key: String,
    backupKey: String,
    serializer: KSerializer<T>,
  ): List<T> {
    val raw = prefs.getString(key, null)?.takeIf { it.isNotBlank() } ?: return emptyList()
    val listSerializer = ListSerializer(serializer)
    runCatching { json.decodeFromString(listSerializer, raw) }.getOrNull()?.let { return it }

    val salvaged = runCatching { salvageList(raw, serializer) }.getOrElse { emptyList() }
    runCatching { prefs.edit().putString(backupKey, raw).apply() }
    AppLog.w(
      TAG,
      "corrupt list in $key, salvaged ${salvaged.size} item(s); raw backed up to $backupKey (len=${raw.length})",
    )
    return salvaged
  }

  private fun <T> salvageList(raw: String, serializer: KSerializer<T>): List<T> {
    val array = json.parseToJsonElement(raw) as? JsonArray ?: return emptyList()
    val out = ArrayList<T>(array.size)
    for (element in array) {
      runCatching { json.decodeFromJsonElement(serializer, element) }.getOrNull()?.let(out::add)
    }
    return out
  }

  override fun loadThemeMode(): ThemeMode {
    val raw = prefs.getString("theme_mode", null)?.trim().orEmpty()
    return runCatching { ThemeMode.valueOf(raw) }.getOrElse { ThemeMode.System }
  }

  override fun saveThemeMode(value: ThemeMode) {
    prefs.edit().putString("theme_mode", value.name).apply()
  }

  override fun loadFollowedStreamers(): List<Streamer> =
    dedupeStreamers(loadListResilient(KEY_FOLLOWED, KEY_FOLLOWED_BACKUP, Streamer.serializer()))

  override fun saveFollowedStreamers(items: List<Streamer>) {
    val raw = json.encodeToString(ListSerializer(Streamer.serializer()), items)
    prefs.edit().putString(KEY_FOLLOWED, raw).apply()
  }

  // 历史版本可能因为并发写入留下重复记录（同一平台 + 同一房间号）；这里顺手去重，
  // 保证内存里的关注列表与列表页 key 一一对应（否则删除一条会留下另一条同名项）。
  private fun dedupeStreamers(items: List<Streamer>): List<Streamer> {
    if (items.size < 2) return items
    val seen = HashSet<String>(items.size)
    val out = ArrayList<Streamer>(items.size)
    for (item in items) {
      if (seen.add("${item.platform.name}:${item.roomId}")) out.add(item)
    }
    return if (out.size == items.size) items else out
  }

  override fun loadLandscapeDanmakuFontScale(): Float {
    // 默认 1.15f（不是 1.2f）：播放设置里的档位只有 1.0 / 1.15 / 1.30 / 1.45，
    // 默认值必须落在某个档位上，否则「横屏弹幕字体」一行会出现四个档位全不高亮，
    // 用户既看不出当前字号、也不知道点哪个有效。历史上已写入 1.2f 的旧值同样
    // 不命中任何档位，由播放设置里的就近高亮兜底（见 RowWrapFloat 的 snapToNearest）。
    val raw = prefs.getFloat("landscape_danmaku_font_scale", 1.15f)
    return raw.coerceIn(0.85f, 2.0f)
  }

  override fun saveLandscapeDanmakuFontScale(value: Float) {
    prefs.edit().putFloat("landscape_danmaku_font_scale", value.coerceIn(0.85f, 2.0f)).apply()
  }

  override fun loadDanmakuFontScale(): Float {
    val raw = prefs.getFloat("danmaku_font_scale", 1.0f)
    return raw.coerceIn(0.85f, 1.3f)
  }

  override fun saveDanmakuFontScale(value: Float) {
    prefs.edit().putFloat("danmaku_font_scale", value.coerceIn(0.85f, 1.3f)).apply()
  }

  override fun loadDanmakuOpacity(): Float {
    val raw = prefs.getFloat("danmaku_opacity", 1.0f)
    return raw.coerceIn(0.35f, 1.0f)
  }

  override fun saveDanmakuOpacity(value: Float) {
    prefs.edit().putFloat("danmaku_opacity", value.coerceIn(0.35f, 1.0f)).apply()
  }

  override fun loadDanmakuAreaFraction(): Float {
    val raw = prefs.getFloat("danmaku_area_fraction", 0.5f)
    return raw.coerceIn(0.25f, 1.0f)
  }

  override fun saveDanmakuAreaFraction(value: Float) {
    prefs.edit().putFloat("danmaku_area_fraction", value.coerceIn(0.25f, 1.0f)).apply()
  }

  override fun loadDanmakuEnabled(): Boolean =
    prefs.getBoolean("danmaku_enabled", true)

  override fun saveDanmakuEnabled(value: Boolean) {
    prefs.edit().putBoolean("danmaku_enabled", value).apply()
  }

  override fun loadSubscribedPartitions(): List<SubscribedPartition> =
    loadListResilient(KEY_PARTITIONS, KEY_PARTITIONS_BACKUP, SubscribedPartition.serializer())

  override fun saveSubscribedPartitions(items: List<SubscribedPartition>) {
    val raw = json.encodeToString(ListSerializer(SubscribedPartition.serializer()), items)
    prefs.edit().putString(KEY_PARTITIONS, raw).apply()
  }

  override fun loadDanmuBlockKeywords(): List<String> {
    val raw = prefs.getString("danmu_block_keywords", null)?.takeIf { it.isNotBlank() } ?: return emptyList()
    return runCatching { json.decodeFromString(ListSerializer(String.serializer()), raw) }.getOrElse { emptyList() }
  }

  override fun saveDanmuBlockKeywords(items: List<String>) {
    val raw = json.encodeToString(ListSerializer(String.serializer()), items)
    prefs.edit().putString("danmu_block_keywords", raw).apply()
  }

  // 「记住栏目」默认开启：首次安装即为开启状态
  override fun loadRememberCategoryEnabled(): Boolean = prefs.getBoolean("remember_category_enabled", true)

  override fun saveRememberCategoryEnabled(value: Boolean) {
    prefs.edit().putBoolean("remember_category_enabled", value).apply()
  }

  override fun loadRememberedCategoryByPlatform(): List<RememberedCategoryEntry> {
    val raw = prefs.getString("remembered_category_by_platform", null)?.takeIf { it.isNotBlank() } ?: return emptyList()
    return runCatching { json.decodeFromString(ListSerializer(RememberedCategoryEntry.serializer()), raw) }.getOrElse { emptyList() }
  }

  override fun saveRememberedCategoryByPlatform(items: List<RememberedCategoryEntry>) {
    val raw = json.encodeToString(ListSerializer(RememberedCategoryEntry.serializer()), items)
    prefs.edit().putString("remembered_category_by_platform", raw).apply()
  }

  override fun loadAccentColorHex(): String = prefs.getString("accent_color_hex", "") ?: ""

  override fun saveAccentColorHex(hex: String) {
    prefs.edit().putString("accent_color_hex", hex).apply()
  }

  // 小卡片模式默认开启
  override fun loadCompactCardEnabled(): Boolean = prefs.getBoolean("compact_card_enabled", true)

  override fun saveCompactCardEnabled(value: Boolean) {
    prefs.edit().putBoolean("compact_card_enabled", value).apply()
  }

  // 默认取最高画质
  override fun loadVideoQuality(): String =
    prefs.getString("video_quality", null)?.takeIf { it.isNotBlank() } ?: VideoQuality.Highest.name

  override fun saveVideoQuality(value: String) {
    prefs.edit().putString("video_quality", value).apply()
  }

  // 默认横屏默认关闭
  override fun loadLandscapeEnabled(): Boolean = prefs.getBoolean("landscape_enabled", false)

  override fun saveLandscapeEnabled(value: Boolean) {
    prefs.edit().putBoolean("landscape_enabled", value).apply()
  }

  override fun loadExitCleanupEnabled(): Boolean = prefs.getBoolean("exit_cleanup_enabled", true)

  override fun saveExitCleanupEnabled(value: Boolean) {
    prefs.edit().putBoolean("exit_cleanup_enabled", value).apply()
  }

  // 屏幕刷新率：默认开启（跟随系统最高刷新率）
  override fun loadHighRefreshEnabled(): Boolean = prefs.getBoolean("high_refresh_enabled", true)

  override fun saveHighRefreshEnabled(value: Boolean) {
    prefs.edit().putBoolean("high_refresh_enabled", value).apply()
  }

  // 平台排列顺序（按枚举名保存）。为空表示尚未自定义，由 AppState 回落到默认顺序。
  override fun loadPlatformOrder(): List<String> {
    val raw = prefs.getString("platform_order", null)?.takeIf { it.isNotBlank() } ?: return emptyList()
    return runCatching { json.decodeFromString(ListSerializer(String.serializer()), raw) }.getOrElse { emptyList() }
  }

  override fun savePlatformOrder(items: List<String>) {
    val raw = json.encodeToString(ListSerializer(String.serializer()), items)
    prefs.edit().putString("platform_order", raw).apply()
  }

  // 被关闭的平台（按枚举名保存）。从未保存过时默认关闭 Twitch（新平台需手动开启）；
  // 用户在平台设置里操作过任意开关后会写入完整列表，此后以用户保存的为准。
  override fun loadPlatformDisabled(): List<String> {
    val raw = prefs.getString("platform_disabled", null)?.takeIf { it.isNotBlank() }
      ?: return listOf(dtv.mobile.model.Platform.Twitch.name)
    return runCatching { json.decodeFromString(ListSerializer(String.serializer()), raw) }.getOrElse { emptyList() }
  }

  override fun savePlatformDisabled(items: List<String>) {
    val raw = json.encodeToString(ListSerializer(String.serializer()), items)
    prefs.edit().putString("platform_disabled", raw).apply()
  }

  // 海外平台（Twitch）推荐只看中文，默认开启（历史用户读到默认值 true）。
  override fun loadTwitchChineseOnly(): Boolean = prefs.getBoolean("twitch_chinese_only", true)

  override fun saveTwitchChineseOnly(value: Boolean) {
    prefs.edit().putBoolean("twitch_chinese_only", value).apply()
  }
}

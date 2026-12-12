package dtv.mobile.platform.huya

import kotlin.math.abs

/** 一个虎牙画质档位：label 用于展示，bitRate 就是播放地址里的 ratio。 */
data class HuyaQualityOption(val label: String, val bitRate: Int)

/**
 * 虎牙画质档位 → `ratio` 的换算规则（纯逻辑，单测覆盖）。
 *
 * 关键实测结论（2026-12，房间 919191）：
 * - `iBitRate = 0` 的档位页面标成「蓝光50M / 原画」，但 CDN 实际下发的是默认 2500K 左右
 *   （6 秒约 4.5Mbps），**并不是最高画质**；
 * - 显式 `&ratio=8000` 约 9.8Mbps，`&ratio=20000` 约 12.3Mbps，`&ratio=2000` 约 2.2Mbps；
 * - 所以「原画 / 最高」必须映射到档位里的**最大正数**，而不是 0。
 *
 * 另外，用户选择的具体码率如果不在该房间的档位表里，就近吸附到相邻档位，
 * 避免把不存在的 ratio 直接丢给 CDN。
 */
object HuyaQualityPolicy {
  fun resolveBitRate(quality: String?, options: List<HuyaQualityOption>): Int {
    val available = options.map { it.bitRate }.filter { it > 0 }.distinct().sortedDescending()
    val highest = available.firstOrNull() ?: 0
    val raw = quality?.trim().orEmpty()
    if (raw.isEmpty()) return highest

    raw.toIntOrNull()?.let { requested ->
      if (requested <= 0) return highest
      if (available.isEmpty()) return requested
      if (requested in available) return requested
      return available.minByOrNull { abs(it - requested) } ?: requested
    }

    if (raw.equals("origin", ignoreCase = true) || raw.contains('原')) return highest

    val matched = options.firstOrNull { it.label.equals(raw, ignoreCase = true) }
      ?: options.firstOrNull { it.label.contains(raw, ignoreCase = true) }
      ?: return highest
    return if (matched.bitRate > 0) matched.bitRate else highest
  }
}

package dtv.mobile.platform.huya

import kotlin.test.Test
import kotlin.test.assertEquals

class HuyaQualityPolicyTest {
  private val options = listOf(
    HuyaQualityOption("蓝光50M", 0),
    HuyaQualityOption("蓝光20M", 20000),
    HuyaQualityOption("蓝光8M", 8000),
    HuyaQualityOption("蓝光4M", 4000),
    HuyaQualityOption("超清", 2000),
    HuyaQualityOption("流畅", 500),
  )

  @Test
  fun nullQualityPicksHighestAvailableBitRate() {
    // iBitRate=0 实际是默认 2500K，不能当成最高画质。
    assertEquals(20000, HuyaQualityPolicy.resolveBitRate(null, options))
  }

  @Test
  fun originPicksHighestAvailableBitRate() {
    assertEquals(20000, HuyaQualityPolicy.resolveBitRate("原画", options))
    assertEquals(20000, HuyaQualityPolicy.resolveBitRate("ORIGIN", options))
  }

  @Test
  fun numericQualityPassesThrough() {
    assertEquals(8000, HuyaQualityPolicy.resolveBitRate("8000", options))
  }

  @Test
  fun zeroFallsBackToHighest() {
    assertEquals(20000, HuyaQualityPolicy.resolveBitRate("0", options))
  }

  @Test
  fun unmatchedBitRateSnapsToNearest() {
    assertEquals(4000, HuyaQualityPolicy.resolveBitRate("5000", options))
    assertEquals(500, HuyaQualityPolicy.resolveBitRate("300", options))
  }

  @Test
  fun labelMatchWorks() {
    assertEquals(4000, HuyaQualityPolicy.resolveBitRate("蓝光4M", options))
    assertEquals(2000, HuyaQualityPolicy.resolveBitRate("超清", options))
  }

  @Test
  fun unknownQualityFallsBackToHighest() {
    assertEquals(20000, HuyaQualityPolicy.resolveBitRate("不存在的档位", options))
  }

  @Test
  fun emptyOptionsReturnZero() {
    assertEquals(0, HuyaQualityPolicy.resolveBitRate("原画", emptyList()))
    assertEquals(4000, HuyaQualityPolicy.resolveBitRate("4000", emptyList()))
  }
}

package dtv.mobile.platform.bilibili

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class BilibiliQualityPolicyTest {
  @Test
  fun autoQualityUpgradesWhenServerActuallyAllowsHigher() {
    // 未指定画质：当前 250、服务端接受 10000 -> 值得再请求一次
    assertTrue(BilibiliQualityPolicy.shouldUpgrade(null, bestAcceptQn = 10000, currentQn = 250))
  }

  @Test
  fun originalQualityUpgradesTo4kWhenAcceptIncludesIt() {
    // 登录且账号支持 4K：问到 10000 后，accept 里还有 20000 -> 升到 4K
    assertTrue(BilibiliQualityPolicy.shouldUpgrade(10000, bestAcceptQn = 20000, currentQn = 10000))
  }

  @Test
  fun originalQualityDoesNotRepeatUselessRequestWhenCapped() {
    // 未登录：请求 10000 只拿到 250，accept 最大仍是 10000
    // 此时再请求 10000 必然还是 250，应返回 false 省掉一次网络请求
    assertFalse(BilibiliQualityPolicy.shouldUpgrade(10000, bestAcceptQn = 10000, currentQn = 250))
  }

  @Test
  fun explicitLowerQualityNeverUpgrades() {
    // 用户明确选蓝光(400)，即使服务端支持 4K 也不该偷偷升档
    assertFalse(BilibiliQualityPolicy.shouldUpgrade(400, bestAcceptQn = 20000, currentQn = 400))
    assertFalse(BilibiliQualityPolicy.shouldUpgrade(80, bestAcceptQn = 20000, currentQn = 80))
  }

  @Test
  fun noUpgradeWhenAlreadyAtBest() {
    assertFalse(BilibiliQualityPolicy.shouldUpgrade(null, bestAcceptQn = 250, currentQn = 250))
    assertFalse(BilibiliQualityPolicy.shouldUpgrade(20000, bestAcceptQn = 20000, currentQn = 20000))
  }

  @Test
  fun upgradeWhenRequested4kButServerCappedLower() {
    // 请求 20000、服务端只给 250，accept 里也没有更高档 -> 不重复请求
    assertFalse(BilibiliQualityPolicy.shouldUpgrade(20000, bestAcceptQn = 20000, currentQn = 250))
  }
}

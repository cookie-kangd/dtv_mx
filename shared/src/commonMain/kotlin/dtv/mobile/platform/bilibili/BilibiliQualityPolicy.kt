package dtv.mobile.platform.bilibili

/**
 * B 站画质「升档」判定（纯逻辑，单测覆盖）。
 *
 * 背景（2026-12 实测，未登录房间 5050）：
 * - 未登录时无论请求什么 qn，服务端 `current_qn` 恒为 250（超清），
 *   `accept_qn` 里却仍然写着 `[10000, 250]`；
 * - 只有登录且账号有权限时，`accept_qn` 里才会出现 20000（4K）/ 30000（杜比）。
 *
 * 因此「请求 10000 就一定拿到原画」是错的，必须比较服务端真正下发的
 * `current_qn` 有没有变大，才决定是否替换第一次的播放流。
 *
 * 这里额外解决一个实际漏掉的分支：UI 的「原画」档固定传 qn=10000，
 * 原来的升档逻辑只在 qn==null 时执行，导致登录用户即使服务端 accept 了
 * 20000，也永远不会去要 4K。现在 10000 也参与升档判定，但同时要求
 * `bestAcceptQn` 必须严格大于「请求值」和「当前值」，未登录时不会多打一次
 * 注定失败的请求。
 */
object BilibiliQualityPolicy {
  /** 原画 qn；4K 是 20000，杜比是 30000。 */
  const val ORIGINAL_QN = 10000

  /**
   * @param requestedQn 本次请求的 qn；null 表示「自动/最高」
   * @param bestAcceptQn 服务端 accept_qn 里的最大值
   * @param currentQn 服务端实际下发的 current_qn
   */
  fun shouldUpgrade(requestedQn: Int?, bestAcceptQn: Int, currentQn: Int?): Boolean {
    // 用户明确选了蓝光/超清/高清/流畅：不要擅自升到更高档。
    if (requestedQn != null && requestedQn < ORIGINAL_QN) return false
    val already = maxOf(requestedQn ?: 0, currentQn ?: 0)
    return bestAcceptQn > already
  }
}

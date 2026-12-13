package dtv.mobile.platform.douyu

import android.content.Context
import java.util.concurrent.Executors
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.mozilla.javascript.Context as RhinoContext
import org.mozilla.javascript.ContextFactory
import org.mozilla.javascript.EvaluatorException
import org.mozilla.javascript.Scriptable

class DouyuJsSignerAndroid(
  private val appContext: Context,
) {
  private companion object {
    /**
     * 单次 JS 求值的软上限：脚本来自服务端下发，不能假设它一定会正常结束。
     *
     * 0.3.5 修复（回归）：原来设的是 5 秒，比真机求值一个几百 KB 的
     * homeH5Enc.js 的实际耗时还短（Rhino 关闭优化 + 中低端机），
     * 导致旧签名几乎必然超时。旧签名是「新版签名被服务端拒绝」时的唯一回退，
     * 一旦它失败，斗鱼就会出现有的房间没有弹幕、有的画面一直转圈。
     * 放宽到 15 秒：仍然能掐死真正的死循环脚本，又不会误杀正常签名。
     */
    const val SCRIPT_TIMEOUT_MS = 15_000L
    const val INSTRUCTION_OBSERVER_THRESHOLD = 100_000
  }

  private val cryptoJs: String by lazy {
    appContext.assets.open("douyu/cryptojs.min.js").bufferedReader(Charsets.UTF_8).use { it.readText() }
  }

  /**
   * Rhino 的 [Scriptable] **不是线程安全的**：签名时 cryptojs 的全局对象
   * （CryptoJS 命名空间、被扩展的原型方法）会在共享作用域里读写 slot 数组。
   *
   * 0.3.2 修复：原实现把签名丢给 `Dispatchers.Default`（多线程池），
   * 而「进房 / 切画质 / 换线路」可能并发触发签名 —— 两个线程同时操作同一个
   * 缓存作用域，轻则签名串错乱（服务端返回 403、斗鱼只出黑屏），重则 Rhino
   * 内部状态损坏导致崩溃。
   *
   * 现在所有 JS 求值固定在这条专用线程上串行执行：作用域的初始化与后续调用
   * 都发生在同一个线程，既没有数据竞争，也不依赖 Rhino 的跨线程容忍度。
   */
  private val signDispatcher: CoroutineDispatcher = Executors.newSingleThreadExecutor { runnable ->
    Thread(runnable, "dtv-douyu-js").apply { isDaemon = true }
  }.asCoroutineDispatcher()

  // 只在 signDispatcher 线程上读写，无需加锁。
  private var cryptoScope: Scriptable? = null

  /**
   * 服务端下发的 `homeH5Enc.js` 是不可信脚本：死循环 / 极慢的脚本会把这条
   * 唯一签名线程永久占住，之后所有签名请求都排在被卡住的任务后面再也不返回
   * （协程取消也无法中断已在执行的 JS）。这里用 Rhino 的指令计数 +
   * 截止时间把脚本强行掐断，失败后线程可以继续服务后续请求。
   */
  private val scriptDeadline = ThreadLocal<Long>()

  private val scriptContextFactory = object : ContextFactory() {
    override fun makeContext(): RhinoContext = BudgetContext(this)

    override fun observeInstructionCount(cx: RhinoContext, instructionCount: Int) {
      val deadline = scriptDeadline.get() ?: return
      if (deadline > 0L && System.currentTimeMillis() > deadline) {
        throw EvaluatorException("douyu sign script timeout")
      }
    }
  }

  /** Context 的构造函数是 protected，只能由子类调用（Rhino 的 ContextFactory 同理）。 */
  private class BudgetContext(factory: ContextFactory) : RhinoContext(factory)

  private fun <T> withScriptBudget(block: () -> T): T {
    scriptDeadline.set(System.currentTimeMillis() + SCRIPT_TIMEOUT_MS)
    try {
      return block()
    } finally {
      scriptDeadline.remove()
    }
  }

  private fun obtainCryptoScope(): Scriptable {
    cryptoScope?.let { return it }
    val ctx = scriptContextFactory.enterContext()
    try {
      ctx.optimizationLevel = -1
      ctx.instructionObserverThreshold = INSTRUCTION_OBSERVER_THRESHOLD
      // cryptojs.min.js 是打包进 APK 的可信资源，不走「不可信脚本」的截止时间：
      // 它的首次求值本来就要一两秒，套 5 秒预算在慢机上会直接失败，
      // 而失败后 cryptoScope 永远不会被缓存，之后每次签名都会重复失败。
      val scope = ctx.initStandardObjects()
      ctx.evaluateString(scope, cryptoJs, "cryptojs.min.js", 1, null)
      cryptoScope = scope
      return scope
    } finally {
      RhinoContext.exit()
    }
  }

  suspend fun signParams(
    homeH5EncScript: String,
    roomId: String,
    did: String,
    tsSeconds: Long,
  ): String = withTimeoutOrNull(SCRIPT_TIMEOUT_MS + 5_000L) {
    withContext(signDispatcher) {
      // cryptoScope 的懒初始化也在同一条线程里完成（见 obtainCryptoScope）。
      val base = obtainCryptoScope()
      val ctx = scriptContextFactory.enterContext()
      try {
        // Android 上必须禁用优化，否则容易触发 bytecode 生成限制
        ctx.optimizationLevel = -1
        ctx.instructionObserverThreshold = INSTRUCTION_OBSERVER_THRESHOLD
        // 每次签名用的 homeH5Enc.js 是按房间下发的、每次都不同，必须在**新作用域**里求值，
        // 否则脚本里的全局变量会跨签名残留（房号/时间戳被上一次覆盖）。
        // 做法：以缓存的 cryptoScope 为原型建子作用域，cryptojs 通过原型链可见，
        // 但本轮的全局写入落在子作用域里，不污染缓存。
        val scope: Scriptable = ctx.newObject(base)
        withScriptBudget {
          ctx.evaluateString(scope, homeH5EncScript, "homeH5Enc.js", 1, null)

          val ridJs = jsString(roomId)
          val didJs = jsString(did)
          val call = "ub98484234($ridJs,$didJs,$tsSeconds);"
          val result = ctx.evaluateString(scope, call, "sign-call", 1, null)
          RhinoContext.toString(result)
        }
      } finally {
        RhinoContext.exit()
      }
    }
    // 指令计数挡不住「一次超大的 native 调用」（例如对极长字符串做批量哈希/编码）：
    // 那种 JS 在两条指令之间卡住几十分钟都可能，线程被永远占死，调用方也永远等不到结果。
    // 外层再加一道挂钟硬超时：到点让调用方立刻失败、回退 legacy 签名，界面不会一直转圈。
  } ?: error("douyu sign script hard timeout")
}

private fun jsString(input: String): String {
  val escaped = buildString {
    input.forEach { ch ->
      when (ch) {
        '\\' -> append("\\\\")
        '"' -> append("\\\"")
        '\n' -> append("\\n")
        '\r' -> append("\\r")
        '\t' -> append("\\t")
        // U+2028/U+2029 在 JS 里是换行符，直接内联会截断字符串字面量。
        '\u2028' -> append("\\u2028")
        '\u2029' -> append("\\u2029")
        else -> if (ch < ' ') append("\\u%04x".format(ch.code)) else append(ch)
      }
    }
  }
  return "\"$escaped\""
}

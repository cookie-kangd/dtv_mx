package dtv.mobile.platform.douyu

import android.content.Context
import java.util.concurrent.Executors
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.withContext
import org.mozilla.javascript.Context as RhinoContext
import org.mozilla.javascript.Scriptable

class DouyuJsSignerAndroid(
  private val appContext: Context,
) {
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

  private fun obtainCryptoScope(): Scriptable {
    cryptoScope?.let { return it }
    val ctx = RhinoContext.enter()
    try {
      ctx.optimizationLevel = -1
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
  ): String = withContext(signDispatcher) {
    // cryptoScope 的懒初始化也在同一条线程里完成（见 obtainCryptoScope）。
    val base = obtainCryptoScope()
    val ctx = RhinoContext.enter()
    try {
      // Android 上必须禁用优化，否则容易触发 bytecode 生成限制
      ctx.optimizationLevel = -1
      // 每次签名用的 homeH5Enc.js 是按房间下发的、每次都不同，必须在**新作用域**里求值，
      // 否则脚本里的全局变量会跨签名残留（房号/时间戳被上一次覆盖）。
      // 做法：以缓存的 cryptoScope 为原型建子作用域，cryptojs 通过原型链可见，
      // 但本轮的全局写入落在子作用域里，不污染缓存。
      val scope: Scriptable = ctx.newObject(base)
      ctx.evaluateString(scope, homeH5EncScript, "homeH5Enc.js", 1, null)

      val ridJs = jsString(roomId)
      val didJs = jsString(did)
      val call = "ub98484234($ridJs,$didJs,$tsSeconds);"
      val result = ctx.evaluateString(scope, call, "sign-call", 1, null)
      RhinoContext.toString(result)
    } finally {
      RhinoContext.exit()
    }
  }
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

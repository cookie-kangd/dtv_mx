package dtv.mobile.platform.douyin

import android.annotation.SuppressLint
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.webkit.CookieManager
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import dtv.mobile.util.AppLog
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.suspendCancellableCoroutine

internal class DouyinWebViewCookieAndroid(
  private val appContext: Context,
) {
  private companion object {
    private const val TAG = "DTV-Douyin"
    private const val POLL_INTERVAL_MS = 350L
    private const val POLL_AFTER_PAGE_FINISHED_MS = 650L
  }

  private val mainHandler = Handler(Looper.getMainLooper())

  /**
   * 用 WebView 访问直播页，取 CookieManager 里浏览器实际写入的凭据。
   *
   * 0.3.2 修复：这里原来有 **双次 resume** 的崩溃路径。
   * `pollAndComplete()`（每 350ms 轮询）、超时 Runnable、`onPageFinished` 回调
   * 都会各自 `cont.resume(...)`，而轮询入口没有检查「是否已经完成」——
   * 只要超时先到、轮询后到（或者页面回调在完成之后才排到队列），
   * 同一个 continuation 就会被 resume 第二次，抛
   * `IllegalStateException: Already resumed` 并直接崩掉主线程。
   *
   * 现在所有收尾都收口到 [complete]/[fail] 两个入口，用同一个 `finished` 标记
   * 保证只 resume 一次；所有延时任务都挂在同一个 token 上，完成/取消时一次性清掉，
   * 不会再有「完成之后还跑」的回调。
   */
  @SuppressLint("SetJavaScriptEnabled")
  suspend fun fetch(url: String, userAgent: String, timeoutMs: Long = 10_000L): String? =
    suspendCancellableCoroutine { cont ->
      val handler = mainHandler
      // 本次抓取派发的所有延时任务统一登记在这个 token 下，收尾时 removeCallbacksAndMessages 一次清空。
      val callbacksToken = Any()
      // finished 只在主线程读写（回调都在主线程，取消也会被挪回主线程）。
      var finished = false
      var webView: WebView? = null
      var cookieManager: CookieManager? = null

      fun schedule(delayMs: Long, block: () -> Unit) {
        handler.postAtTime(
          { if (!finished) block() },
          callbacksToken,
          SystemClock.uptimeMillis() + delayMs,
        )
      }

      fun cleanup() {
        handler.removeCallbacksAndMessages(callbacksToken)
        val view = webView ?: return
        webView = null
        runCatching { view.stopLoading() }
        runCatching { view.destroy() }
      }

      /** 唯一成功收尾入口：只有第一个调用者能真正 resume。 */
      fun complete(cookie: String?) {
        if (finished) return
        finished = true
        cleanup()
        if (cont.isActive) cont.resume(cookie)
      }

      /** 唯一失败收尾入口。 */
      fun fail(t: Throwable) {
        if (finished) return
        finished = true
        cleanup()
        if (cont.isActive) cont.resumeWithException(t)
      }

      fun runOnMain(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) block() else handler.post(block)
      }

      fun readCookie(): String? =
        cookieManager?.let { cm -> runCatching { cm.getCookie(url) }.getOrNull() }

      fun pollAndComplete() {
        if (finished) return
        val cookie = readCookie().orEmpty()
        val hasNonce = cookie.contains("__ac_nonce=")
        val hasScid = cookie.contains("tt_scid=")
        if (cookie.isNotBlank() && (hasNonce || hasScid)) {
          AppLog.i(TAG, "douyin webview cookie ok nonce=$hasNonce scid=$hasScid len=${cookie.length}")
          complete(cookie)
          return
        }
        schedule(POLL_INTERVAL_MS) { pollAndComplete() }
      }

      cont.invokeOnCancellation {
        // invokeOnCancellation 可能在任意线程触发，统一挪回主线程收尾：
        // WebView 只能在主线程销毁，且要先把 finished 置位，避免销毁后回调还往里跑。
        runOnMain {
          if (!finished) {
            finished = true
            cleanup()
          }
        }
      }

      runOnMain {
        // WebView 初始化整段都必须兜异常：WebView provider 缺失/被禁用时
        // `WebView(appContext)` 会抛 MissingWebViewPackageException 之类的
        // AndroidRuntimeException。这里跑在主线程的 Runnable 里，抛出去没人接
        // 就是进程崩溃（虽然外层协程只关心拿不到 Cookie）。
        try {
          // 极端情况：还没轮到主线程执行就被取消，这里必须直接退出，不能再去创建 WebView。
          if (finished || !cont.isActive) {
            finished = true
            cleanup()
            return@runOnMain
          }

          val cm = CookieManager.getInstance()
          cm.setAcceptCookie(true)
          cookieManager = cm

          val provider = runCatching {
            if (Build.VERSION.SDK_INT >= 26) WebView.getCurrentWebViewPackage()?.packageName else null
          }.getOrNull()
          if (provider.isNullOrBlank()) {
            AppLog.w(TAG, "douyin webview cookie: no WebView provider")
          } else {
            AppLog.i(TAG, "douyin webview cookie: provider=$provider")
          }

          val view = WebView(appContext)
          webView = view
          if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            runCatching { cm.setAcceptThirdPartyCookies(view, true) }
          }

          view.settings.javaScriptEnabled = true
          view.settings.domStorageEnabled = true
          view.settings.userAgentString = userAgent

          view.webViewClient = object : WebViewClient() {
            override fun onPageFinished(v: WebView?, u: String?) {
              if (finished) return
              schedule(POLL_AFTER_PAGE_FINISHED_MS) { pollAndComplete() }
            }

            @Deprecated("Deprecated in Java")
            override fun onReceivedError(v: WebView?, errorCode: Int, description: String?, failingUrl: String?) {
              if (finished) return
              AppLog.w(TAG, "douyin webview cookie page error code=$errorCode desc=${description.orEmpty()}")
            }

            override fun onReceivedError(v: WebView?, request: WebResourceRequest?, error: WebResourceError?) {
              if (finished) return
              AppLog.w(TAG, "douyin webview cookie page error ${error?.errorCode} desc=${error?.description?.toString().orEmpty()}")
            }
          }

          schedule(timeoutMs) {
            val cookie = readCookie()
            // 超时兜底也要过同一道门槛：没有 __ac_nonce/tt_scid 的 Cookie
            // 对抖音接口没有鉴权价值，缓存它只会让接下来 20 分钟内所有请求
            // 都带着一份无效凭据（比不带更差）。这种情况按「获取失败」返回 null，
            // 交给上层 60 秒冷却 + 服务端 Set-Cookie 自愈。
            val usable = cookie != null &&
              cookie.isNotBlank() &&
              (cookie.contains("__ac_nonce=") || cookie.contains("tt_scid="))
            AppLog.w(TAG, "douyin webview cookie timeout usable=$usable len=${cookie?.length ?: 0}")
            complete(if (usable) cookie else null)
          }

          runCatching { view.loadUrl(url) }
            .onFailure { t -> fail(t) }
        } catch (t: Throwable) {
          AppLog.w(TAG, "douyin webview init failed: ${t.message}")
          fail(t)
        }
      }
    }
}

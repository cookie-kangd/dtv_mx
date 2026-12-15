package dtv.mobile.android

import android.app.Activity
import android.app.Application
import android.app.Application.ActivityLifecycleCallbacks
import android.content.pm.ApplicationInfo
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import coil.ImageLoader
import coil.ImageLoaderFactory
import coil.disk.DiskCache
import coil.memory.MemoryCache
import dtv.mobile.state.SubscriptionStoreAndroid
import dtv.mobile.util.AppCacheCleaner
import dtv.mobile.repo.android.AndroidDtvRepository
import dtv.mobile.util.AppLog
import dtv.mobile.util.CrashFileLogger
import java.util.concurrent.Executors

class DtvApplication : Application(), ImageLoaderFactory {
  private val mainHandler = Handler(Looper.getMainLooper())
  private val subscriptionStore by lazy { SubscriptionStoreAndroid(this) }
  private val cleanupExecutor by lazy { Executors.newSingleThreadExecutor() }

  /**
   * 数据仓库是**进程级单例**，由 Application 持有。
   *
   * 它构造时就会初始化 7 个 HTTP 客户端（Ktor + 6 个 OkHttp），每个自带
   * Dispatcher 线程池与连接池，且全项目没有任何 close()。之前是 MainActivity 里
   * `remember { AndroidDtvRepository(...) }` —— remember 不跨 Activity 重建，
   * 于是旋转屏幕 / 分屏 / 主题切换 / 进出画中画每次都新建一整套，
   * 而旧的那套线程池要等 60s 空闲才回收。连续快速操作会线性叠加，
   * 是典型的「攒到某一次 OOM」型泄漏。
   */
  val repository: AndroidDtvRepository by lazy { AndroidDtvRepository(this) }

  /**
   * 退出清理的实际动作：先清 Coil 内存/磁盘缓存（进程内缓存，不随退出生效），
   * 再清 cache 分区（直播缓存、临时下载等）。始终在后台线程执行。
   */
  private val cleanupRunnable = Runnable { runCleanup() }

  override fun onCreate() {
    super.onCreate()
    // Release 包只落盘 W/E 日志，Debug/Info 直接跳过文件 IO（省电、减少后台写盘）。
    AppLog.verbose = (applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0
    AppLog.init(this)
    CrashFileLogger.install(this)

    // ① 兜底：上一次退出没来得及清理（最近任务划掉卡片、系统直接杀进程、
    //    或 2 秒延迟没跑完进程就被回收），本次启动立即补清一次。
    //    记录方式是「进入后台时打标记，清理成功后再清标记」，
    //    因此只有异常退出才会遗留标记，正常退出不会重复清理。
    if (consumeCleanupPending()) {
      AppLog.i("DTV-Cleanup", "pending cleanup from last session: clearing now")
      cleanupExecutor.execute { runCleanupInternal() }
    }

    // ② 返回键退出：最后一个 Activity finish 后立刻清理（不等延迟，最可靠）。
    //    判断 isFinishing + 非配置变更（旋转屏幕会重建 Activity，不能误清）。
    registerActivityLifecycleCallbacks(
      object : ActivityLifecycleCallbacks {
        private var aliveCount = 0

        override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {
          aliveCount += 1
        }

        override fun onActivityDestroyed(activity: Activity) {
          aliveCount = (aliveCount - 1).coerceAtLeast(0)
          val finishingForGood = activity.isFinishing && !activity.isChangingConfigurations
          if (finishingForGood && aliveCount == 0) {
            AppLog.i("DTV-Cleanup", "last activity finished: clearing cache")
            markCleanupPending()
            mainHandler.removeCallbacks(cleanupRunnable)
            cleanupExecutor.execute { runCleanupInternal() }
          }
        }

        override fun onActivityStarted(activity: Activity) = Unit
        override fun onActivityResumed(activity: Activity) = Unit
        override fun onActivityPaused(activity: Activity) = Unit
        override fun onActivityStopped(activity: Activity) = Unit
        override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
      },
    )

    // ③ 切到后台（Home 键/切应用）：延迟 10 分钟再清，期间回到前台会取消。
    //    这里不再打「待清理」标记：后台被系统回收是常态，若留下标记，
    //    下次启动会把缓存再清一遍，等于又变回「切一下后台就清缓存」。
    //    只有明确退出（返回键 / 划掉最近任务卡片）才走 ② 的标记兜底。
    ProcessLifecycleOwner.get().lifecycle.addObserver(
      object : DefaultLifecycleObserver {
        override fun onStop(owner: LifecycleOwner) {
          mainHandler.postDelayed(cleanupRunnable, EXIT_CLEANUP_DELAY_MS)
        }

        override fun onStart(owner: LifecycleOwner) {
          mainHandler.removeCallbacks(cleanupRunnable)
          clearCleanupPending()
        }
      },
    )
  }

  private fun runCleanup() {
    cleanupExecutor.execute { runCleanupInternal() }
  }

  private fun runCleanupInternal() {
    if (!subscriptionStore.loadExitCleanupEnabled()) {
      clearCleanupPending()
      return
    }
    AppLog.i("DTV-Cleanup", "clearing cache on app exit")
    runCatching {
      // 图片缓存：内存缓存不会随退出生效（进程可能仍在），磁盘缓存在 cacheDir 内，
      // 都显式清一遍，保证「退出即清」名副其实。
      coilImageLoader.memoryCache?.clear()
      coilImageLoader.diskCache?.clear()
    }.onFailure { AppLog.e("DTV-Cleanup", "clear image cache failed", it) }
    runCatching { AppCacheCleaner.clearOnExit(this) }
      .onFailure { AppLog.e("DTV-Cleanup", "clear failed", it) }
    clearCleanupPending()
  }

  // ---- 遗留清理标记（用于兜底「划掉卡片 / 被系统杀进程」这类来不及清理的退出）----

  private fun prefs() = getSharedPreferences("dtv_session", MODE_PRIVATE)

  private fun markCleanupPending() {
    runCatching { prefs().edit().putBoolean(KEY_CLEANUP_PENDING, true).apply() }
  }

  private fun clearCleanupPending() {
    runCatching { prefs().edit().remove(KEY_CLEANUP_PENDING).apply() }
  }

  private fun consumeCleanupPending(): Boolean {
    val p = prefs()
    val pending = p.getBoolean(KEY_CLEANUP_PENDING, false)
    if (pending) runCatching { p.edit().remove(KEY_CLEANUP_PENDING).apply() }
    return pending
  }

  // Coil 单实例：Application 自己持有，退出时才能拿到并清掉内存/磁盘缓存
  private val coilImageLoader: ImageLoader by lazy { buildImageLoader() }

  override fun newImageLoader(): ImageLoader = coilImageLoader

  private fun buildImageLoader(): ImageLoader =
    ImageLoader.Builder(this)
      // 内存缓存占可用内存 15%。20% 在 6/8GB 机型上会长期占住上百 MB，
      // 与 ExoPlayer 的直播缓冲叠加后更容易触发 GC；15% 仍足够覆盖一屏
      // 封面/头像的往返复用，在流畅度与常驻内存之间更平衡。
      .memoryCache { MemoryCache.Builder(this).maxSizePercent(0.15).build() }
      // 直播平台 CDN 普遍下发 no-store/短缓存头；忽略这些头让磁盘缓存始终生效，
      // 二次进入分区/搜索页封面直接命中缓存，滚动明显更流畅
      .respectCacheHeaders(false)
      .diskCache {
        DiskCache.Builder()
          .directory(cacheDir.resolve("image_cache"))
          .maxSizeBytes(256L * 1024 * 1024)
          .build()
      }
      .build()

  companion object {
    // 切后台后的清理延迟：原来是 2 秒 —— 切出去回条消息再回来，图片磁盘缓存
    // （最大 256MB）与播放缓存就被整个删掉，回前台所有封面重新下载，
    // 白费流量、电量和首屏时间。改为 10 分钟：短暂切后台完全不清，
    // 长时间挂在后台才回收；用户主动退出仍走 ② 的立即清理。
    private const val EXIT_CLEANUP_DELAY_MS = 10 * 60 * 1000L
    private const val KEY_CLEANUP_PENDING = "cleanup_pending"
  }
}

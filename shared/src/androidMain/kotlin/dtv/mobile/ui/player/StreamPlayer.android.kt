package dtv.mobile.ui.player

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.Tracks
import androidx.media3.common.VideoSize
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.datasource.cache.CacheDataSource
import androidx.media3.datasource.cache.LeastRecentlyUsedCacheEvictor
import androidx.media3.datasource.cache.SimpleCache
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector
import androidx.media3.exoplayer.video.VideoFrameMetadataListener
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.LifecycleOwner
import dtv.mobile.platform.Env1
import dtv.mobile.platform.Env2
import dtv.mobile.platform.Env3
import dtv.mobile.platform.Env4
import dtv.mobile.state.LocalVideoQuality
import dtv.mobile.state.VideoQuality
import dtv.mobile.util.AppLog
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/** 卡帧看门狗的采样间隔。 */
private const val STALL_CHECK_INTERVAL_MS = 2_000L

/**
 * 连续多久没有渲染出新的视频帧就判定为卡死。
 * 弱网抖动 / 首帧缓冲一般 3~5s 内出画面，12s 既宽松又不让用户干等。
 */
private const val STALL_TIMEOUT_MS = 12_000L

/** 一帧都没渲染过时的起播宽限（含软解回退）；比常规卡死判定更宽松。 */
private const val FIRST_FRAME_TIMEOUT_MS = 30_000L

/** 直播窗口落后时，原地 seek 回直播边缘的重试窗口：窗口内只允许一次，避免静默死循环。 */
private const val BEHIND_LIVE_WINDOW_RETRY_WINDOW_MS = 30_000L

/**
 * 应用级媒体缓存（仅用于点播/回放，直播不使用磁盘缓存以免增加延迟与磁盘占用）。
 * 作为单例长期持有：SimpleCache 可能被多个播放器共享，不能在单个播放器释放时关闭。
 */
private object PlayerCacheHolder {
  private const val MAX_CACHE_BYTES = 128L * 1024L * 1024L

  private var cache: SimpleCache? = null

  @Synchronized
  fun get(context: Context): SimpleCache {
    cache?.let { return it }
    val dir = File(context.cacheDir, "dtv_media_cache")
    val created = SimpleCache(dir, LeastRecentlyUsedCacheEvictor(MAX_CACHE_BYTES))
    cache = created
    return created
  }

  @Synchronized
  fun release() {
    cache?.let { runCatching { it.release() } }
    cache = null
  }
}

/** 释放播放器磁盘缓存（退出清理前调用，避免在缓存仍被持有时直接删目录导致索引损坏）。 */
fun releaseDtvMediaCache() {
  PlayerCacheHolder.release()
}

/**
 * 播放器可选增强配置：音频焦点、耳机断开暂停、GPU 友好缩放。
 * 逐项 try/catch，任何一项失败都不会影响正常起播。
 *
 * 明确不做的事：
 * - 不调用 setWakeMode(...)：它需要 android.permission.WAKE_LOCK，
 *   缺权限时会在起播获取锁的瞬间抛 SecurityException 直接闪退；
 *   PlayerView 的 keepScreenOn 已能保证播放期间屏幕常亮，无需唤醒锁。
 */
private fun ExoPlayer.applyOptionalPlayerConfig() {
  runCatching {
    // 音频焦点：来电/其他媒体播放时自动让出，避免声音叠加
    setAudioAttributes(
      AudioAttributes.Builder()
        .setUsage(C.USAGE_MEDIA)
        .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE)
        .build(),
      true,
    )
  }.onFailure { AppLog.w("DTV-Player", "setAudioAttributes failed: ${it.message}") }

  runCatching {
    // 耳机断开等"噪音"场景自动暂停，避免继续解码耗电
    setHandleAudioBecomingNoisy(true)
  }.onFailure { AppLog.w("DTV-Player", "setHandleAudioBecomingNoisy failed: ${it.message}") }

  runCatching {
    // GPU 友好的缩放模式，降低渲染开销
    videoScalingMode = C.VIDEO_SCALING_MODE_SCALE_TO_FIT_WITH_CROPPING
  }.onFailure { AppLog.w("DTV-Player", "setVideoScalingMode failed: ${it.message}") }
}

/** 构建带全部优化配置的播放器；调用方负责兜底异常。 */
private fun buildPlayer(
  context: Context,
  url: String,
  liveMode: Boolean,
  quality: VideoQuality,
): ExoPlayer {
  val headers = buildMap {
    put(
      "User-Agent",
      "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/122.0.0.0 Safari/537.36",
    )
    val u = url.lowercase()
    when {
      "huya" in u -> put("Referer", Env2.HOST + "/")
      "bilibili" in u -> put("Referer", Env4.LIVE_HOST + "/")
      "douyin" in u -> put("Referer", Env3.HOST + "/")
      "douyu" in u -> put("Referer", Env1.HOST + "/")
    }
  }

  val httpFactory = DefaultHttpDataSource.Factory()
    .setAllowCrossProtocolRedirects(true)
    .setDefaultRequestProperties(headers)
    // 连接/读取超时从默认 8s/8s 保持紧凑：坏线路（CDN 抖动、签名失效）能更快
    // 走到 onError → 换线路/换画质重连，而不是长时间卡在无响应的连接上。
    .setConnectTimeoutMs(8_000)
    .setReadTimeoutMs(8_000)

  // 直播走纯网络源（避免磁盘缓存带来的延迟与空间占用）；点播/回放启用 128MB 磁盘缓存。
  // 缓存初始化失败时回退到纯网络源，绝不影响起播。
  val dataSourceFactory = if (liveMode) {
    httpFactory
  } else {
    runCatching {
      CacheDataSource.Factory()
        .setCache(PlayerCacheHolder.get(context.applicationContext))
        .setUpstreamDataSourceFactory(httpFactory)
        .setFlags(CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR)
    }.getOrElse {
      AppLog.w("DTV-Player", "disk cache unavailable, fallback to http: ${it.message}")
      httpFactory
    }
  }

  // 缓冲策略：直播偏小（降低延迟、快速起播），点播偏大（抗网络抖动）。
  val loadControl = if (liveMode) {
    DefaultLoadControl.Builder()
      .setBufferDurationsMs(12_000, 24_000, 1_500, 3_000)
      .setPrioritizeTimeOverSizeThresholds(true)
      .build()
  } else {
    DefaultLoadControl.Builder()
      .setBufferDurationsMs(30_000, 60_000, 2_500, 5_000)
      .setPrioritizeTimeOverSizeThresholds(true)
      .build()
  }

  // 画质档位决定允许选择的视频轨分辨率上限。
  // 「最高」档不再限制 1080p：解除分辨率上限并强制取流中最高码率，优先保证画面清晰。
  // 注意：绝不在此处按听播状态关闭视频轨，也绝不在运行期切换轨道——
  // 任何形式的重建/切轨都会重新请求直播流地址，斗鱼等平台的直链带一次性
  // 签名 token 且 CDN 对并发连接敏感，第二次连接会被拒绝或限流
  // （表现为开启听播无限加载/黑屏无声音，关闭后画面过一会卡死）。
  // 听播只做「摘掉/挂回画面」，见下方 update 逻辑。
  val trackSelector = DefaultTrackSelector(context).apply {
    setParameters(
      buildUponParameters()
        .setMaxVideoSize(quality.maxWidth, quality.maxHeight)
        .setForceHighestSupportedBitrate(quality.forceHighestSupportedBitrate)
        .build(),
    )
  }

  return ExoPlayer.Builder(context)
    // 解码器回退：个别机型硬解该直播编码（如部分 HEVC 流）失败时，
    // 自动回退到软解继续播，而不是直接抛错误黑屏。只影响异常路径，正常机型零开销。
    .setRenderersFactory(
      DefaultRenderersFactory(context).setEnableDecoderFallback(true),
    )
    .setMediaSourceFactory(DefaultMediaSourceFactory(context).setDataSourceFactory(dataSourceFactory))
    .setLoadControl(loadControl)
    .setTrackSelector(trackSelector)
    .build()
    .apply {
      applyOptionalPlayerConfig()

      setMediaItem(MediaItem.fromUri(Uri.parse(url)))
      playWhenReady = true
      prepare()
    }
}

@Composable
actual fun StreamPlayer(
  url: String,
  playerGeneration: Int,
  fullscreen: Boolean,
  liveMode: Boolean,
  zoomToFill: Boolean,
  backgroundAudio: Boolean,
  onVideoAspectRatioChanged: (Float?) -> Unit,
  onError: (String) -> Unit,
  onStalled: () -> Unit,
  modifier: Modifier,
) {
  val context = LocalContext.current
  val lifecycleOwner = context.findActivity() as? LifecycleOwner
  val quality = LocalVideoQuality.current
  // 兜底：构建播放器的任何一步失败都不允许把 App 带崩，
  // 失败时降级为"零可选配置"的最简播放器继续起播。
  // 画质档位变化，或播放页解析到新地址（含地址字符串相同但流已死的换代），
  // 都会重建 ExoPlayer 实例；但 PlayerView 与 SurfaceView 始终复用同一个，
  // 不随换代销毁重建 —— 横屏全屏下重建 surface 会出现「有声音但黑屏」。
  //
  // 听播（backgroundAudio）不参与 remember key：开关听播绝不重建播放器。
  // 直播直链（尤其斗鱼）带一次性签名 token，CDN 对同一 token 的并发/二次
  // 连接敏感，重建=重新请求同一地址 → 被拒或限流（无限加载/黑屏/画面卡死）。
  // 听播只摘掉/挂回视频画面，播放器实例与网络连接完全不动。
  val player = remember(url, quality, playerGeneration) {
    runCatching {
      buildPlayer(
        context = context,
        url = url,
        liveMode = liveMode,
        quality = quality,
      )
    }
      .getOrElse { t ->
        AppLog.e("DTV-Player", "build player failed, fallback to minimal player: url=$url", t)
        ExoPlayer.Builder(context).build().apply {
          setMediaItem(MediaItem.fromUri(Uri.parse(url)))
          playWhenReady = true
          prepare()
        }
      }
  }

  // 「熄屏听播」：前台服务保活。视频画面的摘除/挂回在下方 AndroidView 中完成，
  // 这里只负责服务生命周期。
  // 0.3.2：key 不能带 player —— 直播断流自愈会换代重建 ExoPlayer，若在这里
  // release + acquire，服务会被 stop 再 start；此时应用常已退到后台，
  // Android 12+ 会以 ForegroundServiceStartNotAllowedException 拒绝启动，
  // 保活与常驻通知一起失效（后台音频随即被系统回收）。
  DisposableEffect(backgroundAudio) {
    if (backgroundAudio) {
      BackgroundAudioController.acquire(context)
    }
    onDispose {
      if (backgroundAudio) {
        BackgroundAudioController.release(context)
      }
    }
  }

  // 普通观看时按 Home / 锁屏立即暂停解码和网络读取；只有用户显式开启
  // 「熄屏听播」才允许后台继续音频。这里直接挂 LifecycleObserver，不能等
  // Compose 重组——Activity 已经 STOPPED 时，重组可能延后到下次回前台。
  //
  // 0.3.4：key 不再包含 backgroundAudio。之前切换「听播」会重建这个 effect，
  // 而 effect 里会无条件 player.play() —— 用户先手动暂停、再点听播时会被强行出声。
  // 现在听播开关只影响 ON_STOP 是否暂停（通过 rememberUpdatedState 读最新值）。
  val backgroundAudioState = rememberUpdatedState(backgroundAudio)
  DisposableEffect(player, lifecycleOwner) {
    if (lifecycleOwner == null) {
      onDispose {}
    } else {
      // 进后台那一刻是否本来在播：回前台只恢复「本来在播」的，手动暂停的保持暂停。
      var resumeOnStart = false
      val observer = LifecycleEventObserver { _, event ->
        when (event) {
          Lifecycle.Event.ON_START -> if (resumeOnStart) {
            resumeOnStart = false
            player.play()
          }
          Lifecycle.Event.ON_STOP -> {
            if (!backgroundAudioState.value) {
              resumeOnStart = player.playWhenReady
              player.pause()
            }
          }
          else -> Unit
        }
      }
      lifecycleOwner.lifecycle.addObserver(observer)
      if (lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED) ||
        backgroundAudioState.value
      ) {
        player.play()
      } else {
        player.pause()
      }
      onDispose {
        lifecycleOwner.lifecycle.removeObserver(observer)
      }
    }
  }

  // 直播卡帧看门狗：CDN 静默断链、直播窗口落后、解码器卡住时，ExoPlayer 常常
  // 既不回调 onPlayerError 也不退出 BUFFERING，最后一帧会一直挂在屏幕上；
  // 弹幕是独立的 WebSocket，仍在正常刷新 —— 这就是「画面不动但有弹幕」。
  // v0.2.26 的断流自愈只在 onError 触发，对这种「静默卡死」完全无效。
  // 这里用 VideoFrameMetadataListener 直接监测「有没有新视频帧被渲染」：
  // 连续 12s 没有新帧就判定卡死，交给播放页重取地址并重建播放器。
  // 判定规则抽成 commonMain 的纯函数 decideWatchdogAction，由 commonTest 覆盖
  // （见 PlaybackWatchdogTest），避免「只在真机上才验证得了」。
  // 切后台 / 熄屏听播 / 出错待恢复不算卡死；但前台意外暂停（AUDIOFOCUS_LOSS
  // 会把 playWhenReady 永久置 false）必须算，否则画面会一直定格。
  val onStalledRef = rememberUpdatedState(onStalled)
  val backgroundAudioRef = rememberUpdatedState(backgroundAudio)
  DisposableEffect(player) {
    val handler = Handler(Looper.getMainLooper())
    val lastFrameAtMs = AtomicLong(0L)
    val framesEverRendered = AtomicBoolean(false)
    val frameListener = VideoFrameMetadataListener { _, _, _, _ ->
      // 回调在播放线程执行，只做原子写，正常播放约 30~60 次/秒，开销可忽略。
      framesEverRendered.set(true)
      lastFrameAtMs.set(SystemClock.elapsedRealtime())
    }
    runCatching { player.setVideoFrameMetadataListener(frameListener) }
      .onFailure { AppLog.w("DTV-Player", "frame metadata listener unavailable: ${it.message}") }

    // 拔耳机/蓝牙断开时 ExoPlayer 会主动 pause（reason=AUDIO_BECOMING_NOISY）。
    // 这是用户预期内的暂停：如果当成卡死去重连，12 秒后声音会从外放重新响起来。
    val pausedByBecomingNoisy = AtomicBoolean(false)
    val stateListener = object : Player.Listener {
      override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
        pausedByBecomingNoisy.set(
          !playWhenReady && reason == Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_BECOMING_NOISY,
        )
      }
    }
    runCatching { player.addListener(stateListener) }
      .onFailure { AppLog.w("DTV-Player", "add player listener failed: ${it.message}") }

    var lastHealthyAtMs = SystemClock.elapsedRealtime()
    var fired = false
    val tick = object : Runnable {
      override fun run() {
        if (fired) return
        val now = SystemClock.elapsedRealtime()
        val foreground = lifecycleOwner?.lifecycle?.currentState
          ?.isAtLeast(Lifecycle.State.STARTED) ?: true
        val lastFrame = lastFrameAtMs.get()
        when (
          decideWatchdogAction(
            nowMs = now,
            lastFrameAtMs = lastFrame,
            framesEverRendered = framesEverRendered.get(),
            playWhenReady = player.playWhenReady,
            isPlaying = player.isPlaying,
            hasPlayerError = player.playerError != null,
            appForeground = foreground,
            listenOnly = backgroundAudioRef.value,
            lastHealthyAtMs = lastHealthyAtMs,
            pausedByBecomingNoisy = pausedByBecomingNoisy.get(),
            stallTimeoutMs = STALL_TIMEOUT_MS,
            firstFrameTimeoutMs = FIRST_FRAME_TIMEOUT_MS,
          )
        ) {
          WatchdogAction.ResetGrace -> {
            // 这些状态下没有画面是预期行为：刷新心跳，避免恢复后把暂停期间空白误判为卡死
            lastFrameAtMs.set(now)
            lastHealthyAtMs = now
          }
          WatchdogAction.Healthy -> {
            // 只有「确实在播」才刷新健康心跳；没在播时让它累计超时，兜住从未出帧的情况
            if (player.isPlaying) lastHealthyAtMs = now
          }
          WatchdogAction.Recover -> {
            fired = true
            AppLog.w(
              "DTV-Player",
              "video stalled: url=$url noFrame=${now - lastFrame}ms " +
                "state=${player.playbackState} playWhenReady=${player.playWhenReady}, requesting reload",
            )
            onStalledRef.value()
            return
          }
        }
        handler.postDelayed(this, STALL_CHECK_INTERVAL_MS)
      }
    }
    handler.postDelayed(tick, STALL_CHECK_INTERVAL_MS)
    onDispose {
      handler.removeCallbacks(tick)
      runCatching { player.removeListener(stateListener) }
      runCatching { player.clearVideoFrameMetadataListener(frameListener) }
    }
  }

  DisposableEffect(player, url) {
    var lastBehindLiveWindowRetryMs = 0L
    // 「有声无画」检测：抖音 FLV 可能是 HEVC-in-FLV，个别机型只能解出音频，
    // 表现为黑屏有声音、也永远等不到 onVideoSizeChanged。tracks 首次回调常常
    // 只含音频轨（视频轨稍后补齐），所以给 4 秒宽限期再复查一次 currentTracks。
    var reportedNoVideo = false
    val trackHandler = Handler(Looper.getMainLooper())
    val noVideoCheck = Runnable {
      if (reportedNoVideo) return@Runnable
      val groups = player.currentTracks.groups
      val hasVideo = groups.any { it.type == C.TRACK_TYPE_VIDEO && it.length > 0 }
      val hasAudio = groups.any { it.type == C.TRACK_TYPE_AUDIO && it.length > 0 }
      if (!hasVideo && hasAudio) {
        reportedNoVideo = true
        AppLog.w("DTV-Player", "audio-only stream (no video track), requesting reload url=$url")
        onError("__no_video_track__")
      }
    }
    val listener = object : Player.Listener {
      override fun onPlayerError(error: PlaybackException) {
        AppLog.e("DTV-Player", "ExoPlayer error url=$url code=${error.errorCodeName}", error)
        if (error.errorCode == PlaybackException.ERROR_CODE_BEHIND_LIVE_WINDOW) {
          // 只在 30s 内允许一次「原地 seek 回直播边缘」。旧逻辑无限次吞掉这个错误，
          // seekToDefaultPosition()+prepare() 又常常恢复不了（地址/会话已过期），
          // 结果就是画面永久停在最后一帧、上层完全收不到任何通知。
          // 超出窗口仍失败时把错误交给播放页，走重取地址 + 重建播放器。
          val now = SystemClock.elapsedRealtime()
          if (now - lastBehindLiveWindowRetryMs > BEHIND_LIVE_WINDOW_RETRY_WINDOW_MS) {
            lastBehindLiveWindowRetryMs = now
            runCatching {
              player.seekToDefaultPosition()
              player.prepare()
            }
            return
          }
          AppLog.w("DTV-Player", "behind live window repeatedly, escalating to full reload")
          onError("直播窗口已落后，需要重新获取播放地址")
          return
        }

        val causeMsg = generateSequence(error.cause) { it.cause }
          .mapNotNull { it.message }
          .firstOrNull { it.contains("Invalid input to toASCII") }

        if (causeMsg != null && url.startsWith("https://")) {
          // Workaround for some CDN hosts containing '_' which breaks IDN/SNI on Android.
          AppLog.w("DTV-Player", "retrying with http due to toASCII failure. url=$url")
          onError("__retry_http__:" + url.replaceFirst("https://", "http://"))
          return
        }

        onError(error.message ?: "播放器错误: ${error.errorCodeName}")
      }

      override fun onTracksChanged(tracks: Tracks) {
        // 没有任何视频轨 → 4 秒后复查，仍没有就上报「有声无画」。
        if (tracks.groups.none { it.type == C.TRACK_TYPE_VIDEO && it.length > 0 }) {
          trackHandler.removeCallbacks(noVideoCheck)
          trackHandler.postDelayed(noVideoCheck, 4_000)
        }
        val selectedVideo = tracks.groups
          .filter { it.type == androidx.media3.common.C.TRACK_TYPE_VIDEO }
          .flatMap { g -> (0 until g.length).mapNotNull { idx -> if (g.isTrackSelected(idx)) g.getTrackFormat(idx) else null } }
        val selectedAudio = tracks.groups
          .filter { it.type == androidx.media3.common.C.TRACK_TYPE_AUDIO }
          .flatMap { g -> (0 until g.length).mapNotNull { idx -> if (g.isTrackSelected(idx)) g.getTrackFormat(idx) else null } }

        val videoDesc = selectedVideo.firstOrNull()?.let { f ->
          "mime=${f.sampleMimeType} codecs=${f.codecs} ${f.width}x${f.height}"
        } ?: "none"
        val audioDesc = selectedAudio.firstOrNull()?.let { f ->
          "mime=${f.sampleMimeType} codecs=${f.codecs} ch=${f.channelCount} sr=${f.sampleRate}"
        } ?: "none"
        AppLog.i("DTV-Player", "tracks url=$url video=$videoDesc audio=$audioDesc")
      }

      override fun onVideoSizeChanged(videoSize: VideoSize) {
        val rawW = videoSize.width
        val rawH = videoSize.height
        val rotation = videoSize.unappliedRotationDegrees
        val pixelRatio = videoSize.pixelWidthHeightRatio

        val (w, h) = if (rotation == 90 || rotation == 270) rawH to rawW else rawW to rawH
        val aspect = if (w > 0 && h > 0) (w.toFloat() * pixelRatio) / h.toFloat() else null

        AppLog.i(
          "DTV-Player",
          "video size url=$url size=${rawW}x${rawH} rotation=$rotation pixelRatio=$pixelRatio aspect=$aspect",
        )
        onVideoAspectRatioChanged(aspect)
      }

      override fun onRenderedFirstFrame() {
        AppLog.i("DTV-Player", "rendered first frame url=$url")
      }
    }
    player.addListener(listener)
    onDispose {
      trackHandler.removeCallbacks(noVideoCheck)
      // 1) 先摘除监听：销毁时 stop()/release() 仍会派发 onVideoSizeChanged 等回调，
      //    若回调回播放页会造成退出瞬间的状态抖动，甚至重新拉起播放器。
      player.removeListener(listener)
      // 2) 延后一帧再彻底销毁：换代时 AndroidView.update 会先把新播放器挂到同一个
      //    PlayerView 上，setPlayer() 需要对旧 player 调 clearVideoSurfaceView。
      //    若这里同步 release，旧 player 已释放会引入竞态；post 到下一帧最稳。
      Handler(Looper.getMainLooper()).post {
        AppLog.i("DTV-Player", "destroying player url=$url")
        runCatching {
          player.playWhenReady = false
          player.stop()
          player.clearMediaItems()
          player.release()
        }
        AppLog.i("DTV-Player", "player destroyed url=$url")
      }
    }
  }

  // PlayerView / SurfaceView 全程复用同一个实例，绝不随换代销毁重建。
  // 之前用 key(player) 在换画质 / 重连时把 View 一起换新，横屏全屏下新
  // SurfaceView 常常挂不上，表现为「有声音但黑屏，切竖屏重新测量才恢复」。
  // 换代只换 ExoPlayer 实例：下面 update 里 view.player 变化会把同一个
  // surface 重新绑到新播放器（PlayerView.setPlayer 的官方姿势）。
  //
  // 听播的「纯音频」通过 update 里的 clearVideoSurface 实现：
  // - 开启听播 → view.player 置 null 并 clearVideoSurface()，视频解码停止出画面，
  //   音频/网络连接完全不受影响（不重连、不切轨、不重建）；
  // - 关闭听播 → view.player 重新挂回，用同一个 surface 恢复视频渲染。
  AndroidView(
    modifier = modifier,
    factory = {
      PlayerView(it).apply {
        useController = false
        controllerAutoShow = false
        // 播放页已经有自己的加载指示器；PlayerView 再叠一个缓冲转圈会产生
        // 重复动画与无意义的 View 重绘。
        setShowBuffering(PlayerView.SHOW_BUFFERING_NEVER)
        resizeMode = if (zoomToFill) AspectRatioFrameLayout.RESIZE_MODE_ZOOM else AspectRatioFrameLayout.RESIZE_MODE_FIT
        // Keep screen on during playback (some Android 16 devices will otherwise follow a short system timeout).
        keepScreenOn = true
        this.player = player
      }
    },
    onRelease = { view ->
      // 复位屏幕常亮，避免离开播放页后系统仍保持常亮耗电
      view.keepScreenOn = false
      // Detach the player before the view is recycled so the composable-level
      // release below is the only owner of the ExoPlayer lifecycle.
      if (view.player === player) {
        view.player = null
      }
    },
    update = { view ->
      // 先判断是否真的有变化：播放页每 120ms 弹幕批就会重组一次，
      // 无条件的 requestLayout+invalidate 会让播放视图整帧白做一次
      // 测量/布局/重绘（CPU 白烧）。仅在画质档位（resizeMode）、
      // 听播开关（keepScreenOn）、播放器实例任一变化时才触发。
      val targetResizeMode =
        if (zoomToFill) AspectRatioFrameLayout.RESIZE_MODE_ZOOM else AspectRatioFrameLayout.RESIZE_MODE_FIT
      val targetKeepScreenOn = !backgroundAudio
      val targetPlayer: Player? = if (backgroundAudio) null else player
      val changed = view.resizeMode != targetResizeMode ||
        view.keepScreenOn != targetKeepScreenOn ||
        view.player !== targetPlayer

      view.resizeMode = targetResizeMode
      view.useController = false
      view.controllerAutoShow = false
      // 听播时允许熄屏（画面已摘除，屏幕常亮毫无意义）
      view.keepScreenOn = targetKeepScreenOn
      if (view.player !== targetPlayer) {
        view.player = targetPlayer
        if (targetPlayer == null) {
          // 显式清掉播放器上的输出 surface：视频解码停止出画面，
          // 音频与网络连接保持原样（不重连直播流）。
          runCatching { player.clearVideoSurface() }
        }
      }
      if (changed && targetPlayer != null) {
        view.post {
          view.requestLayout()
          view.invalidate()
        }
      }
    },
  )
}

private tailrec fun Context.findActivity(): Activity? = when (this) {
  is Activity -> this
  is ContextWrapper -> baseContext.findActivity()
  else -> null
}

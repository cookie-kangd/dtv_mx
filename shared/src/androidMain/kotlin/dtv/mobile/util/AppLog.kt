package dtv.mobile.util

import android.content.Context
import android.os.Process
import android.util.Log
import java.io.File
import java.io.FileWriter
import java.io.PrintWriter
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * 日志时间戳格式化器。
 *
 * SimpleDateFormat 既非线程安全、构造开销又不小；appendRaw 会被主线程、
 * WebSocket 接收线程、后台任务线程等各种调用方直接使用，因此按线程各持一份复用
 * （每条日志原本都要 new 一个 Formatter，高频日志下是笔可观的浪费）。
 */
private val DATE_FORMAT: ThreadLocal<SimpleDateFormat> =
  object : ThreadLocal<SimpleDateFormat>() {
    override fun initialValue(): SimpleDateFormat = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US)
  }

object AppLog {
  private val lock = Any()
  @Volatile private var file: File? = null

  /**
   * 是否把 Debug/Info 日志写入日志文件。
   *
   * Release 默认关闭：直播场景里 `I` 级日志密度很高（每个 HTTP 请求、每次
   * 封面/头像加载都会写一条），后台持续落盘是待机耗电与偶发卡顿的来源之一。
   * `W`/`E` 仍然照常落盘，线上排障不受影响。由 Application 按 debuggable 标志设置。
   */
  @Volatile var verbose: Boolean = true

  private sealed interface Cmd
  private class Line(val text: String) : Cmd
  private class Flush(val latch: CountDownLatch) : Cmd

  // 有界队列：落盘线程卡死/异常时若无界堆积，极端情况下日志能把内存吃穿。
  // 入队点用的都是 offer()，队列满时新日志直接丢弃（丢弃优于 OOM），
  // 正常吞吐下（批量 drainTo 128）队列长度长期为个位数，1024 绰绰有余。
  private val queue = LinkedBlockingQueue<Cmd>(1024)
  @Volatile private var started = false

  fun init(context: Context) {
    if (file != null) return
    synchronized(lock) {
      if (file != null) return
      val dir = File(context.filesDir, "dtv-logs").apply { mkdirs() }
      val name = "dtv-${SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())}.log"
      file = File(dir, name)
      startWriterLocked(dir)
      Log.i("DTV-LOG", "log file: ${file!!.absolutePath}")
      appendRaw("I", "DTV-LOG", "log file: ${file!!.absolutePath}", null)
    }
  }

  /**
   * 日志改为「内存队列 + 唯一后台写线程批量落盘」：
   * 任何线程（含主线程、弹幕 WS 接收线程）打日志时只做一次入队，
   * 不再同步开关文件写盘——热路径的磁盘 IO 抖动（卡顿+耗电来源）被彻底移走。
   * 写线程以低优先级运行，批量攒够一次 open/write/close，空闲时零开销阻塞等待。
   */
  private fun startWriterLocked(dir: File) {
    if (started) return
    started = true
    Thread {
      runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND) }
      // 旧日志清理挪到后台线程，启动路径零磁盘 IO
      runCatching { cleanupOldLogs(dir, keep = 10) }
      while (true) {
        try {
          val first = queue.take()
          val batch = ArrayList<Cmd>(32)
          batch.add(first)
          queue.drainTo(batch, 128)
          val sb = StringBuilder()
          var pendingFlush: CountDownLatch? = null
          for (c in batch) {
            when (c) {
              is Line -> sb.append(c.text)
              is Flush -> pendingFlush = c.latch
            }
          }
          // 这里不能写 `val f = file ?: continue`：continue 会直接跳过下面的
          // pendingFlush?.countDown()，而 flushSync 正 await 在这个 latch 上 ——
          // init 还没完成时（file 为 null）崩溃日志会白等到 3s 超时才放行，
          // 最该被可靠落盘的崩溃记录反而最容易丢。
          val f = file
          if (f != null && sb.isNotEmpty()) {
            runCatching { FileWriter(f, true).use { it.write(sb.toString()) } }
          }
          // flush 放行必须放在写盘完成之后，保证 flushSync 返回时日志已落盘
          pendingFlush?.countDown()
        } catch (_: InterruptedException) {
          return@Thread
        } catch (t: Throwable) {
          // 只 catch InterruptedException 时，一次 IO 异常就会让写线程直接 return，
          // 之后所有日志静默丢失且无任何提示（日志是线上排查的唯一手段）。
          // 非中断类异常吞掉后继续跑，保证写线程存活。
          runCatching { android.util.Log.w("DTV-AppLog", "log writer error", t) }
        }
      }
    }.apply { name = "dtv-log-writer" }.start()
  }

  /** 阻塞直到队列内已产生的日志全部落盘（崩溃记录读取日志尾部前调用）。 */
  fun flushSync() {
    if (!started) return
    val latch = CountDownLatch(1)
    // 队列满时 offer 会返回 false 并静默丢弃这条 Flush。不检查就 await 的话，
    // 崩溃记录会白等满 3 秒超时，而想落盘的日志依旧没落盘 —— 白赔 3 秒。
    if (!queue.offer(Flush(latch))) return
    runCatching { latch.await(3, TimeUnit.SECONDS) }
  }

  fun currentLogFilePath(): String? = file?.absolutePath

  fun d(tag: String, message: String) {
    Log.d(tag, message)
    if (!verbose) return
    appendRaw("D", tag, message, null)
  }

  fun i(tag: String, message: String) {
    Log.i(tag, message)
    if (!verbose) return
    appendRaw("I", tag, message, null)
  }

  fun w(tag: String, message: String, t: Throwable? = null) {
    if (t != null) Log.w(tag, message, t) else Log.w(tag, message)
    appendRaw("W", tag, message, t)
  }

  fun e(tag: String, message: String, t: Throwable? = null) {
    if (t != null) Log.e(tag, message, t) else Log.e(tag, message)
    appendRaw("E", tag, message, t)
  }

  private fun cleanupOldLogs(dir: File, keep: Int) {
    val logs = dir.listFiles()?.filter { it.isFile && it.name.endsWith(".log") }.orEmpty()
      .sortedByDescending { it.lastModified() }
    logs.drop(keep).forEach { runCatching { it.delete() } }
  }

  private fun appendRaw(level: String, tag: String, message: String, t: Throwable?) {
    val f = file ?: return
    // 队列是有界（1024）且满了直接丢弃，所以先看有没有位置，
    // 再做「格式化时间戳 + 拼字符串 + 栈渲染」这些纯 CPU 工作。
    // 顺序反过来时：弹幕每秒几十条 + 首页几十个请求，
    // 队列打满后每一次调用都在白烧一次字符串拼接，然后 offer 失败被丢掉。
    if (queue.remainingCapacity() == 0) return
    val now = DATE_FORMAT.get().format(Date())
    val line = buildString {
      append(now)
      append(" [")
      append(level)
      append("] ")
      append(tag)
      append(": ")
      append(message)
      if (t != null) {
        append('\n')
        append(t.stackTraceStringCompat())
      }
      append('\n')
    }

    queue.offer(Line(line))
  }
}

private fun Throwable.stackTraceStringCompat(): String {
  val sw = StringWriter()
  PrintWriter(sw).use { pw -> this.printStackTrace(pw) }
  return sw.toString()
}

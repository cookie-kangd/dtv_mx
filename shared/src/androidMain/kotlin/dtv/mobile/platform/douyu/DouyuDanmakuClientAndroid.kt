package dtv.mobile.platform.douyu
import dtv.mobile.platform.Env1

import dtv.mobile.repo.DanmakuMessage
import dtv.mobile.util.AppLog
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.min
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job

class DouyuDanmakuClientAndroid(
  // 弹幕 WS 专用客户端：readTimeout 关掉（长连接常态就是长时间没数据），并发 ping 做半开检测。
  // 不开 ping 时，网络切换 / 弱网丢包形成的半开连接不会触发 onFailure，斗鱼自带的 app 层心跳
  // send() 也照样返回 true，`done.await()` 会永久挂起 —— 弹幕从此静默且永不重连。
  // （与抖音/虎牙客户端同款配置）
  private val okHttp: OkHttpClient = OkHttpClient.Builder()
    .connectTimeout(10, TimeUnit.SECONDS)
    .readTimeout(0, TimeUnit.MILLISECONDS)
    .writeTimeout(10, TimeUnit.SECONDS)
    .pingInterval(20, TimeUnit.SECONDS)
    .build(),
) {
  fun observe(roomId: String): Flow<DanmakuMessage> = callbackFlow {
    fun encode(msg: String): ByteString {
      val msgBytes = msg.toByteArray(Charsets.UTF_8)
      val packetLen = msgBytes.size + 9
      val buf = ByteBuffer.allocate(4 + 4 + 2 + 1 + 1 + msgBytes.size + 1)
      buf.order(ByteOrder.LITTLE_ENDIAN)
      buf.putInt(packetLen)
      buf.putInt(packetLen)
      buf.putShort(689.toShort())
      buf.put(0)
      buf.put(0)
      buf.put(msgBytes)
      buf.put(0)
      return ByteString.of(*buf.array())
    }

    fun decodeDouyuEscapes(value: String): String {
      return value.replace("@S", "/").replace("@A", "@")
    }

    fun parseMap(content: String): Map<String, String> {
      val map = HashMap<String, String>(16)
      content.split('/').forEach { item ->
        if (item.isBlank()) return@forEach
        val idx = item.indexOf("@=")
        if (idx <= 0) return@forEach
        val k = item.substring(0, idx)
        val v = item.substring(idx + 2)
        map[k] = decodeDouyuEscapes(v)
      }
      return map
    }

    // Reconnect loop with backoff (matches desktop behavior)
    // 必须显式 Dispatchers.IO：callbackFlow 的收集方在 UI 层，默认继承的是 Main.immediate，
    // 本循环里有 WebSocket 发送、心跳 delay 等阻塞/长驻操作，跑在主线程会卡 UI。
    // （虎牙 / B站 / 抖音三个客户端都是这么写的）
    launch(Dispatchers.IO) {
      var backoff = 1000L
      while (isActive) {
        val done = CompletableDeferred<Unit>()
        // 这三个量由 OkHttp 的回调线程写入、由本协程在 done.await() 之后和 finally 里读取，
        // 必须是原子容器：普通局部变量在线程间没有可见性保证，一旦 finally 读到过期值，
        // 心跳协程 / WebSocket 就永远不会被清理（漏掉的心跳会持续 45s 向一条已死的连接发包）。
        val socket = AtomicReference<WebSocket?>(null)
        val heartbeatJob = AtomicReference<Job?>(null)
        val connected = AtomicBoolean(false)
        // 最近一次收到任何数据的时刻：用来发现「连上了但服务端一直不说话」的假连接。
        val lastMessageAt = java.util.concurrent.atomic.AtomicLong(System.currentTimeMillis())
        try {
          val req = Request.Builder()
            .url(Env1.DANMU_WS)
            .addHeader("Sec-WebSocket-Protocol", "binary")
            .build()

          val listener = object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
              socket.set(webSocket)
              connected.set(true)
              webSocket.send(encode("type@=loginreq/roomid@=$roomId/"))
              webSocket.send(encode("type@=joingroup/rid@=$roomId/gid@=1/"))

              heartbeatJob.set(launch {
                var ticks = 0
                while (isActive) {
                  delay(5_000)
                  ticks++
                  // 15 秒没有任何数据：WebSocket 是通的，但服务端不推流（房间号不对、
                  // 被限流、或半开连接）。此时不主动断开就会一直「加载中」——
                  // 之前正是这个状态下永远等不到消息。断开交给重连循环处理。
                  val idle = System.currentTimeMillis() - lastMessageAt.get()
                  if (idle > 15_000L) {
                    AppLog.w(
                      "DTV-Douyu-Danmaku",
                      "douyu 弹幕静默 ${idle}ms，主动重连 roomId=$roomId",
                    )
                    webSocket.cancel()
                    break
                  }
                  // 每 45 秒发一次心跳（服务端要求的心跳周期），不再用独立 delay。
                  if (ticks % 9 == 0 && socket.get()?.send(encode("type@=mrkl/")) == false) break
                }
              })
            }

            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
              val data = bytes.toByteArray()
              if (data.size < 13) return
              lastMessageAt.set(System.currentTimeMillis())

              fun handleText(text: String) {
                val m = parseMap(text)
                if (m["type"] != "chatmsg") return
                val user = m["nn"].orEmpty().ifBlank { "unknown" }
                val content = m["txt"].orEmpty()
                val userLevel = m["level"]?.toIntOrNull() ?: 0
                val fans = m["bl"]?.toIntOrNull() ?: 0
                val color = m["col"]
                trySend(
                  DanmakuMessage(
                    roomId = roomId,
                    user = user,
                    content = content,
                    userLevel = userLevel,
                    fansClubLevel = fans,
                    color = color,
                  ),
                )
              }

              // 0.3.6 修复：斗鱼会把多个包拼在同一条 WebSocket 消息里
              // （实测一帧 349 字节 = 298 + 51 两个包）。原实现直接把 12 字节之后的
              // 全部内容当成一个消息，第二个包起全部丢失，拆包时还会把下一包的
              // 二进制头混进字段值 —— 热门房间弹幕越多、丢得越多，表现为
              // 「有的房间完全没弹幕、有的弹幕严重缺条」。
              // 现在按包头里 4 字节小端长度逐包切分，每包独立解析。
              var pos = 0
              while (pos + 13 <= data.size) {
                val len = readDouyuPacketLength(data, pos)
                if (len < 13 || pos + len > data.size) break
                val payloadStart = pos + 12
                val payloadEnd = pos + len - 1
                if (payloadEnd > payloadStart) {
                  runCatching { data.copyOfRange(payloadStart, payloadEnd).toString(Charsets.UTF_8) }
                    .getOrNull()
                    ?.takeIf { it.isNotEmpty() }
                    ?.let(::handleText)
                }
                pos += len
              }
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
              webSocket.close(code, reason)
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
              done.complete(Unit)
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
              done.complete(Unit)
            }
          }

          socket.set(okHttp.newWebSocket(req, listener))
          done.await()
          // 连上过说明链路本身没问题，退避立刻复位；否则一次断线累积会把重连间隔
          // 推到 30s 并永久停留（成功连接也不回落），网络恢复后还要白等半分钟。
          if (connected.get()) backoff = 1000L
        } catch (ce: CancellationException) {
          throw ce
        } catch (t: Throwable) {
          // 不再静默吞掉：弹幕空白时至少能从日志判断是连不上、被拒还是解析失败。
          AppLog.w("DTV-Douyu-Danmaku", "douyu 弹幕会话异常 roomId=$roomId", t)
        } finally {
          heartbeatJob.get()?.cancel()
          socket.get()?.cancel()
        }
        delay(backoff)
        backoff = min(backoff * 2, 30_000L)
      }
    }

    awaitClose {
      // Child coroutines are cancelled automatically when the flow collector is cancelled.
    }
  }
}

/** 斗鱼包头前 4 字节是整包长度（小端，含 12 字节头与包尾 \0）。 */
private fun readDouyuPacketLength(data: ByteArray, offset: Int): Int {
  return (data[offset].toInt() and 0xFF) or
    ((data[offset + 1].toInt() and 0xFF) shl 8) or
    ((data[offset + 2].toInt() and 0xFF) shl 16) or
    ((data[offset + 3].toInt() and 0xFF) shl 24)
}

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
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.min
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job

class DouyuDanmakuClientAndroid(
  // 弹幕 WS 专用客户端。**绝对不能开 pingInterval**：
  // 实测（0.4.2 日志）连接生命周期精确是 20.0 秒 —— 正好是 pingInterval 的周期。
  // 客户端每 20 秒发一次 WebSocket PING，斗鱼服务端回的控制帧不合规（FIN=0），
  // OkHttp 直接抛 "Control frames must be final." 把连接判死。
  // 结果就是弹幕每 20 秒断一次、每次断 1 秒多，收包被反复截断，看起来「零星几条」。
  // 半开连接改为在 45 秒心跳里按「多久没收到任何数据」判断（超过 120 秒才重连），
  // 不再依赖 WS ping。
  private val okHttp: OkHttpClient = OkHttpClient.Builder()
    .connectTimeout(10, TimeUnit.SECONDS)
    .readTimeout(0, TimeUnit.MILLISECONDS)
    .writeTimeout(10, TimeUnit.SECONDS)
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
        // 每条连接一份：用于只记录一次「收到第一条弹幕」，方便线上排查
        // 「进了房间收不到弹幕」到底是连不上、没入组，还是房间本身没人说话。
        val firstMessage = AtomicBoolean(false)
        // 本次连接建立成功的时刻，用于判断「稳定连接后断开」还是「连上就被踢」。
        val connectedAtMs = AtomicLong(0L)
        // 最近一次收到任何数据的时刻：没有 WS ping 之后，用它识别半开连接。
        val lastDataAtMs = AtomicLong(System.currentTimeMillis())
        try {
          val req = Request.Builder()
            .url(Env1.DANMU_WS)
            .addHeader("Sec-WebSocket-Protocol", "binary")
            .build()

          val listener = object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
              socket.set(webSocket)
              connected.set(true)
              connectedAtMs.set(System.currentTimeMillis())
              lastDataAtMs.set(System.currentTimeMillis())
              AppLog.i("DTV-Douyu-Danmaku", "ws opened roomId=$roomId")
              webSocket.send(encode("type@=loginreq/roomid@=$roomId/"))
              // gid 必须是 -9999（海量弹幕组）：gid=1 是默认组，服务端只推零星几条弹幕，
              // 十几万人的直播间看起来像「没弹幕」。参考 SlotSun/dart_simple_live。
              webSocket.send(encode("type@=joingroup/rid@=$roomId/gid@=-9999/"))

              heartbeatJob.set(launch {
                // 斗鱼服务端要求客户端周期性发 mrkl 心跳保持连接。
                // 由于关掉了 OkHttp 的 WS ping（会被服务端的控制帧判死），
                // 这里顺带承担半开连接检测：连续 120 秒一个字节都没收到就主动
                // 断开重连。安静房间十几秒没数据是正常的，120 秒足够宽松，
                // 不会像 0.3.7 那样把健康连接误杀。
                while (isActive) {
                  delay(45_000)
                  val ws = socket.get() ?: break
                  val idleMs = System.currentTimeMillis() - lastDataAtMs.get()
                  if (idleMs > 120_000L) {
                    AppLog.w("DTV-Douyu-Danmaku", "no data ${idleMs}ms, reconnecting roomId=$roomId")
                    ws.cancel()
                    break
                  }
                  ws.send(encode("type@=mrkl/"))
                }
              })
            }

            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
              lastDataAtMs.set(System.currentTimeMillis())
              val data = bytes.toByteArray()
              if (data.size < 13) return

              fun handleText(text: String) {
                val m = parseMap(text)
                when (m["type"]) {
                  // 登录受理：服务端收到 loginreq 后才会真正把连接挂进房间分组，
                  // 紧跟在 loginreq 后面的 joingroup 有可能被丢弃（表现为进房后
                  // 半天收不到弹幕）。拿到 loginres 立刻补发一次，保证一定入组。
                  "loginres" -> {
                    AppLog.i("DTV-Douyu-Danmaku", "loginres roomId=$roomId")
                    webSocket.send(encode("type@=joingroup/rid@=$roomId/gid@=-9999/"))
                  }

                  "chatmsg" -> {
                    // 0.3.10 修复（回滚）：0.3.9 照搬 dart_simple_live 加了「只显示粉丝发言(if=1)」
                    // 的过滤，但实测斗鱼的 chatmsg 里**根本没有 if 字段**（29 条样本里 27 条缺该字段，
                    // 另一轮 19 条全部没有）—— 过滤后等于把所有弹幕都丢掉，表现为「进了直播间没有弹幕」。
                    // if 字段只存在于 uenter 等其它消息类型。这里不再按 if 过滤。
                    if (firstMessage.compareAndSet(false, true)) {
                      AppLog.i("DTV-Douyu-Danmaku", "first chatmsg roomId=$roomId")
                    }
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

                  // 进场提示：网页版聊天区同样会显示「xxx 进入了直播间」。
                  // 实测热门房 20 秒内 chatmsg 21 条、uenter 20 条，只显示 chatmsg
                  // 会让弹幕区比网页冷清一半，看起来像「零星几条」。
                  "uenter" -> {
                    val nn = m["nn"].orEmpty().trim()
                    if (nn.isNotEmpty()) {
                      trySend(
                        DanmakuMessage(
                          roomId = roomId,
                          user = nn,
                          content = "进入了直播间",
                          userLevel = m["level"]?.toIntOrNull() ?: 0,
                        ),
                      )
                    }
                  }

                  else -> Unit
                }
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
              AppLog.w("DTV-Douyu-Danmaku", "ws closed roomId=$roomId code=$code reason=$reason")
              done.complete(Unit)
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
              AppLog.w(
                "DTV-Douyu-Danmaku",
                "ws failure roomId=$roomId code=${response?.code} ${t.message}",
              )
              done.complete(Unit)
            }
          }

          socket.set(okHttp.newWebSocket(req, listener))
          done.await()
          // 斗鱼会偶发发送不合规的 WebSocket 控制帧（分片未结束的 ping/close），
          // OkHttp 会直接抛 "Control frames must be final." 并把连接判死。
          // 这是服务端行为、改不了，但每断一次就丢一段弹幕（旧实现固定等 1s 才重连，
          // 抖动几次后看起来就是「零星几条」）。所以按存活时长区分：
          // 稳定存活过 2 秒 → 只等 200ms 立刻重连，断档几乎不可感知；
          // 连上就被踢 → 按指数退避，避免打爆服务端。
          val aliveMs = if (connected.get()) System.currentTimeMillis() - connectedAtMs.get() else 0L
          if (aliveMs >= 2_000L) {
            delay(200L)
            backoff = 1_000L
          } else {
            delay(backoff)
            backoff = min(backoff * 2, 30_000L)
          }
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

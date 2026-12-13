package dtv.mobile.sync

import dtv.mobile.net.createHttpClient
import io.ktor.client.call.body
import io.ktor.client.request.get
import io.ktor.client.request.parameter
import io.ktor.http.HttpStatusCode
import io.ktor.http.isSuccess

object LanSyncClient {
  suspend fun fetchManifest(baseUrl: String, token: String): LanSyncManifest {
    val client = createHttpClient()
    try {
      val response = client.get("$baseUrl$LAN_SYNC_HTTP_PATH") {
        parameter("token", token)
      }
      ensureSuccess(response.status)
      return response.body()
    } finally {
      client.close()
    }
  }

  suspend fun fetchPayload(baseUrl: String, token: String): LanSyncPayload {
    val client = createHttpClient()
    try {
      val response = client.get("$baseUrl$LAN_SYNC_PAYLOAD_PATH") {
        parameter("token", token)
      }
      ensureSuccess(response.status)
      return response.body()
    } finally {
      client.close()
    }
  }

  /**
   * 把 HTTP 状态码翻译成用户能看懂的话。
   * 旧实现直接 `body()`，401 时抛的是 JSON 反序列化异常（"Unexpected JSON token"），
   * 用户完全看不出是配对码不对还是网络不通。
   */
  private fun ensureSuccess(status: HttpStatusCode) {
    when {
      status.isSuccess() -> Unit
      status == HttpStatusCode.Unauthorized -> error("配对码不正确，或共享端已重新开始共享（配对码每次都会变）。")
      status == HttpStatusCode.Forbidden -> error("共享端拒绝了本次请求：请确认两台设备在同一局域网。")
      else -> error("导入失败（HTTP ${status.value}）。")
    }
  }
}

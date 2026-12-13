package dtv.mobile.sync

import androidx.compose.runtime.Composable

interface LanSyncController {
  // 3 秒窗口：mDNS 解析是串行的（NsdManager 不允许并发 resolve），
  // 1.2 秒的旧窗口在同一网段有两台以上设备时经常还没解析完就结束了。
  suspend fun discoverPeers(timeoutMs: Long = 3000): List<LanSyncDiscoveredPeer>
  suspend fun startServer(payload: LanSyncPayload): LanSyncServerInfo
  suspend fun stopServer()
  suspend fun serverStatus(): LanSyncServerInfo?
}

@Composable
expect fun rememberLanSyncController(): LanSyncController


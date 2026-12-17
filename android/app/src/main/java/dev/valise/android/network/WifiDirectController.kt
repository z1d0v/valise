package dev.valise.android.network

import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.wifi.WpsInfo
import android.net.wifi.p2p.WifiP2pConfig
import android.net.wifi.p2p.WifiP2pDevice
import android.net.wifi.p2p.WifiP2pManager
import android.os.Build
import android.os.Looper
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

data class WifiDirectPeerUi(
    val name: String,
    val macAddress: String,
    val status: String
)

data class WifiDirectUiState(
    val supported: Boolean = true,
    val statusText: String = "Tap Discover to find your Omarchy PC nearby",
    val connected: Boolean = false,
    val groupOwnerIp: String? = null,
    val isGroupOwner: Boolean = false,
    val peers: List<WifiDirectPeerUi> = emptyList()
)

class WifiDirectController(private val context: Context) {
    private val manager: WifiP2pManager? =
        context.getSystemService(Context.WIFI_P2P_SERVICE) as? WifiP2pManager
    private var channel: WifiP2pManager.Channel? = null
    private var registered = false

    private val _state = MutableStateFlow(
        WifiDirectUiState(supported = manager != null)
    )
    val state: StateFlow<WifiDirectUiState> = _state.asStateFlow()

    private val receiver = object : BroadcastReceiver() {
        @SuppressLint("MissingPermission")
        override fun onReceive(ctx: Context, intent: Intent) {
            val mgr = manager ?: return
            val ch = channel ?: return
            when (intent.action) {
                WifiP2pManager.WIFI_P2P_PEERS_CHANGED_ACTION -> {
                    mgr.requestPeers(ch) { peerList ->
                        val list = peerList.deviceList.map { d ->
                            WifiDirectPeerUi(
                                name = d.deviceName.ifBlank { d.deviceAddress },
                                macAddress = d.deviceAddress,
                                status = statusLabel(d.status)
                            )
                        }
                        _state.value = _state.value.copy(
                            peers = list,
                            statusText = if (list.isEmpty()) "Searching for Wi-Fi Direct devices..." else "${list.size} nearby Wi-Fi Direct device(s)"
                        )
                    }
                }
                WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION -> {
                    mgr.requestConnectionInfo(ch) { info ->
                        if (info != null && info.groupFormed) {
                            val ip = info.groupOwnerAddress?.hostAddress ?: "192.168.49.1"
                            _state.value = _state.value.copy(
                                connected = true,
                                isGroupOwner = info.isGroupOwner,
                                groupOwnerIp = ip,
                                statusText = "Wi-Fi Direct connected! Peer endpoint: $ip:47747"
                            )
                        } else {
                            _state.value = _state.value.copy(
                                connected = false,
                                groupOwnerIp = null,
                                statusText = "Wi-Fi Direct idle"
                            )
                        }
                    }
                }
            }
        }
    }

    fun register() {
        val mgr = manager ?: return
        if (registered) return
        channel = mgr.initialize(context, Looper.getMainLooper(), null)
        val filter = IntentFilter().apply {
            addAction(WifiP2pManager.WIFI_P2P_STATE_CHANGED_ACTION)
            addAction(WifiP2pManager.WIFI_P2P_PEERS_CHANGED_ACTION)
            addAction(WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION)
            addAction(WifiP2pManager.WIFI_P2P_THIS_DEVICE_CHANGED_ACTION)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            context.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("DEPRECATION")
            context.registerReceiver(receiver, filter)
        }
        registered = true
    }

    fun unregister() {
        if (registered) {
            try {
                context.unregisterReceiver(receiver)
            } catch (_: Exception) {
            }
            registered = false
        }
    }

    @SuppressLint("MissingPermission")
    fun discoverPeers() {
        val mgr = manager ?: return
        val ch = channel ?: return
        _state.value = _state.value.copy(statusText = "Scanning Wi-Fi Direct peers...")
        mgr.discoverPeers(ch, object : WifiP2pManager.ActionListener {
            override fun onSuccess() {
                _state.value = _state.value.copy(statusText = "Wi-Fi Direct scan active — start Wi-Fi Direct on PC")
            }

            override fun onFailure(reason: Int) {
                _state.value = _state.value.copy(
                    statusText = "Wi-Fi Direct scan failed (code $reason). Ensure Wi-Fi & Nearby Devices permission are enabled."
                )
            }
        })
    }

    @SuppressLint("MissingPermission")
    fun connectToPeer(macAddress: String) {
        val mgr = manager ?: return
        val ch = channel ?: return
        val config = WifiP2pConfig().apply {
            deviceAddress = macAddress
            wps.setup = WpsInfo.PBC
        }
        _state.value = _state.value.copy(statusText = "Connecting to $macAddress via WPS PBC...")
        mgr.connect(ch, config, object : WifiP2pManager.ActionListener {
            override fun onSuccess() {
                _state.value = _state.value.copy(statusText = "Negotiating Wi-Fi Direct group...")
            }

            override fun onFailure(reason: Int) {
                _state.value = _state.value.copy(statusText = "Wi-Fi Direct connect failed (code $reason)")
            }
        })
    }

    private fun statusLabel(status: Int): String = when (status) {
        WifiP2pDevice.CONNECTED -> "Connected"
        WifiP2pDevice.INVITED -> "Invited"
        WifiP2pDevice.AVAILABLE -> "Available"
        WifiP2pDevice.FAILED -> "Failed"
        else -> "Unavailable"
    }
}

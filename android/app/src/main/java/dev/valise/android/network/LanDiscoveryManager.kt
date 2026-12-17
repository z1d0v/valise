package dev.valise.android.network

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import dev.valise.android.crypto.DEFAULT_SYNC_PORT
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

data class DiscoveredLanPeer(
    val serviceName: String,
    val deviceId: String,
    val deviceName: String,
    val host: String,
    val port: Int,
    val viaWifiDirect: Boolean
)

class LanDiscoveryManager(
    private val context: Context,
    private val ownDeviceId: String
) {
    companion object {
        const val SERVICE_TYPE = "_valise._tcp."
    }

    private val nsdManager = context.getSystemService(Context.NSD_SERVICE) as NsdManager
    private val wifiManager = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
    private var multicastLock: WifiManager.MulticastLock? = null
    private var discoveryListener: NsdManager.DiscoveryListener? = null
    private var registrationListener: NsdManager.RegistrationListener? = null

    private val _peers = MutableStateFlow<List<DiscoveredLanPeer>>(emptyList())
    val peers: StateFlow<List<DiscoveredLanPeer>> = _peers.asStateFlow()

    private val peerMap = linkedMapOf<String, DiscoveredLanPeer>()

    fun registerService(deviceName: String, port: Int = DEFAULT_SYNC_PORT) {
        unregisterService()
        val info = NsdServiceInfo().apply {
            serviceName = "valise-${ownDeviceId.take(8)}"
            serviceType = SERVICE_TYPE
            setPort(port)
            setAttribute("id", ownDeviceId)
            setAttribute("name", deviceName)
            setAttribute("v", "1")
        }
        val listener = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(serviceInfo: NsdServiceInfo) {}
            override fun onRegistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {}
            override fun onServiceUnregistered(serviceInfo: NsdServiceInfo) {}
            override fun onUnregistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {}
        }
        registrationListener = listener
        try {
            nsdManager.registerService(info, NsdManager.PROTOCOL_DNS_SD, listener)
        } catch (_: Exception) {
        }
    }

    fun unregisterService() {
        registrationListener?.let {
            try {
                nsdManager.unregisterService(it)
            } catch (_: Exception) {
            }
        }
        registrationListener = null
    }

    fun startDiscovery() {
        stopDiscovery()
        try {
            multicastLock = wifiManager.createMulticastLock("valise-mdns").apply {
                setReferenceCounted(false)
                acquire()
            }
        } catch (_: Exception) {
        }

        val listener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(regType: String) {}

            override fun onServiceFound(serviceInfo: NsdServiceInfo) {
                if (!serviceInfo.serviceType.contains("_valise")) return
                try {
                    @Suppress("DEPRECATION")
                    nsdManager.resolveService(serviceInfo, object : NsdManager.ResolveListener {
                        override fun onResolveFailed(si: NsdServiceInfo, errorCode: Int) {}
                        override fun onServiceResolved(resolved: NsdServiceInfo) {
                            @Suppress("DEPRECATION")
                            val host = resolved.host?.hostAddress ?: return
                            val attrs = resolved.attributes
                            val devId = attrs["id"]?.decodeToString() ?: resolved.serviceName
                            if (devId == ownDeviceId) return
                            val devName = attrs["name"]?.decodeToString() ?: resolved.serviceName
                            val port = if (resolved.port > 0) resolved.port else DEFAULT_SYNC_PORT
                            synchronized(peerMap) {
                                peerMap[devId] = DiscoveredLanPeer(
                                    serviceName = resolved.serviceName,
                                    deviceId = devId,
                                    deviceName = devName,
                                    host = host,
                                    port = port,
                                    viaWifiDirect = host.startsWith("192.168.49.") || host.startsWith("10.42.0.")
                                )
                                _peers.value = peerMap.values.toList()
                            }
                        }
                    })
                } catch (_: Exception) {
                }
            }

            override fun onServiceLost(serviceInfo: NsdServiceInfo) {
                synchronized(peerMap) {
                    peerMap.values.removeAll { it.serviceName == serviceInfo.serviceName }
                    _peers.value = peerMap.values.toList()
                }
            }

            override fun onDiscoveryStopped(serviceType: String) {}
            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
                stopDiscovery()
            }

            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {}
        }

        discoveryListener = listener
        try {
            nsdManager.discoverServices(SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, listener)
        } catch (_: Exception) {
        }
    }

    fun stopDiscovery() {
        discoveryListener?.let {
            try {
                nsdManager.stopServiceDiscovery(it)
            } catch (_: Exception) {
            }
        }
        discoveryListener = null
        multicastLock?.let {
            if (it.isHeld) {
                try {
                    it.release()
                } catch (_: Exception) {
                }
            }
        }
        multicastLock = null
    }
}

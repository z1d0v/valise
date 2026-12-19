package dev.valise.android.network

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import dev.valise.android.sync.FastCdc
import java.net.Inet4Address
import java.net.InetAddress

/**
 * Privacy-preserving Wi-Fi network recognition with ZERO Location/GPS permissions.
 *
 * Uses only `ACCESS_NETWORK_STATE` (`ConnectivityManager.getLinkProperties`) to hash the
 * local Wi-Fi's IPv4 gateway + subnet prefix + DNS servers into an opaque SHA-256 digest.
 * Silent background sync only runs on networks whose fingerprint was previously verified
 * by a successful trusted sync session — guaranteeing zero probe traffic on public/unknown Wi-Fi.
 */
object TrustedWifiGuard {
    private const val PREFS_NAME = "valise_prefs"
    private const val KEY_FINGERPRINTS = "trusted_wifi_fingerprints"
    private const val MAX_STORED_NETWORKS = 8

    internal fun ipv4SubnetCidr(addr: InetAddress, prefixLen: Int): String? {
        val bytes = addr.address
        if (bytes.size != 4 || prefixLen !in 1..32) return null
        val ip = ((bytes[0].toInt() and 0xFF) shl 24) or
            ((bytes[1].toInt() and 0xFF) shl 16) or
            ((bytes[2].toInt() and 0xFF) shl 8) or
            (bytes[3].toInt() and 0xFF)
        val mask = if (prefixLen == 32) -1 else (-1 shl (32 - prefixLen))
        val net = ip and mask
        val a = (net ushr 24) and 0xFF
        val b = (net ushr 16) and 0xFF
        val c = (net ushr 8) and 0xFF
        val d = net and 0xFF
        return "$a.$b.$c.$d/$prefixLen"
    }

    internal fun buildFingerprint(gateway: String?, subnet: String?, dnsList: List<String>): String? {
        if (gateway.isNullOrBlank() && subnet.isNullOrBlank()) return null
        val normalizedDns = dnsList.filter { it.isNotBlank() }.distinct().sorted().joinToString(",")
        val raw = "v1|gw=${gateway.orEmpty()}|sub=${subnet.orEmpty()}|dns=$normalizedDns"
        return FastCdc.sha256Hex(raw.toByteArray(Charsets.UTF_8))
    }

    fun currentWifiFingerprint(context: Context): String? {
        return runCatching {
            val cm = context.applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                ?: return null
            val active = cm.activeNetwork ?: return null
            val caps = cm.getNetworkCapabilities(active) ?: return null
            if (!caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) return null

            val lp = cm.getLinkProperties(active) ?: return null
            val gw = lp.routes
                .firstOrNull { it.isDefaultRoute && it.gateway is Inet4Address }
                ?.gateway?.hostAddress
            val subnet = lp.linkAddresses
                .firstOrNull { it.address is Inet4Address }
                ?.let { ipv4SubnetCidr(it.address, it.prefixLength) }
            val dns = lp.dnsServers
                .filterIsInstance<Inet4Address>()
                .mapNotNull { it.hostAddress }
            buildFingerprint(gw, subnet, dns)
        }.getOrNull()
    }

    fun recordCurrentWifiTrusted(context: Context): Boolean {
        val fp = currentWifiFingerprint(context) ?: return false
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val existing = prefs.getStringSet(KEY_FINGERPRINTS, emptySet())?.toMutableList() ?: mutableListOf()
        if (fp in existing) return true
        existing.add(fp)
        while (existing.size > MAX_STORED_NETWORKS) {
            existing.removeAt(0)
        }
        prefs.edit().putStringSet(KEY_FINGERPRINTS, existing.toSet()).apply()
        return true
    }

    fun isCurrentWifiTrusted(context: Context): Boolean {
        val fp = currentWifiFingerprint(context) ?: return false
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val existing = prefs.getStringSet(KEY_FINGERPRINTS, emptySet()) ?: emptySet()
        return fp in existing
    }

    fun trustedNetworkCount(context: Context): Int {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        return prefs.getStringSet(KEY_FINGERPRINTS, emptySet())?.size ?: 0
    }

    fun clearTrustedNetworks(context: Context) {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit().remove(KEY_FINGERPRINTS).apply()
    }
}

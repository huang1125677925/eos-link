package com.eoslink.app.net

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.wifi.WifiManager
import android.os.Build
import java.net.Inet4Address

/**
 * Helpers for talking to the camera while the phone is joined to the camera's own
 * Wi-Fi hotspot (which has no internet access). On many phones the "active" network is then
 * mobile data, so every lookup here intentionally scans all networks for a Wi-Fi transport.
 */
object WifiUtils {

    private fun wifiNetwork(cm: ConnectivityManager): Network? {
        val active = cm.activeNetwork
        if (active != null) {
            val caps = cm.getNetworkCapabilities(active)
            if (caps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true) return active
        }
        @Suppress("DEPRECATION")
        val all = cm.allNetworks
        return all.firstOrNull {
            cm.getNetworkCapabilities(it)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
        }
    }

    /** Binds this process to the currently associated Wi-Fi network so sockets do not leak to mobile data. */
    fun bindToActiveWifi(context: Context): Boolean {
        val cm = context.getSystemService(ConnectivityManager::class.java) ?: return false
        val network = wifiNetwork(cm) ?: return false
        return try {
            cm.bindProcessToNetwork(network)
        } catch (_: SecurityException) {
            false
        }
    }

    fun unbind(context: Context) {
        try {
            context.getSystemService(ConnectivityManager::class.java)?.bindProcessToNetwork(null)
        } catch (_: Exception) {
            // ignore
        }
    }

    fun isOnWifi(context: Context): Boolean {
        val cm = context.getSystemService(ConnectivityManager::class.java) ?: return false
        return wifiNetwork(cm) != null
    }

    /** Link properties of the associated Wi-Fi network (works even when it has no internet). */
    fun wifiLinkProperties(context: Context): LinkProperties? {
        val cm = context.getSystemService(ConnectivityManager::class.java) ?: return null
        val network = wifiNetwork(cm) ?: return null
        return try {
            cm.getLinkProperties(network)
        } catch (_: Exception) {
            null
        }
    }

    /** IPv4 address the phone holds on the Wi-Fi network (e.g. 192.168.3.138), or null. */
    fun wifiIpAddress(context: Context): String? {
        val lp = wifiLinkProperties(context) ?: return null
        return try {
            lp.linkAddresses
                ?.mapNotNull { it.address as? Inet4Address }
                ?.firstOrNull { !it.isLoopbackAddress }
                ?.hostAddress
        } catch (_: Exception) {
            null
        }
    }

    /** Current Wi-Fi SSID (without quotes), or null when unavailable / not on Wi-Fi. */
    @Suppress("DEPRECATION")
    fun currentSsid(context: Context): String? {
        if (!isOnWifi(context)) return null
        return try {
            val wifi = context.applicationContext.getSystemService(WifiManager::class.java)
            val ssid = wifi?.connectionInfo?.ssid
            when {
                ssid.isNullOrBlank() -> ""
                ssid == "<unknown ssid>" -> ""
                else -> ssid.removeSurrounding("\"")
            }
        } catch (_: SecurityException) {
            ""
        }
    }

    /**
     * Candidate camera addresses derived from the current Wi-Fi link: the DHCP server and the
     * default gateway. Canon cameras in AP mode usually sit at 192.168.1.2, but this lets the
     * app find other subnets automatically.
     */
    @Suppress("DEPRECATION")
    fun localCameraCandidates(context: Context): List<String> {
        val lp = wifiLinkProperties(context) ?: return emptyList()
        val hosts = LinkedHashSet<String>()
        try {
            lp.routes?.forEach { route ->
                if (route.isDefaultRoute) route.gateway?.hostAddress?.let { hosts.add(it) }
            }
        } catch (_: Exception) {
            // ignore
        }
        try {
            val wifi = context.applicationContext.getSystemService(WifiManager::class.java)
            val dhcp = wifi?.dhcpInfo
            if (dhcp != null) {
                val server = intToIp(dhcp.serverAddress)
                if (server != "0.0.0.0") hosts.add(server)
                val gateway = intToIp(dhcp.gateway)
                if (gateway != "0.0.0.0") hosts.add(gateway)
            }
        } catch (_: Exception) {
            // ignore: DHCP info is only a best-effort discovery hint
        }
        return hosts.filter { it.isNotBlank() }
    }

    private fun intToIp(value: Int): String {
        return "${value and 0xff}.${(value shr 8) and 0xff}.${(value shr 16) and 0xff}.${(value shr 24) and 0xff}"
    }

    val isAtLeastQ: Boolean get() = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q
}
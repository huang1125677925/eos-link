package com.eoslink.app.data.ptp

import android.content.Context
import android.net.wifi.WifiManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.URI
import java.net.SocketTimeoutException

/** Canon cameras announce their PTP/IP endpoint over UPnP/SSDP, including on router Wi-Fi. */
object PtpDiscovery {

    data class CameraAnnouncement(val host: String, val descriptionUrl: String?, val raw: String)

    suspend fun discover(context: Context, timeoutMs: Int = 4000): List<CameraAnnouncement> =
        withContext(Dispatchers.IO) {
            val wifi = context.applicationContext.getSystemService(WifiManager::class.java)
            val lock = runCatching {
                wifi?.createMulticastLock("eos-link-ssdp")?.apply {
                    setReferenceCounted(true)
                    acquire()
                }
            }.getOrNull()
            try {
                val found = LinkedHashMap<String, CameraAnnouncement>()
                DatagramSocket(null).use { socket ->
                    socket.reuseAddress = true
                    socket.bind(null)
                    socket.soTimeout = 500
                    val query = (
                        "M-SEARCH * HTTP/1.1\r\n" +
                            "HOST: 239.255.255.250:1900\r\n" +
                            "MAN: \"ssdp:discover\"\r\n" +
                            "MX: 2\r\n" +
                            "ST: ssdp:all\r\n\r\n"
                        ).toByteArray(Charsets.US_ASCII)
                    val target = InetAddress.getByName("239.255.255.250")
                    repeat(2) {
                        runCatching { socket.send(DatagramPacket(query, query.size, target, 1900)) }
                        Thread.sleep(150)
                    }
                    val deadline = System.currentTimeMillis() + timeoutMs
                    val buffer = ByteArray(8192)
                    while (System.currentTimeMillis() < deadline) {
                        try {
                            val packet = DatagramPacket(buffer, buffer.size)
                            socket.receive(packet)
                            val text = String(packet.data, 0, packet.length, Charsets.UTF_8)
                            val location = text.lineSequence()
                                .firstOrNull { it.startsWith("LOCATION:", true) }
                                ?.substringAfter(':')?.trim()
                            val host = runCatching { location?.let { URI(it).host } }.getOrNull()
                                ?.takeIf { it.isNotBlank() } ?: packet.address.hostAddress
                            val isCanon = text.contains("canon", true) ||
                                text.contains("ICPO-WFTEOS", true) ||
                                location?.contains("CameraDevDesc", true) == true
                            if (isCanon && !host.isNullOrBlank()) {
                                found[host] = CameraAnnouncement(host, location, text)
                            }
                        } catch (_: SocketTimeoutException) {
                            // continue listening until deadline
                        }
                    }
                }
                found.values.toList()
            } finally {
                runCatching { if (lock?.isHeld == true) lock.release() }
            }
        }
}

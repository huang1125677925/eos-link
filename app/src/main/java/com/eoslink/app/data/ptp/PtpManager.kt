package com.eoslink.app.data.ptp

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.collection.LruCache
import com.eoslink.app.data.ContentItem
import com.eoslink.app.data.MediaKind
import com.eoslink.app.data.MediaSaver
import com.eoslink.app.net.WifiUtils
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.net.InetSocketAddress
import java.net.Socket

enum class PtpPhase { IDLE, CONNECTING, CONNECTED, ERROR }

data class PtpConnectionState(
    val phase: PtpPhase = PtpPhase.IDLE,
    val host: String = "",
    val model: String = "",
    val message: String = "",
)

enum class PtpDownloadStatus { QUEUED, DOWNLOADING, DONE, FAILED }

data class PtpDownloadState(
    val handle: Long,
    val name: String,
    val status: PtpDownloadStatus,
    val done: Long = 0,
    val total: Long = 0,
    val error: String? = null,
)

/**
 * Process-wide holder for the active PTP/IP connection, media list, thumbnails and the
 * sequential download queue. The PTP command channel allows one transaction at a time,
 * so downloads are serialized.
 */
object PtpManager {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val _connection = MutableStateFlow(PtpConnectionState())
    val connection: StateFlow<PtpConnectionState> = _connection

    private val _stage = MutableStateFlow("")
    val stage: StateFlow<String> = _stage

    private val _items = MutableStateFlow<List<PtpMedia>>(emptyList())
    val items: StateFlow<List<PtpMedia>> = _items

    private val _loading = MutableStateFlow(false)
    val loading: StateFlow<Boolean> = _loading

    private val _downloads = MutableStateFlow<Map<Long, PtpDownloadState>>(emptyMap())
    val downloads: StateFlow<Map<Long, PtpDownloadState>> = _downloads

    private val thumbnailCache = object : LruCache<Long, Bitmap>((Runtime.getRuntime().maxMemory() / 16).toInt()) {
        override fun sizeOf(key: Long, value: Bitmap): Int = value.byteCount
    }

    @Volatile
    private var client: PtpIpClient? = null
    @Volatile
    private var appContext: Context? = null

    fun isConnected(): Boolean = _connection.value.phase == PtpPhase.CONNECTED

    /** Human readable reason for a failed TCP connect, based on the phone's current Wi-Fi address. */
    private fun friendlyConnectError(e: Exception, host: String, context: Context): String {
        val raw = e.message ?: ""
        val phoneIp = WifiUtils.wifiIpAddress(context)
        return when {
            raw.contains("EHOSTUNREACH", true) || raw.contains("ENETUNREACH", true) ||
                raw.contains("No route to host", true) || raw.contains("Network is unreachable", true) -> {
                val phone = phoneIp ?: "未连接 Wi-Fi"
                "连接不到 $host：手机当前 Wi-Fi 地址是 $phone，和相机不在同一个网络。\n\n" +
                    "如果相机发的是自己的 Wi-Fi 热点（EOS M3 相机屏幕会显示热点名和密码）：请先在手机系统的 Wi-Fi 设置里连接相机热点（提示无互联网时选「保持连接」），再回来点「自动搜索局域网相机」。\n\n" +
                    "如果相机连的是路由器：请确认相机与手机连的是同一个路由器，并在相机 Wi-Fi 设置里查看相机拿到的 IP。"
            }
            raw.contains("timeout", true) || raw.contains("timed out", true) -> {
                "连接 $host 超时（当前步骤：${_stage.value}）。EOS M3 请改选 Wi-Fi 功能里的「遥控（EOS Utility）」并进入配对/等待画面，不要使用「连接智能手机」；首次连接时请在相机上确认新设备。若相机曾拒绝连接，请删除该连接设置后重新配对。"
            }
            else -> raw.ifBlank { "PTP/IP 连接失败" }
        }
    }

    private fun pairedGuid(context: Context): ByteArray {
        val prefs = context.getSharedPreferences("eos_link_prefs", Context.MODE_PRIVATE)
        val saved = prefs.getString("ptp_guid", null)
        if (saved != null) {
            runCatching { android.util.Base64.decode(saved, android.util.Base64.DEFAULT) }
                .getOrNull()?.takeIf { it.size == 16 }?.let { return it }
        }
        val guid = ByteArray(16).also { java.security.SecureRandom().nextBytes(it) }
        prefs.edit().putString("ptp_guid", android.util.Base64.encodeToString(guid, android.util.Base64.NO_WRAP)).apply()
        return guid
    }

    suspend fun connect(context: Context, host: String, port: Int = PtpIpClient.DEFAULT_PORT) {
        disconnectInternal(context)
        val ctx = context.applicationContext
        appContext = ctx
        _connection.value = PtpConnectionState(PtpPhase.CONNECTING, host = host)
        withContext(Dispatchers.IO) {
            runCatching { WifiUtils.bindToActiveWifi(ctx) }
            val c = PtpIpClient(host, port, persistentGuid = pairedGuid(ctx)) { _stage.value = it }
            try {
                c.connect()
                val info = runCatching { c.getDeviceInfo() }.getOrNull()
                client = c
                _stage.value = "连接成功，正在读取相机照片"
                _connection.value = PtpConnectionState(
                    phase = PtpPhase.CONNECTED,
                    host = host,
                    model = info?.model?.takeIf { it.isNotBlank() } ?: "Canon 相机",
                )
            } catch (e: Exception) {
                runCatching { c.close() }
                val friendly = friendlyConnectError(e, host, ctx)
                _connection.value = PtpConnectionState(
                    phase = PtpPhase.ERROR,
                    host = host,
                    message = friendly,
                )
                throw PtpException(friendly, cause = e)
            }
        }
    }

    fun disconnect() {
        disconnectInternal(appContext)
        _connection.value = PtpConnectionState()
        _items.value = emptyList()
        _downloads.value = emptyMap()
        thumbnailCache.evictAll()
    }

    private fun disconnectInternal(context: Context? = null) {
        client?.let { runCatching { it.close() } }
        client = null
        context?.let { runCatching { WifiUtils.unbind(it) } }
    }

    /** Enumerates all photo/video objects across all storages via GetObjectHandles. */
    suspend fun loadMedia(): List<PtpMedia> = withContext(Dispatchers.IO) {
        val c = client ?: throw PtpException("相机未连接")
        _loading.value = true
        try {
            val handles = c.getObjectHandles()
            val media = ArrayList<PtpMedia>(handles.size)
            // Newest shot first: handles are monotonic per Canon cameras, but fall back to name.
            for (handle in handles) {
                val info = runCatching { c.getObjectInfo(handle) }.getOrNull() ?: continue
                if (info.mediaKind == MediaKind.PHOTO || info.mediaKind == MediaKind.VIDEO) {
                    media.add(info)
                }
            }
            media.sortWith(compareByDescending<PtpMedia> { it.filename }.thenByDescending { it.handle })
            _items.value = media
            media
        } finally {
            _loading.value = false
        }
    }

    fun cachedThumbnail(handle: Long): Bitmap? = thumbnailCache.get(handle)

    suspend fun loadThumbnail(handle: Long): Bitmap? = withContext(Dispatchers.IO) {
        thumbnailCache.get(handle)?.let { return@withContext it }
        val c = client ?: return@withContext null
        val bytes = runCatching { c.getThumbnail(handle) }.getOrNull() ?: return@withContext null
        val bmp = decodeSampled(bytes, 360) ?: return@withContext null
        thumbnailCache.put(handle, bmp)
        bmp
    }

    private fun decodeSampled(bytes: ByteArray, target: Int): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        var sample = 1
        val maxDim = maxOf(bounds.outWidth, bounds.outHeight)
        while (maxDim / sample > target * 2) sample *= 2
        val opts = BitmapFactory.Options().apply { inSampleSize = sample }
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
    }

    fun enqueueDownloads(context: Context, items: List<PtpMedia>) {
        if (items.isEmpty()) return
        val appContext = context.applicationContext
        _downloads.update { map ->
            val mutable = map.toMutableMap()
            items.forEach {
                if (mutable[it.handle]?.status != PtpDownloadStatus.DOWNLOADING &&
                    mutable[it.handle]?.status != PtpDownloadStatus.QUEUED
                ) {
                    mutable[it.handle] = PtpDownloadState(it.handle, it.filename, PtpDownloadStatus.QUEUED, total = it.size)
                }
            }
            mutable
        }
        scope.launch {
            items.forEach { downloadOne(appContext, it) }
        }
    }

    private suspend fun downloadOne(context: Context, item: PtpMedia) {
        val c = client
        if (c == null) {
            markFailed(item.handle, item.filename, "连接已断开")
            return
        }
        _downloads.update {
            it + (item.handle to PtpDownloadState(
                item.handle, item.filename, PtpDownloadStatus.DOWNLOADING, total = item.size,
            ))
        }
        var sink: MediaSaver.Sink? = null
        try {
            withContext(Dispatchers.IO) {
                val content = ContentItem(
                    name = item.filename,
                    locator = "ptp:${item.handle}",
                    mediaKind = item.mediaKind,
                )
                val created = MediaSaver.createSink(context, content)
                sink = created
                c.downloadObject(item.handle, created.output) { done, total ->
                    _downloads.update { m ->
                        val cur = m[item.handle]
                        if (cur != null && cur.status == PtpDownloadStatus.DOWNLOADING) {
                            m + (item.handle to cur.copy(done = done, total = if (total > 0) total else item.size))
                        } else m
                    }
                }
                created.finish()
            }
            _downloads.update {
                it + (item.handle to PtpDownloadState(
                    item.handle, item.filename, PtpDownloadStatus.DONE,
                    done = item.size, total = item.size,
                ))
            }
        } catch (e: Exception) {
            sink?.abort()
            markFailed(item.handle, item.filename, e.message ?: "下载失败")
        }
    }

    private fun markFailed(handle: Long, name: String, message: String) {
        _downloads.update {
            it + (handle to PtpDownloadState(handle, name, PtpDownloadStatus.FAILED, error = message))
        }
    }

    /** TCP-connect scan of the /24 subnet derived from the current gateway/DHCP address. */
    suspend fun scanNetwork(context: Context, port: Int = PtpIpClient.DEFAULT_PORT): String? =
        withContext(Dispatchers.IO) {
            val ctx = context.applicationContext
            runCatching { WifiUtils.bindToActiveWifi(ctx) }
            _stage.value = "正在通过 UPnP 搜索相机"
            val announced = PtpDiscovery.discover(ctx)
            announced.firstOrNull()?.host?.let {
                _stage.value = "通过 UPnP 发现相机 $it"
                return@withContext it
            }
            _stage.value = "UPnP 未发现相机，正在扫描当前 Wi-Fi 网段"
            val seeds = WifiUtils.localCameraCandidates(ctx)
            val phoneIp = WifiUtils.wifiIpAddress(ctx)
            val prefixes = (seeds + listOfNotNull(phoneIp)).mapNotNull { ip ->
                val parts = ip.split(".")
                if (parts.size == 4) "${parts[0]}.${parts[1]}.${parts[2]}." else null
            }.distinct()
            val targets = LinkedHashSet<String>()
            // Common Canon PTP/IP camera addresses first, then the phone's own subnet.
            listOf("192.168.1.1", "192.168.1.2", "192.168.0.1", "192.168.0.2").forEach { targets.add(it) }
            prefixes.forEach { p -> for (i in 1..254) targets.add("$p$i") }
            targets.addAll(seeds)

            val candidates = targets.toList()
            val chunk = 48
            for (start in candidates.indices step chunk) {
                val found = java.util.concurrent.atomic.AtomicReference<String?>(null)
                val jobs = (start until minOf(start + chunk, candidates.size)).map { idx ->
                    val ip = candidates[idx]
                    launch {
                        if (probe(ip, port)) found.compareAndSet(null, ip)
                    }
                }
                jobs.forEach { it.join() }
                found.get()?.let { return@withContext it }
            }
            null
        }

    private fun probe(host: String, port: Int): Boolean = try {
        Socket().use { s ->
            s.connect(InetSocketAddress(host, port), 450)
            true
        }
    } catch (_: Exception) {
        false
    }
}

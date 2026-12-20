package com.eoslink.app.data

import android.content.Context
import android.content.SharedPreferences
import com.eoslink.app.net.WifiUtils
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/**
 * Owns the camera session, persisted connection settings and the download queue.
 * One instance lives in [com.eoslink.app.EosLinkApp].
 */
class CameraRepository(private val context: Context) {

    private val prefs: SharedPreferences =
        context.getSharedPreferences("eos_link_prefs", Context.MODE_PRIVATE)

    private val _connection = MutableStateFlow(ConnectionState())
    val connection: StateFlow<ConnectionState> = _connection.asStateFlow()

    private val _downloads = MutableStateFlow<Map<String, DownloadState>>(emptyMap())
    val downloads: StateFlow<Map<String, DownloadState>> = _downloads.asStateFlow()

    @Volatile
    var client: CcapiClient? = null
        private set

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val downloadJobs = ConcurrentHashMap<String, Job>()
    private val downloadSemaphore = Semaphore(2)

    // ----- persisted form values -------------------------------------------------------------

    val savedHost: String get() = prefs.getString(KEY_HOST, DEFAULT_HOST) ?: DEFAULT_HOST
    val savedPort: Int get() = prefs.getInt(KEY_PORT, DEFAULT_PORT)
    val savedUseHttps: Boolean get() = prefs.getBoolean(KEY_HTTPS, false)
    val savedUsername: String get() = prefs.getString(KEY_USERNAME, "") ?: ""
    val savedPassword: String get() = prefs.getString(KEY_PASSWORD, "") ?: ""
    val savedAutoDetect: Boolean get() = prefs.getBoolean(KEY_AUTODETECT, true)

    private fun persist(form: ConnectionForm, origin: String) {
        val url = origin.toHttpUrlOrNull()
        prefs.edit()
            .putString(KEY_HOST, url?.host ?: form.host.trim())
            .putInt(KEY_PORT, url?.port ?: form.port)
            .putBoolean(KEY_HTTPS, url?.isHttps ?: form.useHttps)
            .putString(KEY_USERNAME, form.username)
            .putString(KEY_PASSWORD, form.password)
            .putBoolean(KEY_AUTODETECT, form.autoDetect)
            .apply()
    }

    // ----- connecting -------------------------------------------------------------------------

    /**
     * Connects to the camera. When [ConnectionForm.autoDetect] is on, the typed host is tried
     * first and then local DHCP/gateway candidates (plus 192.168.1.2) are probed.
     */
    suspend fun connect(form: ConnectionForm): ConnectionState {
        _connection.update { it.copy(connecting = true, connectingHint = "正在绑定 Wi-Fi 网络…") }
        WifiUtils.bindToActiveWifi(context)
        val origins = candidateOrigins(form)
        var lastError: CcapiException? = null
        try {
            for ((index, origin) in origins.withIndex()) {
                _connection.update {
                    it.copy(connecting = true, connectingHint = "正在探测相机（${index + 1}/${origins.size}）：$origin")
                }
                try {
                    return connectTo(origin, form)
                } catch (e: CcapiException) {
                    lastError = e
                    if (e.kind == CcapiException.Kind.UNAUTHORIZED) break
                }
            }
        } catch (e: CancellationException) {
            _connection.update { it.copy(connecting = false, connectingHint = "") }
            throw e
        }
        _connection.update { it.copy(connecting = false, connectingHint = "") }
        throw lastError ?: CcapiException(CcapiException.Kind.NOT_REACHABLE, "没有可尝试的相机地址")
    }

    fun candidateOrigins(form: ConnectionForm): List<String> {
        val hosts = LinkedHashSet<String>()
        if (form.host.isNotBlank()) hosts.add(form.host.trim())
        if (form.autoDetect) {
            hosts.addAll(WifiUtils.localCameraCandidates(context))
            hosts.add(DEFAULT_HOST)
        }
        val origins = ArrayList<String>()
        for (host in hosts) origins.add(buildOrigin(form.useHttps, host, form.port))
        if (form.autoDetect) {
            // Also try the other well-known CCAPI scheme/port pair (HTTP 8080 vs HTTPS 443).
            val altHttps = !form.useHttps
            val altPort = if (form.useHttps) DEFAULT_PORT else 443
            for (host in hosts) origins.add(buildOrigin(altHttps, host, altPort))
        }
        return origins.distinct()
    }

    private fun buildOrigin(https: Boolean, host: String, port: Int): String {
        val trimmedHost = host.trim().removePrefix("http://").removePrefix("https://").substringBefore('/')
        val scheme = if (https) "https" else "http"
        return "$scheme://$trimmedHost:$port"
    }

    private suspend fun connectTo(origin: String, form: ConnectionForm): ConnectionState {
        val candidate = CcapiClient(
            baseUrl = origin,
            username = form.username.trim(),
            password = form.password,
            connectTimeoutMs = 3_000,
            readTimeoutMs = 10_000,
        )
        try {
            val apiVersion = candidate.discover()
            val device = candidate.getDeviceInformation()
            val storages = tryOrNull { candidate.getStorages() } ?: emptyList()
            val battery = tryOrNull { candidate.getBattery() }
            val old = client
            client = candidate
            old?.close()
            val state = ConnectionState(
                connected = true,
                connecting = false,
                device = device,
                storages = storages,
                battery = battery,
                apiVersion = apiVersion,
                supportsLiveView = candidate.supports("shooting/liveview") && candidate.supports("shooting/liveview/flip"),
                supportsShutter = candidate.supports("shooting/control/shutterbutton"),
                baseUrl = candidate.origin,
            )
            _connection.value = state
            persist(form, candidate.origin)
            return state
        } catch (e: Throwable) {
            candidate.close()
            if (e is CcapiException) throw e
            if (e is CancellationException) throw e
            throw CcapiException(CcapiException.Kind.UNKNOWN, e.message ?: "连接失败", cause = e)
        }
    }

    suspend fun refreshStatus(): ConnectionState {
        val c = client ?: return _connection.value
        val storages = tryOrNull { c.getStorages() }
        val battery = tryOrNull { c.getBattery() }
        _connection.update { state ->
            state.copy(
                storages = storages ?: state.storages,
                battery = battery ?: state.battery,
            )
        }
        return _connection.value
    }

    /** Stops live view in the background, safe to call when the UI is going away. */
    fun stopLiveViewAsync() {
        val c = client ?: return
        scope.launch { c.stopLiveView() }
    }

    fun disconnect() {
        downloadJobs.values.forEach { it.cancel() }
        downloadJobs.clear()
        _downloads.value = emptyMap()
        client?.close()
        client = null
        WifiUtils.unbind(context)
        _connection.value = ConnectionState()
    }

    // ----- downloads ---------------------------------------------------------------------------

    /** Starts downloading every item that is not already downloading or downloaded. */
    fun enqueueDownloads(items: List<ContentItem>) {
        if (client == null) return
        for (item in items) {
            val current = _downloads.value[item.locator]
            if (current is DownloadState.Queued || current is DownloadState.Downloading || current is DownloadState.Done) {
                continue
            }
            publishDownload(item.locator, DownloadState.Queued, force = true)
            val job = scope.launch {
                downloadSemaphore.withPermit { performDownload(item) }
            }
            downloadJobs[item.locator] = job
            job.invokeOnCompletion { downloadJobs.remove(item.locator, job) }
        }
    }

    private suspend fun performDownload(item: ContentItem) {
        val c = client
        if (c == null) {
            publishDownload(item.locator, DownloadState.Failed("尚未连接相机"), force = true)
            return
        }
        if (!MediaSaver.hasPermission(context)) {
            publishDownload(item.locator, DownloadState.Failed("没有存储权限，无法保存到相册"), force = true)
            return
        }
        var sink: MediaSaver.Sink? = null
        try {
            sink = MediaSaver.createSink(context, item)
            publishDownload(
                item.locator,
                DownloadState.Downloading(0f, 0L, 0L),
                force = true,
            )
            c.downloadTo(item, sink.output) { done, total ->
                val progress = if (total > 0) (done.toFloat() / total).coerceIn(0f, 1f) else 0f
                publishDownload(
                    item.locator,
                    DownloadState.Downloading(progress, done, total),
                    force = total in 1..(done + 64 * 1024),
                )
            }
            sink.finish()
            publishDownload(item.locator, DownloadState.Done(sink.location), force = true)
        } catch (e: CancellationException) {
            runCatching { sink?.abort() }
            publishDownload(item.locator, DownloadState.Queued, force = true)
            throw e
        } catch (e: Exception) {
            runCatching { sink?.abort() }
            val message = when (e) {
                is CcapiException -> e.userMessage
                else -> e.message ?: "下载失败"
            }
            publishDownload(item.locator, DownloadState.Failed(message), force = true)
        }
    }

    private fun publishDownload(locator: String, state: DownloadState, force: Boolean) {
        val old = _downloads.value[locator]
        if (!force && old is DownloadState.Downloading && state is DownloadState.Downloading) {
            if (state.totalBytes > 0 && state.progress - old.progress < 0.01f && state.doneBytes != state.totalBytes) {
                return
            }
        }
        if (old == state) return
        _downloads.update { it + (locator to state) }
    }

    fun clearFinishedDownloads() {
        _downloads.update { map -> map.filterValues { it !is DownloadState.Done } }
    }

    // ----- helpers -----------------------------------------------------------------------------

    private suspend fun <T> tryOrNull(block: suspend () -> T): T? {
        return try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
    }

    companion object {
        const val DEFAULT_HOST = "192.168.1.2"
        const val DEFAULT_PORT = 8080

        private const val KEY_HOST = "host"
        private const val KEY_PORT = "port"
        private const val KEY_HTTPS = "https"
        private const val KEY_USERNAME = "username"
        private const val KEY_PASSWORD = "password"
        private const val KEY_AUTODETECT = "autodetect"
    }
}
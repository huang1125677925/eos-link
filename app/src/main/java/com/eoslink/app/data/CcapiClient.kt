package com.eoslink.app.data

import java.io.IOException
import java.io.OutputStream
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.ConnectionPool
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

class CcapiException(
    val kind: Kind,
    message: String,
    val httpCode: Int? = null,
    cause: Throwable? = null,
) : Exception(message, cause) {

    enum class Kind {
        NOT_REACHABLE, TIMEOUT, UNAUTHORIZED, FORBIDDEN, NOT_FOUND, NOT_ACTIVATED,
        BUSY, BAD_REQUEST, SERVER, PARSE, CANCELLED, UNKNOWN
    }

    val userMessage: String
        get() = when (kind) {
            Kind.NOT_REACHABLE -> "无法连接相机。请确认手机已连接相机的 Wi-Fi，相机已开启 CCAPI 并显示访问地址，然后重试。"
            Kind.TIMEOUT -> "连接相机超时。请确认相机仍处于 CCAPI 连接待机画面，且没有其他设备占用连接。"
            Kind.UNAUTHORIZED -> "相机要求身份验证（401）。请核对相机 CCAPI 设置里的用户名和密码；如果相机未设置密码，请把账号密码留空。"
            Kind.FORBIDDEN -> "相机拒绝了访问（403）。相机同一时间只允许一个客户端连接，请先关闭其他正在连接相机的 App（包括佳能 Camera Connect）再重试。"
            Kind.NOT_FOUND -> "相机没有提供这个接口（404）。请确认机型支持 Canon CCAPI（如 EOS M50 Mark II / M6 Mark II / M200 / R 系列），并在相机菜单里启用「Camera Control API (CCAPI)」。"
            Kind.NOT_ACTIVATED -> "这台相机没有开放该功能。"
            Kind.BUSY -> "相机暂时无法响应（503）。请查看相机屏幕是否有需要确认的提示，或等待几秒后重试。"
            Kind.BAD_REQUEST -> "相机不接受这个请求（400）。"
            Kind.SERVER -> "相机返回了错误（HTTP ${httpCode ?: "?"}）。"
            Kind.PARSE -> "相机返回了无法解析的数据，请确认连接的是佳能 CCAPI 服务。"
            Kind.CANCELLED -> "操作已取消。"
            Kind.UNKNOWN -> message ?: "发生未知错误。"
        }
}

/**
 * A small, dependency-light client for Canon's Camera Control API (CCAPI).
 *
 * CCAPI is a REST/JSON API served by the camera itself over Wi-Fi, usually at
 * `http://192.168.1.2:8080/ccapi/...`. Endpoints are advertised by the camera via
 * discovery, and each endpoint may live under a different `verNNN` prefix, so the
 * client never hard-codes a version for a call.
 */
class CcapiClient(
    baseUrl: String,
    private val username: String = "",
    private val password: String = "",
    connectTimeoutMs: Long = 5_000,
    readTimeoutMs: Long = 15_000,
) {
    val origin: String = normalizeBaseUrl(baseUrl)

    private val versionBySuffix = mutableMapOf<String, String>()
    private val allVersionsBySuffix = mutableMapOf<String, MutableList<String>>()

    var latestApiVersion: String = "ver100"
        private set

    private val connectionPool = ConnectionPool()

    private val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(connectTimeoutMs, TimeUnit.MILLISECONDS)
        .readTimeout(readTimeoutMs, TimeUnit.MILLISECONDS)
        .writeTimeout(readTimeoutMs, TimeUnit.MILLISECONDS)
        .retryOnConnectionFailure(true)
        .connectionPool(connectionPool)
        .apply {
            if (username.isNotEmpty()) authenticator(CameraAuthenticator(username, password))
            if (origin.startsWith("https://", ignoreCase = true)) {
                // Camera Wi-Fi hotspots use self-signed certificates, so we pin to none and
                // trust the camera on the local link. Traffic never leaves the camera's AP.
                val trustAll = object : X509TrustManager {
                    override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit
                    override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit
                    override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
                }
                val sslContext = SSLContext.getInstance("TLS")
                sslContext.init(null, arrayOf<TrustManager>(trustAll), SecureRandom())
                val factory: SSLSocketFactory = sslContext.socketFactory
                sslSocketFactory(factory, trustAll)
                hostnameVerifier { _, _ -> true }
            }
        }
        .build()

    fun close() {
        client.dispatcher.cancelAll()
        connectionPool.evictAll()
    }

    // ---------------------------------------------------------------------------------------------
    // Discovery & capability helpers
    // ---------------------------------------------------------------------------------------------

    /** Whether the camera advertised an endpoint suffix such as `shooting/liveview`. */
    fun supports(suffix: String): Boolean = versionBySuffix.containsKey(normalizeSuffix(suffix))

    /** Loads the supported API map from the camera and returns the highest API version. */
    suspend fun discover(): String {
        val apis: JSONObject = try {
            getJson("ccapi/ver100/topurlfordev")
        } catch (e: CcapiException) {
            if (e.httpCode == 400 || e.httpCode == 404 || e.httpCode == 405 || e.httpCode == 501) {
                getJson("ccapi/")
            } else {
                throw e
            }
        }
        loadApis(apis)
        return latestApiVersion
    }

    private fun loadApis(apis: JSONObject) {
        versionBySuffix.clear()
        allVersionsBySuffix.clear()
        val versions = apis.keys().asSequence()
            .filter { Regex("^ver\\d+$").matches(it) }
            .sortedBy { it.removePrefix("ver").toIntOrNull() ?: 0 }
            .toList()
        if (versions.isEmpty()) {
            throw CcapiException(CcapiException.Kind.NOT_FOUND, "相机未提供任何 CCAPI 版本")
        }
        latestApiVersion = versions.last()
        for (version in versions) {
            val endpoints = apis.optJSONArray(version) ?: continue
            for (i in 0 until endpoints.length()) {
                val endpoint = endpoints.optJSONObject(i) ?: continue
                val location = endpoint.optString("path").ifBlank { endpoint.optString("url") }
                val suffix = CcapiLocator.endpointSuffix(location) ?: continue
                val normalized = normalizeSuffix(suffix)
                versionBySuffix[normalized] = version
                val list = allVersionsBySuffix.getOrPut(normalized) { mutableListOf() }
                if (!list.contains(version)) list.add(version)
            }
        }
    }

    private fun versionFor(suffix: String): String {
        val normalized = normalizeSuffix(suffix)
        return versionBySuffix[normalized]
            ?: throw CcapiException(CcapiException.Kind.NOT_ACTIVATED, "相机未提供接口：$normalized")
    }

    private fun pathFor(suffix: String): String = "ccapi/${versionFor(suffix)}/${normalizeSuffix(suffix)}"

    // ---------------------------------------------------------------------------------------------
    // Device / status
    // ---------------------------------------------------------------------------------------------

    suspend fun getDeviceInformation(): DeviceInfo {
        val o = getJson(pathFor("deviceinformation"))
        return DeviceInfo(
            manufacturer = o.str("manufacturer"),
            productName = o.str("productname"),
            guid = o.str("guid"),
            serialNumber = o.str("serialnumber"),
            macAddress = o.str("macaddress"),
            firmwareVersion = o.str("firmwareversion"),
        )
    }

    suspend fun getStorages(): List<StorageInfo> {
        val o = getJson(pathFor("devicestatus/storage"))
        val list = o.optJSONArray("storagelist") ?: return emptyList()
        val out = ArrayList<StorageInfo>(list.length())
        for (i in 0 until list.length()) {
            val e = list.optJSONObject(i) ?: continue
            out.add(
                StorageInfo(
                    name = e.str("name"),
                    accessCapability = e.str("accesscapability"),
                    maxSizeBytes = e.longOrZero("maxsize"),
                    spaceSizeBytes = e.longOrZero("spacesize"),
                    contentsNumber = e.intOrZero("contentsnumber"),
                )
            )
        }
        return out
    }

    suspend fun getBattery(): BatteryInfo? {
        val o = getJson(pathFor("devicestatus/battery"))
        val name = o.str("name")
        val level = o.str("level")
        if (name.isBlank() && level.isBlank()) return null
        return BatteryInfo(name = name, kind = o.str("kind"), level = level, quality = o.str("quality"))
    }

    // ---------------------------------------------------------------------------------------------
    // Contents: listing & downloading
    // ---------------------------------------------------------------------------------------------

    suspend fun listStorages(): List<String> {
        val o = getJson(pathFor("contents"))
        return parseLocatorArray(o).map { CcapiLocator.storageName(it) }.filter { it.isNotBlank() }.distinct()
    }

    suspend fun listDirectories(storage: String): List<DirRef> {
        val o = getJson(pathFor("contents") + "/" + storage)
        return parseLocatorArray(o).map { locator ->
            DirRef(
                locator = locator,
                displayName = CcapiLocator.directoryDisplayName(locator),
                storageName = storage,
            )
        }
    }

    suspend fun getContentsNumber(directory: DirRef): ContentsNumber {
        val o = getJson(CcapiLocator.withQuery(absolutize(directory.locator), "kind", "number"))
        return ContentsNumber(
            contentsNumber = o.intOrZero("contentsnumber"),
            pageNumber = o.intOrZero("pagenumber"),
        )
    }

    suspend fun listContentsPage(directory: DirRef, page: Int): List<ContentItem> {
        var url = absolutize(directory.locator)
        url = CcapiLocator.withQuery(url, "kind", "list")
        url = CcapiLocator.withQuery(url, "page", page.toString())
        val o = getJson(url)
        return parseLocatorArray(o).mapNotNull { locator ->
            val name = CcapiLocator.fileName(locator)
            if (name.isBlank()) null else ContentItem(name = name, locator = locator, mediaKind = FileFormat.mediaKindOf(name))
        }
    }

    suspend fun getContentInfo(item: ContentItem): ContentInfo {
        val o = getJson(CcapiLocator.withQuery(absolutize(item.locator), "kind", "info"))
        return ContentInfo(
            fileSize = o.longOrZero("filesize"),
            protect = o.str("protect"),
            rotate = o.str("rotate"),
            lastModifiedDate = o.str("lastmodifieddate"),
            playTimeMs = if (o.has("playtime") && !o.isNull("playtime")) o.optLong("playtime") else null,
        )
    }

    /** Fetches small binary payloads: thumbnails, display previews, live view frames... */
    suspend fun fetchBytes(item: ContentItem, kind: String = "thumbnail"): ByteArray {
        var url = absolutize(item.locator)
        if (kind != "main") url = CcapiLocator.withQuery(url, "kind", kind)
        return requestBytes(Request.Builder().url(url).get().build())
    }

    /**
     * Fetches a preview-sized image: `kind=display`, falling back to `kind=thumbnail`.
     * Videos always use the thumbnail so we never pull a huge movie just for preview.
     */
    suspend fun fetchPreview(item: ContentItem): ByteArray {
        if (item.isVideo) return fetchBytes(item, "thumbnail")
        return try {
            fetchBytes(item, "display")
        } catch (e: CcapiException) {
            if (e.kind == CcapiException.Kind.CANCELLED || e.kind == CcapiException.Kind.UNAUTHORIZED) throw e
            fetchBytes(item, "thumbnail")
        }
    }

    /**
     * Streams the original file into [out], reporting progress. Cancelling the calling coroutine
     * cancels the in-flight HTTP call.
     */
    suspend fun downloadTo(
        item: ContentItem,
        out: OutputStream,
        onProgress: (done: Long, total: Long) -> Unit,
    ) = withContext(Dispatchers.IO) {
        val call = client.newCall(Request.Builder().url(absolutize(item.locator)).get().build())
        val job = coroutineContext[Job]
        val cancellation = job?.invokeOnCompletion { cause ->
            if (cause is CancellationException) call.cancel()
        }
        try {
            call.execute().use { response ->
                if (!response.isSuccessful) throw httpError(response)
                val body = response.body ?: throw CcapiException(CcapiException.Kind.PARSE, "相机返回了空文件")
                val total = body.contentLength()
                onProgress(0L, total)
                val input = body.byteStream()
                val buffer = ByteArray(64 * 1024)
                var done = 0L
                var lastReported = 0L
                while (true) {
                    coroutineContext.ensureActive()
                    val read = input.read(buffer)
                    if (read == -1) break
                    try {
                        out.write(buffer, 0, read)
                    } catch (e: IOException) {
                        throw CcapiException(
                            CcapiException.Kind.UNKNOWN,
                            "写入手机存储失败：${e.message ?: "空间不足？"}",
                            cause = e,
                        )
                    }
                    done += read
                    if (done - lastReported >= 64 * 1024 || done == total) {
                        lastReported = done
                        onProgress(done, total)
                    }
                }
                out.flush()
                onProgress(done, if (total > 0) total else done)
            }
        } catch (e: IOException) {
            if (job?.isCancelled == true) throw CancellationException("download cancelled")
            throw e.toCcapi()
        } finally {
            cancellation?.dispose()
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Shooting: shutter & live view
    // ---------------------------------------------------------------------------------------------

    suspend fun pressShutter(af: Boolean = true) {
        val body = JSONObject().put("af", af).toString().toRequestBody(JSON)
        requestVoid(Request.Builder().url(urlFor("shooting/control/shutterbutton")).post(body).build())
    }

    suspend fun startLiveView(size: String = "medium", cameraDisplay: String = "keep") {
        val body = JSONObject()
            .put("liveviewsize", size)
            .put("cameradisplay", cameraDisplay)
            .toString().toRequestBody(JSON)
        requestVoid(Request.Builder().url(urlFor("shooting/liveview")).post(body).build())
    }

    /** Stops live view. Safe to call even when live view was never started. */
    suspend fun stopLiveView() {
        try {
            requestVoid(Request.Builder().url(urlFor("shooting/liveview")).delete().build())
        } catch (_: CcapiException) {
            // Best effort: the camera may have already stopped live view or dropped the session.
        }
    }

    /** Returns the latest live view frame as JPEG bytes. */
    suspend fun getLiveViewFrame(): ByteArray {
        val request = Request.Builder().url(urlFor("shooting/liveview/flip")).get().build()
        return requestBytes(request, readTimeoutMs = 4_000)
    }

    // ---------------------------------------------------------------------------------------------
    // Transport
    // ---------------------------------------------------------------------------------------------

    private fun urlFor(suffix: String): String = "$origin/${pathFor(suffix)}"

    private fun absolutize(locator: String): String = CcapiLocator.absolutize(origin, locator)

    private suspend fun getJson(pathOrUrl: String): JSONObject {
        val url = if (pathOrUrl.startsWith("http://", true) || pathOrUrl.startsWith("https://", true)) {
            pathOrUrl
        } else {
            "$origin/${pathOrUrl.trimStart('/')}"
        }
        val request = Request.Builder().url(url).get().header("Accept", "application/json").build()
        val text = requestText(request)
        return try {
            JSONObject(text)
        } catch (e: JSONException) {
            throw CcapiException(CcapiException.Kind.PARSE, "相机返回了非 JSON 数据", cause = e)
        }
    }

    private suspend fun requestText(request: Request): String = withContext(Dispatchers.IO) {
        try {
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) throw httpError(response)
                response.body?.string() ?: ""
            }
        } catch (e: CcapiException) {
            throw e
        } catch (e: IOException) {
            throw e.toCcapi()
        }
    }

    private suspend fun requestVoid(request: Request) {
        withContext(Dispatchers.IO) {
            try {
                client.newCall(request).execute().use { response ->
                    if (!response.isSuccessful) throw httpError(response)
                }
            } catch (e: CcapiException) {
                throw e
            } catch (e: IOException) {
                throw e.toCcapi()
            }
        }
    }

    private suspend fun requestBytes(request: Request, readTimeoutMs: Long? = null): ByteArray =
        withContext(Dispatchers.IO) {
            val call: Call = client.newCall(request)
            if (readTimeoutMs != null) {
                call.timeout().timeout(readTimeoutMs, TimeUnit.MILLISECONDS)
            }
            try {
                call.execute().use { response ->
                    if (!response.isSuccessful) throw httpError(response)
                    response.body?.bytes() ?: ByteArray(0)
                }
            } catch (e: CcapiException) {
                throw e
            } catch (e: IOException) {
                if (coroutineContext[Job]?.isCancelled == true) {
                    throw CancellationException("request cancelled")
                }
                throw e.toCcapi()
            }
        }

    private fun httpError(response: Response): CcapiException {
        val code = response.code
        val rawBody = try {
            response.body?.string()?.take(500).orEmpty()
        } catch (_: Exception) {
            ""
        }
        val cameraMessage = try {
            if (rawBody.trimStart().startsWith("{")) JSONObject(rawBody).optString("message") else ""
        } catch (_: Exception) {
            ""
        }
        val kind = when (code) {
            400 -> CcapiException.Kind.BAD_REQUEST
            401 -> CcapiException.Kind.UNAUTHORIZED
            403 -> CcapiException.Kind.FORBIDDEN
            404 -> CcapiException.Kind.NOT_FOUND
            405, 501 -> CcapiException.Kind.NOT_ACTIVATED
            409, 423, 503 -> CcapiException.Kind.BUSY
            in 500..599 -> CcapiException.Kind.SERVER
            else -> CcapiException.Kind.UNKNOWN
        }
        val detail = if (cameraMessage.isNotBlank()) "相机提示：$cameraMessage" else "HTTP $code"
        return CcapiException(kind, detail, httpCode = code)
    }

    private fun IOException.toCcapi(): CcapiException = when (this) {
        is SocketTimeoutException -> CcapiException(CcapiException.Kind.TIMEOUT, message ?: "timeout", cause = this)
        is UnknownHostException -> CcapiException(CcapiException.Kind.NOT_REACHABLE, message ?: "unknown host", cause = this)
        else -> CcapiException(CcapiException.Kind.NOT_REACHABLE, message ?: "network error", cause = this)
    }

    private fun parseLocatorArray(o: JSONObject): List<String> {
        val array: JSONArray? = o.optJSONArray("path") ?: o.optJSONArray("url")
        if (array == null) {
            // Some bodies return a bare JSON array instead of an object wrapper.
            return emptyList()
        }
        val out = ArrayList<String>(array.length())
        for (i in 0 until array.length()) {
            val value = array.optString(i)
            if (value.isNotBlank()) out.add(value)
        }
        return out
    }

    companion object {
        private val JSON = "application/json; charset=utf-8".toMediaType()

        fun normalizeBaseUrl(baseUrl: String): String {
            var base = baseUrl.trim().trimEnd('/')
            if (!base.startsWith("http://", ignoreCase = true) && !base.startsWith("https://", ignoreCase = true)) {
                base = "http://$base"
            }
            return base
        }

        private fun normalizeSuffix(suffix: String): String = suffix.trim().trim('/').lowercase()

        private fun JSONObject.str(key: String): String = if (has(key) && !isNull(key)) optString(key, "") else ""

        private fun JSONObject.longOrZero(key: String): Long {
            if (!has(key) || isNull(key)) return 0L
            return try {
                optLong(key, 0L)
            } catch (_: Exception) {
                0L
            }
        }

        private fun JSONObject.intOrZero(key: String): Int {
            if (!has(key) || isNull(key)) return 0
            return try {
                optInt(key, 0)
            } catch (_: Exception) {
                0
            }
        }
    }
}

data class ContentsNumber(val contentsNumber: Int, val pageNumber: Int)
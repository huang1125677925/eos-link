package com.eoslink.app.data

import java.text.DecimalFormat

/** Camera body information from `GET /ccapi/<ver>/deviceinformation`. */
data class DeviceInfo(
    val manufacturer: String,
    val productName: String,
    val guid: String,
    val serialNumber: String,
    val macAddress: String,
    val firmwareVersion: String,
) {
    val displayName: String
        get() = listOf(manufacturer, productName).filter { it.isNotBlank() }.joinToString(" ").ifBlank { "Canon Camera" }
}

/** One storage card from `GET /ccapi/<ver>/devicestatus/storage`. Sizes are reported in bytes. */
data class StorageInfo(
    val name: String,
    val accessCapability: String,
    val maxSizeBytes: Long,
    val spaceSizeBytes: Long,
    val contentsNumber: Int,
) {
    val displayName: String
        get() = when (name.lowercase()) {
            "card1", "sd", "sd1", "slot1" -> "存储卡 1"
            "card2", "sd2", "slot2" -> "存储卡 2"
            else -> name.ifBlank { "存储卡" }
        }
}

/** Battery from `GET /ccapi/<ver>/devicestatus/battery`. */
data class BatteryInfo(
    val name: String,
    val kind: String,
    val level: String,
    val quality: String,
) {
    val levelText: String
        get() = when (level.lowercase()) {
            "full" -> "满电"
            "high" -> "电量充足"
            "half" -> "约一半"
            "low" -> "电量低"
            "empty" -> "电量耗尽"
            "unknown", "" -> "未知"
            else -> level
        }
}

/** A directory locator returned by the camera, e.g. `/ccapi/ver140/contents/card1/DCIM/100CANON`. */
data class DirRef(
    val locator: String,
    val displayName: String,
    val storageName: String,
)

/** A single photo / video / audio file on the camera. */
data class ContentItem(
    val name: String,
    val locator: String,
    val mediaKind: MediaKind,
) {
    val isVideo: Boolean get() = mediaKind == MediaKind.VIDEO
    val isPhoto: Boolean get() = mediaKind == MediaKind.PHOTO
}

enum class ContentFilter(val label: String) {
    ALL("全部"),
    PHOTO("照片"),
    VIDEO("视频"),
}

enum class MediaKind { PHOTO, VIDEO, AUDIO, OTHER }

/** Details from `GET .../<file>?kind=info`. */
data class ContentInfo(
    val fileSize: Long,
    val protect: String,
    val rotate: String,
    val lastModifiedDate: String,
    val playTimeMs: Long?,
)

/** Snapshot of the current camera connection. */
data class ConnectionState(
    val connected: Boolean = false,
    val connecting: Boolean = false,
    val device: DeviceInfo? = null,
    val storages: List<StorageInfo> = emptyList(),
    val battery: BatteryInfo? = null,
    val apiVersion: String? = null,
    val supportsLiveView: Boolean = false,
    val supportsShutter: Boolean = false,
    val baseUrl: String? = null,
    val connectingHint: String = "",
)

/** State of one background download, keyed by content locator. */
sealed interface DownloadState {
    data object Queued : DownloadState
    data class Downloading(val progress: Float, val doneBytes: Long, val totalBytes: Long) : DownloadState
    data class Done(val location: String) : DownloadState
    data class Failed(val message: String) : DownloadState
}

/** Values from the connect form. */
data class ConnectionForm(
    val host: String,
    val port: Int,
    val useHttps: Boolean,
    val username: String,
    val password: String,
    val autoDetect: Boolean,
)

/** A parsed `WWW-Authenticate: Digest ...` challenge. */
data class DigestChallenge(
    val realm: String,
    val nonce: String,
    val qop: String?,
    val opaque: String?,
    val algorithm: String?,
)

object FileFormat {
    private val photoExts = setOf("jpg", "jpeg", "png", "heic", "heif", "hif", "tif", "tiff", "bmp", "webp", "cr2", "cr3", "crw", "raw", "dng")
    private val videoExts = setOf("mov", "mp4", "m4v", "avi", "mkv", "crm")
    private val audioExts = setOf("wav", "mp3", "aac", "m4a")

    fun extensionOf(name: String): String = name.substringAfterLast('.', "").lowercase()

    fun mediaKindOf(name: String): MediaKind {
        val ext = extensionOf(name)
        return when (ext) {
            in photoExts -> MediaKind.PHOTO
            in videoExts -> MediaKind.VIDEO
            in audioExts -> MediaKind.AUDIO
            else -> MediaKind.OTHER
        }
    }

    fun isRaw(name: String): Boolean = extensionOf(name) in setOf("cr2", "cr3", "crw", "raw", "dng")

    fun mimeTypeOf(name: String): String = when (extensionOf(name)) {
        "jpg", "jpeg" -> "image/jpeg"
        "png" -> "image/png"
        "heic", "heif", "hif" -> "image/heif"
        "tif", "tiff" -> "image/tiff"
        "webp" -> "image/webp"
        "bmp" -> "image/bmp"
        "cr2" -> "image/x-canon-cr2"
        "cr3" -> "image/x-canon-cr3"
        "crw" -> "image/x-canon-crw"
        "dng" -> "image/x-adobe-dng"
        "mov" -> "video/quicktime"
        "mp4", "m4v" -> "video/mp4"
        "crm" -> "video/x-canon-crm"
        "avi" -> "video/x-msvideo"
        "mkv" -> "video/x-matroska"
        "wav" -> "audio/wav"
        "mp3" -> "audio/mpeg"
        else -> "application/octet-stream"
    }
}

object Format {
    private val oneDecimal = DecimalFormat("0.0")

    fun bytesToText(bytes: Long): String {
        if (bytes <= 0L) return "—"
        val gb = bytes / 1024.0 / 1024.0 / 1024.0
        if (gb >= 1.0) return oneDecimal.format(gb) + " GB"
        val mb = bytes / 1024.0 / 1024.0
        return if (mb >= 1.0) oneDecimal.format(mb) + " MB" else oneDecimal.format(bytes / 1024.0) + " KB"
    }

    fun progressText(doneBytes: Long, totalBytes: Long): String {
        return if (totalBytes > 0) {
            val pct = ((doneBytes * 100) / totalBytes).coerceIn(0, 100)
            "$pct%  ${bytesToText(doneBytes)} / ${bytesToText(totalBytes)}"
        } else {
            "已下载 ${bytesToText(doneBytes)}"
        }
    }
}
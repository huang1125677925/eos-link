package com.eoslink.app.data.ptp

import com.eoslink.app.data.MediaKind
import com.eoslink.app.data.FileFormat

/** One object on a PTP camera (photo / video / RAW). */
data class PtpMedia(
    val handle: Long,
    val filename: String,
    val size: Long,
    val formatCode: Int,
    val width: Long,
    val height: Long,
) {
    val mediaKind: MediaKind = FileFormat.mediaKindOf(filename)
    val isVideo: Boolean get() = mediaKind == MediaKind.VIDEO
}

data class PtpDeviceInfo(
    val manufacturer: String,
    val model: String,
    val version: String,
)

class PtpException(
    message: String,
    val responseCode: Int? = null,
    cause: Throwable? = null,
) : Exception(message, cause) {

    companion object {
        fun responseMessage(code: Int): String = when (code) {
            0x2002 -> "相机返回常规错误（0x2002），请重试或重启相机 Wi-Fi"
            0x2005 -> "相机不支持该 PTP 操作（0x2005）"
            0x2006 -> "相机不接受该参数（0x2006）"
            0x2007 -> "传输不完整，请重试（0x2007）"
            0x2008 -> "存储卡 ID 无效（0x2008）"
            0x2009 -> "文件句柄无效（0x2009），请重新浏览"
            0x200F -> "相机拒绝访问（0x200F），可能需要在相机上确认连接"
            0x201E -> "相机已有一个活动会话（0x201E），请关闭官方 Camera Connect 后重试"
            0x201D -> "会话未打开（0x201D），请重新连接"
            else -> "相机返回错误码 0x${code.toString(16).uppercase()}"
        }
    }
}

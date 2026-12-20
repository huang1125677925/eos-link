package com.eoslink.app.data.ptp

import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Little-endian codecs for PTP/IP packets and PTP datasets.
 *
 * Packet layout (reverse-engineered and documented by libgphoto2, camlibs/ptp2/PTPIP.TXT):
 * ```
 * UINT32 length (includes the 8-byte header)
 * UINT32 type
 * payload...
 * ```
 * PTP strings are an UINT8 character count (including the terminating NUL) followed by
 * UTF-16LE characters.
 */
object PtpCodec {

    const val PTPIP_INIT_COMMAND_REQUEST = 1L
    const val PTPIP_INIT_COMMAND_ACK = 2L
    const val PTPIP_INIT_EVENT_REQUEST = 3L
    const val PTPIP_INIT_EVENT_ACK = 4L
    const val PTPIP_INIT_FAIL = 5L
    const val PTPIP_CMD_REQUEST = 6L
    const val PTPIP_CMD_RESPONSE = 7L
    const val PTPIP_EVENT = 8L
    const val PTPIP_START_DATA_PACKET = 9L
    const val PTPIP_DATA_PACKET = 10L
    const val PTPIP_CANCEL_TRANSACTION = 11L
    const val PTPIP_END_DATA_PACKET = 12L
    const val PTPIP_PING = 13L
    const val PTPIP_PONG = 14L

    const val OC_GET_DEVICE_INFO = 0x1001
    const val OC_OPEN_SESSION = 0x1002
    const val OC_CLOSE_SESSION = 0x1003
    const val OC_GET_STORAGE_IDS = 0x1004
    const val OC_GET_OBJECT_HANDLES = 0x1007
    const val OC_GET_OBJECT_INFO = 0x1008
    const val OC_GET_OBJECT = 0x1009
    const val OC_GET_THUMB = 0x100A

    const val RC_OK = 0x2001
    const val RC_SESSION_ALREADY_OPEN = 0x201E

    fun u16(data: ByteArray, offset: Int): Int =
        (data[offset].toInt() and 0xFF) or ((data[offset + 1].toInt() and 0xFF) shl 8)

    fun u32(data: ByteArray, offset: Int): Long =
        (data[offset].toLong() and 0xFF) or
            ((data[offset + 1].toLong() and 0xFF) shl 8) or
            ((data[offset + 2].toLong() and 0xFF) shl 16) or
            ((data[offset + 3].toLong() and 0xFF) shl 24)

    fun leBuffer(capacity: Int): ByteBuffer =
        ByteBuffer.allocate(capacity).order(ByteOrder.LITTLE_ENDIAN)

    /**
     * Decodes a PTP string starting at [offset].
     * @return the string and the offset immediately after the whole field (including dates etc.).
     */
    fun decodeString(data: ByteArray, offset: Int): Pair<String, Int> {
        if (offset >= data.size) return "" to offset
        val count = data[offset].toInt() and 0xFF
        var pos = offset + 1
        if (count == 0) return "" to pos
        val chars = (count - 1).coerceAtLeast(0)
        val sb = StringBuilder(chars)
        repeat(chars) {
            if (pos + 1 >= data.size) return@repeat
            val c = u16(data, pos)
            pos += 2
            if (c != 0) sb.append(c.toChar())
        }
        // The declared field always occupies count * 2 bytes after the length byte.
        val declaredEnd = offset + 1 + count * 2
        val end = if (declaredEnd in (offset + 1)..data.size) declaredEnd else pos
        return sb.toString() to end
    }

    /** Decodes a PTP UINT32 array dataset: UINT32 count followed by count UINT32 values. */
    fun decodeUint32Array(data: ByteArray): List<Long> {
        if (data.size < 4) return emptyList()
        val count = u32(data, 0).toInt().coerceAtMost((data.size - 4) / 4)
        return (0 until count).map { u32(data, 4 + it * 4) }
    }

    /** Parses the fixed portion + file name of an ObjectInfo dataset. */
    fun parseObjectInfo(handle: Long, data: ByteArray): PtpMedia {
        require(data.size >= 53) { "ObjectInfo 数据过短：${data.size} 字节" }
        val size = u32(data, 8)
        val format = u16(data, 4)
        val width = u32(data, 26)
        val height = u32(data, 30)
        val (name, _) = decodeString(data, 52)
        val filename = name.ifBlank { "PTP_$handle" }
        return PtpMedia(
            handle = handle,
            filename = filename,
            size = size,
            formatCode = format,
            width = width,
            height = height,
        )
    }

    /** Parses manufacturer / model / version from a DeviceInfo dataset. */
    fun parseDeviceInfo(data: ByteArray): PtpDeviceInfo {
        // 2 version + 4 vendor extension id + 2 extension version = 8, then vendor desc string.
        var offset = 8
        val (vendorDesc, afterVendor) = decodeString(data, offset)
        offset = afterVendor
        if (offset + 2 > data.size) {
            return PtpDeviceInfo(vendorDesc, "", "")
        }
        offset += 2 // functional mode

        // Five arrays with UINT16 elements: operations, events, device properties,
        // capture formats, image formats.
        repeat(5) {
            if (offset + 4 > data.size) return@repeat
            val count = u32(data, offset).toInt()
            offset += 4 + count * 2
        }

        val (manufacturer, o1) = decodeString(data, offset)
        val (model, o2) = decodeString(data, o1)
        val (version, _) = decodeString(data, o2)
        return PtpDeviceInfo(
            manufacturer = manufacturer.ifBlank { vendorDesc },
            model = model,
            version = version,
        )
    }

    /** Decodes the UTF-16LE camera name in Init_Command_Ack payload starting at [offset]. */
    fun decodeUtf16Z(data: ByteArray, offset: Int): String {
        if (offset >= data.size) return ""
        val bytes = data.size - offset
        val usable = bytes - (bytes % 2)
        val sb = StringBuilder()
        var i = 0
        while (i + 1 < usable) {
            val c = u16(data, offset + i)
            i += 2
            if (c == 0) break
            sb.append(c.toChar())
        }
        return sb.toString()
    }
}

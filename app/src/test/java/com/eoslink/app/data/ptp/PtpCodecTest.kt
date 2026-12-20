package com.eoslink.app.data.ptp

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

class PtpCodecTest {

    private fun ptpString(s: String): ByteArray {
        val buf = ByteBuffer.allocate(1 + (s.length + 1) * 2).order(ByteOrder.LITTLE_ENDIAN)
        buf.put((s.length + 1).toByte())
        s.forEach {
            buf.putShort(it.code.toShort())
        }
        buf.putShort(0)
        return buf.array()
    }

    @Test
    fun `decodes ptp strings and advances past declared field`() {
        val field = ptpString("IMG_0001.JPG")
        val data = field + "extra".toByteArray()
        val (decoded, end) = PtpCodec.decodeString(data, 0)
        assertEquals("IMG_0001.JPG", decoded)
        assertEquals(field.size, end)
    }

    @Test
    fun `decodes uint32 arrays`() {
        val buf = ByteBuffer.allocate(12).order(ByteOrder.LITTLE_ENDIAN)
        buf.putInt(2)
        buf.putInt(11)
        buf.putInt(22)
        val values = PtpCodec.decodeUint32Array(buf.array())
        assertEquals(listOf(11L, 22L), values)
    }

    @Test
    fun `parses object info fixed fields and file name`() {
        val name = ptpString("IMG_1234.CR3")
        val data = ByteArray(52 + name.size)
        val buf = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN)
        buf.putInt(0x1000) // storage id
        buf.putShort(0x3801) // jpeg-ish format
        buf.putShort(0) // protection
        buf.putInt(42_000_000) // compressed size
        // thumb fields etc remain zero up to offset 52
        System.arraycopy(name, 0, data, 52, name.size)

        val media = PtpCodec.parseObjectInfo(77, data)
        assertEquals(77L, media.handle)
        assertEquals("IMG_1234.CR3", media.filename)
        assertEquals(42_000_000L, media.size)
        assertEquals(com.eoslink.app.data.MediaKind.PHOTO, media.mediaKind)
    }

    @Test
    fun `parses device info strings after five format arrays`() {
        val out = ByteBuffer.allocate(512).order(ByteOrder.LITTLE_ENDIAN)
        out.putShort(0x0064) // standard version
        out.putInt(0) // vendor extension id
        out.putShort(100) // extension version
        fun putString(s: String) { out.put(ptpString(s)) }
        putString("canon") // vendor extension desc
        out.putShort(0) // functional mode
        repeat(5) { arrayCount ->
            out.putInt(if (arrayCount == 0) 2 else 0)
            if (arrayCount == 0) {
                out.putShort(0x1001)
                out.putShort(0x1002)
            }
        }
        putString("Canon Inc.")
        putString("EOS M3")
        putString("1.2.0")
        val data = out.array().copyOf(out.position())

        val info = PtpCodec.parseDeviceInfo(data)
        assertEquals("Canon Inc.", info.manufacturer)
        assertEquals("EOS M3", info.model)
        assertEquals("1.2.0", info.version)
    }

    @Test
    fun `decodes utf16 camera name from init ack`() {
        val buf = ByteBuffer.allocate(20).order(ByteOrder.LITTLE_ENDIAN)
        "EOS M3".forEach { buf.putShort(it.code.toShort()) }
        buf.putShort(0)
        val name = PtpCodec.decodeUtf16Z(buf.array(), 0)
        assertEquals("EOS M3", name)
    }
}

package com.eoslink.app.data.ptp

import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.concurrent.thread

/**
 * Scripted PTP/IP camera on localhost: validates the handshake, command framing,
 * data packets and streaming GetObject download without a real Canon body.
 */
class PtpIpClientTest {

    private lateinit var server: ServerSocket
    private var serverThread: Thread? = null
    private var client: PtpIpClient? = null
    private val port: Int get() = server.localPort

    @Before
    fun setUp() {
        server = ServerSocket(0)
    }

    @After
    fun tearDown() {
        runCatching { client?.close() }
        runCatching { server.close() }
        serverThread?.interrupt()
    }

    private fun leBuffer(cap: Int) = ByteBuffer.allocate(cap).order(ByteOrder.LITTLE_ENDIAN)

    private fun readPacket(input: InputStream): Pair<Long, ByteArray> {
        val header = ByteArray(8)
        var read = 0
        while (read < 8) {
            val n = input.read(header, read, 8 - read)
            if (n == -1) throw IllegalStateException("closed")
            read += n
        }
        val len = (header[0].toLong() and 0xFF) or
            ((header[1].toLong() and 0xFF) shl 8) or
            ((header[2].toLong() and 0xFF) shl 16) or
            ((header[3].toLong() and 0xFF) shl 24)
        val type = (header[4].toLong() and 0xFF) or
            ((header[5].toLong() and 0xFF) shl 8) or
            ((header[6].toLong() and 0xFF) shl 16) or
            ((header[7].toLong() and 0xFF) shl 24)
        val payload = ByteArray((len - 8).toInt())
        var off = 0
        while (off < payload.size) {
            val n = input.read(payload, off, payload.size - off)
            if (n == -1) break
            off += n
        }
        return type to payload
    }

    private fun writePacket(out: OutputStream, type: Long, payload: ByteArray) {
        val header = leBuffer(8)
        header.putInt(8 + payload.size)
        header.putInt(type.toInt())
        out.write(header.array())
        out.write(payload)
        out.flush()
    }

    private fun response(out: OutputStream, tid: Long, code: Int = 0x2001, vararg params: Long) {
        val p = leBuffer(6 + params.size * 4)
        p.putShort(code.toShort())
        p.putInt(tid.toInt())
        params.forEach { p.putInt(it.toInt()) }
        writePacket(out, 7, p.array())
    }

    private fun dataPacket(out: OutputStream, type: Long, tid: Long, data: ByteArray) {
        val p = leBuffer(4 + data.size)
        p.putInt(tid.toInt())
        p.put(data)
        writePacket(out, type, p.array())
    }

    private fun startData(out: OutputStream, tid: Long, total: Long) {
        val p = leBuffer(12)
        p.putInt(tid.toInt())
        p.putInt(total.toInt())
        p.putInt(0)
        writePacket(out, 9, p.array())
    }

    private fun ptpString(s: String): ByteArray {
        val buf = leBuffer(1 + (s.length + 1) * 2)
        buf.put((s.length + 1).toByte())
        s.forEach { buf.putShort(it.code.toShort()) }
        buf.putShort(0)
        return buf.array()
    }

    private fun objectInfo(handle: Long, name: String, size: Int): ByteArray {
        val nameBytes = ptpString(name)
        val data = ByteArray(52 + nameBytes.size)
        val buf = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN)
        buf.putInt(0x1000)
        buf.putShort(0x3801)
        buf.position(8)
        buf.putInt(size)
        System.arraycopy(nameBytes, 0, data, 52, nameBytes.size)
        return data
    }

    /** Scripted camera behavior for the test session. */
    private fun startCamera(objectBytes: ByteArray, fileName: String) {
        serverThread = thread(isDaemon = true) {
            // Command connection
            val cmd: Socket = server.accept()
            cmd.soTimeout = 15_000
            val out = cmd.getOutputStream()
            val input = cmd.getInputStream()

            val (initType, _) = readPacket(input)
            assertEquals(1L, initType)
            val name = "EOS M3".toByteArray(Charsets.UTF_16LE)
            val ack = leBuffer(4 + 16 + name.size)
            ack.putInt(99) // event pipe id
            ack.put(ByteArray(16) { it.toByte() })
            ack.put(name)
            writePacket(out, 2, ack.array())

            // Event connection
            val evt = server.accept()
            val (evtType, evtPayload) = readPacket(evt.getInputStream())
            assertEquals(3L, evtType)
            assertEquals(99L, ByteBuffer.wrap(evtPayload).order(ByteOrder.LITTLE_ENDIAN).int.toLong())
            writePacket(evt.getOutputStream(), 4, ByteArray(0))

            var handle = 42L
            while (true) {
                val (type, payload) = readPacket(input)
                if (type != 6L) continue
                val code = PtpCodec.u16(payload, 4)
                val tid = PtpCodec.u32(payload, 6)
                when (code) {
                    0x1002 -> response(out, tid) // OpenSession
                    0x1007 -> { // GetObjectHandles
                        val arr = leBuffer(8)
                        arr.putInt(1)
                        arr.putInt(handle.toInt())
                        startData(out, tid, arr.array().size.toLong())
                        dataPacket(out, 12, tid, arr.array())
                        response(out, tid)
                    }
                    0x1008 -> { // GetObjectInfo
                        val info = objectInfo(handle, fileName, objectBytes.size)
                        startData(out, tid, info.size.toLong())
                        dataPacket(out, 12, tid, info)
                        response(out, tid)
                    }
                    0x1009 -> { // GetObject, chunked
                        startData(out, tid, objectBytes.size.toLong())
                        val chunk = 16 * 1024
                        var off = 0
                        while (off < objectBytes.size) {
                            val end = minOf(off + chunk, objectBytes.size)
                            val last = end == objectBytes.size
                            dataPacket(
                                out,
                                if (last) 12 else 10,
                                tid,
                                objectBytes.copyOfRange(off, end),
                            )
                            off = end
                        }
                        response(out, tid)
                    }
                    0x1003 -> { // CloseSession
                        response(out, tid)
                        cmd.close()
                        evt.close()
                        return@thread
                    }
                    else -> response(out, tid, 0x2005)
                }
            }
        }
    }

    @Test
    fun `handshakes lists objects and downloads file bytes`() {
        val payload = ByteArray(100_000) { (it % 251).toByte() }
        startCamera(payload, "IMG_0001.JPG")

        val c = PtpIpClient("127.0.0.1", port)
        client = c
        c.connect()

        val handles = c.getObjectHandles()
        assertEquals(listOf(42L), handles)

        val info = c.getObjectInfo(42)
        assertEquals("IMG_0001.JPG", info.filename)
        assertEquals(payload.size.toLong(), info.size)

        val sink = ByteArrayOutputStream()
        var lastProgress = 0L
        val total = c.downloadObject(42, sink) { done, t ->
            lastProgress = done
            assertEquals(payload.size.toLong(), t)
        }
        assertEquals(payload.size.toLong(), total)
        assertArrayEquals(payload, sink.toByteArray())
        assertEquals(payload.size.toLong(), lastProgress)
    }

    @Test
    fun `init failure maps to busy error`() {
        serverThread = thread(isDaemon = true) {
            val cmd = server.accept()
            val out = cmd.getOutputStream()
            readPacket(cmd.getInputStream())
            val fail = leBuffer(4)
            fail.putInt(5)
            writePacket(out, 5, fail.array())
            cmd.close()
        }
        val c = PtpIpClient("127.0.0.1", port)
        client = c
        val error = runCatching { c.connect() }.exceptionOrNull()
        assert(error is PtpException)
    }
}

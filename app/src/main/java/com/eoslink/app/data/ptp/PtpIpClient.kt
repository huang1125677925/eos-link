package com.eoslink.app.data.ptp

import com.eoslink.app.data.ptp.PtpCodec.OC_CLOSE_SESSION
import com.eoslink.app.data.ptp.PtpCodec.OC_GET_DEVICE_INFO
import com.eoslink.app.data.ptp.PtpCodec.OC_GET_OBJECT
import com.eoslink.app.data.ptp.PtpCodec.OC_GET_OBJECT_HANDLES
import com.eoslink.app.data.ptp.PtpCodec.OC_GET_OBJECT_INFO
import com.eoslink.app.data.ptp.PtpCodec.OC_GET_STORAGE_IDS
import com.eoslink.app.data.ptp.PtpCodec.OC_GET_THUMB
import com.eoslink.app.data.ptp.PtpCodec.OC_OPEN_SESSION
import com.eoslink.app.data.ptp.PtpCodec.PTPIP_CMD_REQUEST
import com.eoslink.app.data.ptp.PtpCodec.PTPIP_CMD_RESPONSE
import com.eoslink.app.data.ptp.PtpCodec.PTPIP_DATA_PACKET
import com.eoslink.app.data.ptp.PtpCodec.PTPIP_END_DATA_PACKET
import com.eoslink.app.data.ptp.PtpCodec.PTPIP_EVENT
import com.eoslink.app.data.ptp.PtpCodec.PTPIP_INIT_COMMAND_ACK
import com.eoslink.app.data.ptp.PtpCodec.PTPIP_INIT_COMMAND_REQUEST
import com.eoslink.app.data.ptp.PtpCodec.PTPIP_INIT_EVENT_ACK
import com.eoslink.app.data.ptp.PtpCodec.PTPIP_INIT_EVENT_REQUEST
import com.eoslink.app.data.ptp.PtpCodec.PTPIP_INIT_FAIL
import com.eoslink.app.data.ptp.PtpCodec.PTPIP_START_DATA_PACKET
import com.eoslink.app.data.ptp.PtpCodec.RC_OK
import com.eoslink.app.data.ptp.PtpCodec.RC_SESSION_ALREADY_OPEN
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.random.Random

/**
 * Minimal blocking PTP/IP client for older Canon Wi-Fi cameras (EOS M3 / M5 / M6 / M100 ...).
 *
 * One command connection carries PTP transactions; a second event connection is opened just
 * like libgphoto2 does and drained in the background. All public methods are blocking and
 * intended to be called from an IO dispatcher.
 */
class PtpIpClient(
    private val host: String,
    private val port: Int = DEFAULT_PORT,
    private val clientName: String = "EOS-LINK",
    persistentGuid: ByteArray? = null,
    private val onStage: ((String) -> Unit)? = null,
) : Closeable {

    data class Response(val code: Int, val transactionId: Long, val params: List<Long>)

    // Canon pairs the camera to the client GUID + name. The same values must be reused later.
    private val guid: ByteArray = persistentGuid?.takeIf { it.size == 16 }?.copyOf()
        ?: ByteArray(16).also { Random.nextBytes(it) }
    private var cmdSocket: Socket? = null
    private var eventSocket: Socket? = null
    private lateinit var input: InputStream
    private lateinit var output: OutputStream
    private var eventThread: Thread? = null
    private val closed = AtomicBoolean(false)
    private var transactionId = 0L
    private var sessionId = 1L

    val isConnected: Boolean get() = cmdSocket?.isConnected == true && cmdSocket?.isClosed == false

    /** Opens TCP connections, performs PTP/IP discovery handshake and a PTP OpenSession. */
    fun connect() {
        onStage?.invoke("正在连接 $host:$port")
        val cmd = Socket()
        cmd.tcpNoDelay = true
        try {
            cmd.connect(InetSocketAddress(host, port), CONNECT_TIMEOUT_MS)
        } catch (e: Exception) {
            val reason = if (e.message?.contains("ECONNREFUSED", true) == true)
                "相机可达，但没有开放 PTP/IP 端口 $port。EOS M3 请从「连接智能手机」退出，改选 Wi-Fi 功能中的「遥控（EOS Utility）」，直到出现配对/等待连接画面。"
            else e.message ?: "TCP 连接失败"
            throw PtpException(reason, cause = e)
        }
        cmd.soTimeout = HANDSHAKE_TIMEOUT_MS
        cmdSocket = cmd
        output = cmd.getOutputStream()
        input = cmd.getInputStream()

        onStage?.invoke("正在与相机配对（请在相机上确认新设备）")
        val initPacket = buildInitCommand()
        output.write(initPacket)
        output.flush()

        val ack = readPacket()
        if (ack.type == PTPIP_INIT_FAIL) {
            val reason = if (ack.payload.size >= 4) PtpCodec.u32(ack.payload, 0) else 0L
            throw PtpException("相机拒绝了 PTP/IP 连接（错误码 $reason），可能已被其他设备占用，请关闭官方 Camera Connect 后重试")
        }
        if (ack.type != PTPIP_INIT_COMMAND_ACK) {
            throw PtpException("相机握手响应异常（type=${ack.type}），$host:$port 可能不是 PTP/IP 服务")
        }
        val pipeId = if (ack.payload.size >= 4) PtpCodec.u32(ack.payload, 0) else 1L
        // Camera name starts after session id (4) + GUID (16).
        @Suppress("UNUSED_VARIABLE")
        val cameraName = PtpCodec.decodeUtf16Z(ack.payload, 20)

        onStage?.invoke("配对握手成功，正在建立事件通道")
        openEventConnection(pipeId)

        onStage?.invoke("正在打开 PTP 会话")
        val resp = transaction(OC_OPEN_SESSION, listOf(sessionId), expectData = false)
        if (resp.code != RC_OK && resp.code != RC_SESSION_ALREADY_OPEN) {
            throw PtpException(PtpException.responseMessage(resp.code), resp.code)
        }
        // Canon requires these two vendor operations before its full PTP object interface is usable.
        // They are best-effort for non-Canon PTP/IP devices.
        runCatching { transaction(OC_SET_REMOTE_MODE, listOf(1), expectData = false) }
        runCatching { transaction(OC_SET_EVENT_MODE, listOf(1), expectData = false) }
        cmd.soTimeout = READ_TIMEOUT_MS
    }

    private fun buildInitCommand(): ByteArray {
        val nameAscii = clientName.toByteArray(Charsets.US_ASCII)
        // Name field: UTF-16LE characters plus a terminating NUL character.
        val nameChars = nameAscii.size + 1
        val length = INIT_CMD_NAME_OFFSET + nameChars * 2 + 4 // trailing protocol version
        val buf = PtpCodec.leBuffer(length)
        buf.putInt(length)
        buf.putInt(PTPIP_INIT_COMMAND_REQUEST.toInt())
        buf.put(guid)
        nameAscii.forEach {
            buf.put(it)
            buf.put(0)
        }
        buf.put(0) // NUL low byte
        buf.put(0) // NUL high byte
        buf.putShort(0) // PTP/IP minor version
        buf.putShort(1) // PTP/IP major version
        return buf.array()
    }

    private fun openEventConnection(pipeId: Long) {
        val evt = Socket()
        evt.tcpNoDelay = true
        evt.connect(InetSocketAddress(host, port), CONNECT_TIMEOUT_MS)
        evt.soTimeout = 0 // blocking read, drained by daemon thread
        eventSocket = evt
        val out = evt.getOutputStream()
        val buf = PtpCodec.leBuffer(EVENT_INIT_LENGTH)
        buf.putInt(EVENT_INIT_LENGTH)
        buf.putInt(PTPIP_INIT_EVENT_REQUEST.toInt())
        buf.putInt(pipeId.toInt())
        out.write(buf.array())
        out.flush()

        val header = readExact(evt.getInputStream(), 8)
        val type = PtpCodec.u32(header, 4)
        if (type != PTPIP_INIT_EVENT_ACK) {
            if (type == PTPIP_INIT_FAIL) {
                throw PtpException("相机拒绝建立事件连接，请重试")
            }
            throw PtpException("事件连接握手异常（type=$type）")
        }
        // Read and discard empty payload if the packet declares any.
        val len = PtpCodec.u32(header, 0).toInt()
        if (len > 8) readExact(evt.getInputStream(), len - 8)

        eventThread = Thread({
            try {
                val ei = evt.getInputStream()
                while (!closed.get()) {
                    val h = readExact(ei, 8)
                    val l = PtpCodec.u32(h, 0).toInt()
                    if (l > 8) readExact(ei, l - 8)
                }
            } catch (_: Exception) {
                // camera closed the event channel; command channel errors surface separately
            }
        }, "ptpip-event").apply { isDaemon = true; start() }
    }

    fun getDeviceInfo(): PtpDeviceInfo {
        val data = dataTransaction(OC_GET_DEVICE_INFO)
        return PtpCodec.parseDeviceInfo(data)
    }

    fun getStorageIds(): List<Long> =
        PtpCodec.decodeUint32Array(dataTransaction(OC_GET_STORAGE_IDS))

    fun getObjectHandles(storageId: Long = STORAGE_ALL, formatCode: Long = FORMAT_ALL, association: Long = 0): List<Long> {
        val data = dataTransaction(OC_GET_OBJECT_HANDLES, listOf(storageId, formatCode, association))
        return PtpCodec.decodeUint32Array(data)
    }

    fun getObjectInfo(handle: Long): PtpMedia {
        val data = dataTransaction(OC_GET_OBJECT_INFO, listOf(handle))
        return PtpCodec.parseObjectInfo(handle, data)
    }

    fun getThumbnail(handle: Long): ByteArray =
        dataTransaction(OC_GET_THUMB, listOf(handle))

    /** Downloads an object, streaming bytes into [sink]. Returns total bytes transferred. */
    fun downloadObject(
        handle: Long,
        sink: OutputStream,
        onProgress: ((done: Long, total: Long) -> Unit)? = null,
    ): Long {
        var done = 0L
        dataTransaction(OC_GET_OBJECT, listOf(handle), streamSink = sink) { d, total ->
            done = d
            onProgress?.invoke(d, total)
        }
        sink.flush()
        return done
    }

    private fun dataTransaction(
        code: Int,
        params: List<Long> = emptyList(),
        streamSink: OutputStream? = null,
        onProgress: ((done: Long, total: Long) -> Unit)? = null,
    ): ByteArray {
        synchronized(this) {
            val tid = nextTransactionId()
            writeCommand(code, tid, params, dataPhase = DATA_PHASE_IN)

            val first = readPacket()
            if (first.type == PTPIP_CMD_RESPONSE) {
                val resp = parseResponse(first)
                if (resp.code != RC_OK) {
                    throw PtpException(PtpException.responseMessage(resp.code), resp.code)
                }
                return ByteArray(0)
            }
            if (first.type != PTPIP_START_DATA_PACKET) {
                throw PtpException("期望数据包开始，实际 type=${first.type}")
            }
            if (first.payload.size < 8) throw PtpException("Start_Data 包过短")
            val total = PtpCodec.u32(first.payload, 4)

            val buffer = if (streamSink == null) ByteArrayOutputStream() else null
            var received = 0L
            var earlyResponse: Response? = null
            while (received < total) {
                val p = readPacket()
                when (p.type) {
                    PTPIP_DATA_PACKET, PTPIP_END_DATA_PACKET -> {
                        if (p.payload.size >= 4) {
                            val chunkLen = p.payload.size - 4
                            if (chunkLen > 0) {
                                if (streamSink != null) {
                                    streamSink.write(p.payload, 4, chunkLen)
                                } else {
                                    buffer!!.write(p.payload, 4, chunkLen)
                                }
                                received += chunkLen
                                onProgress?.invoke(received, total)
                            }
                        }
                        if (p.type == PTPIP_END_DATA_PACKET) break
                    }
                    PTPIP_CMD_RESPONSE -> {
                        earlyResponse = parseResponse(p)
                        break
                    }
                    else -> throw PtpException("传输中出现未知包 type=${p.type}")
                }
            }

            val response = earlyResponse ?: readResponseSkippingEndPackets()
            if (response.code != RC_OK) {
                throw PtpException(PtpException.responseMessage(response.code), response.code)
            }
            return buffer?.toByteArray() ?: ByteArray(0)
        }
    }

    private fun transaction(code: Int, params: List<Long>, expectData: Boolean): Response {
        synchronized(this) {
            val tid = nextTransactionId()
            writeCommand(code, tid, params, dataPhase = if (expectData) DATA_PHASE_IN else DATA_PHASE_NONE)
            return readResponseSkippingEndPackets()
        }
    }

    private fun writeCommand(code: Int, tid: Long, params: List<Long>, dataPhase: Int) {
        val length = CMD_HEADER_LENGTH + params.size * 4
        val buf = PtpCodec.leBuffer(length)
        buf.putInt(length)
        buf.putInt(PTPIP_CMD_REQUEST.toInt())
        buf.putInt(dataPhase)
        buf.putShort(code.toShort())
        buf.putInt(tid.toInt())
        params.forEach { buf.putInt(it.toInt()) }
        output.write(buf.array())
        output.flush()
    }

    private fun readResponseSkippingEndPackets(): Response {
        repeat(8) {
            val p = readPacket()
            when (p.type) {
                PTPIP_CMD_RESPONSE -> return parseResponse(p)
                PTPIP_END_DATA_PACKET -> return@repeat
                PTPIP_EVENT -> return@repeat
                else -> throw PtpException("等待响应时收到未知包 type=${p.type}")
            }
        }
        throw PtpException("读取相机响应失败")
    }

    private fun parseResponse(packet: Packet): Response {
        val d = packet.payload
        if (d.size < 6) throw PtpException("响应包过短：${d.size}")
        val code = PtpCodec.u16(d, 0)
        val tid = PtpCodec.u32(d, 2)
        val count = ((d.size - 6) / 4).coerceAtMost(5)
        val params = (0 until count).map { PtpCodec.u32(d, 6 + it * 4) }
        return Response(code, tid, params)
    }

    private data class Packet(val type: Long, val payload: ByteArray)

    private fun readPacket(): Packet {
        val header = readExact(input, HEADER_LENGTH)
        val length = PtpCodec.u32(header, 0)
        val type = PtpCodec.u32(header, 4)
        if (length < HEADER_LENGTH || length > MAX_PACKET_LENGTH) {
            throw PtpException("非法的 PTP/IP 包长度：$length")
        }
        val payloadLen = (length - HEADER_LENGTH).toInt()
        val payload = if (payloadLen > 0) readExact(input, payloadLen) else ByteArray(0)
        return Packet(type, payload)
    }

    private fun readExact(stream: InputStream, count: Int): ByteArray {
        val out = ByteArray(count)
        var read = 0
        while (read < count) {
            val n = stream.read(out, read, count - read)
            if (n == -1) throw PtpException("与相机的连接已断开")
            read += n
        }
        return out
    }

    private fun nextTransactionId(): Long = transactionId++ and 0xFFFFFFFFL

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        try {
            if (::output.isInitialized && cmdSocket?.isConnected == true) {
                runCatching {
                    val tid = nextTransactionId()
                    writeCommand(OC_CLOSE_SESSION, tid, emptyList(), DATA_PHASE_NONE)
                }
            }
        } catch (_: Exception) {
            // best effort
        }
        runCatching { cmdSocket?.close() }
        runCatching { eventSocket?.close() }
        eventThread?.interrupt()
        cmdSocket = null
        eventSocket = null
    }

    companion object {
        const val DEFAULT_PORT = 15740
        const val STORAGE_ALL = 0xFFFFFFFFL
        const val FORMAT_ALL = 0xFFFFFFFFL

        private const val CONNECT_TIMEOUT_MS = 6000
        private const val READ_TIMEOUT_MS = 60_000
        private const val HANDSHAKE_TIMEOUT_MS = 15_000
        private const val OC_SET_REMOTE_MODE = 0x9114
        private const val OC_SET_EVENT_MODE = 0x9115
        private const val HEADER_LENGTH = 8
        private const val MAX_PACKET_LENGTH = 16L * 1024 * 1024
        private const val INIT_CMD_NAME_OFFSET = 24
        private const val EVENT_INIT_LENGTH = 12
        private const val CMD_HEADER_LENGTH = 18

        // gphoto: 1 = receive/no-data phase, 2 = send-data phase.
        private const val DATA_PHASE_NONE = 1
        private const val DATA_PHASE_IN = 1
    }
}

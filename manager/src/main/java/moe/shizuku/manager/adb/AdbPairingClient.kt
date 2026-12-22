package moe.shizuku.manager.adb

import android.os.Build
import android.net.ssl.SSLSockets
import android.util.Log
import androidx.annotation.RequiresApi
import com.android.org.conscrypt.Conscrypt
import java.io.Closeable
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import javax.net.ssl.SSLSocket

private const val TAG = "AdbPairClient"

private const val kCurrentKeyHeaderVersion = 1.toByte()
private const val kMinSupportedKeyHeaderVersion = 1.toByte()
private const val kMaxSupportedKeyHeaderVersion = 1.toByte()
private const val kMaxPeerInfoSize = 8192
private const val kMaxPayloadSize = kMaxPeerInfoSize * 2

private const val kExportedKeyLabel = "adb-label\u0000"
private const val kExportedKeySize = 64

private const val kPairingPacketHeaderSize = 6

private class PeerInfo(
        val type: Byte,
        data: ByteArray) {

    val data = ByteArray(kMaxPeerInfoSize - 1)

    init {
        data.copyInto(this.data, 0, 0, data.size.coerceAtMost(kMaxPeerInfoSize - 1))
    }

    enum class Type(val value: Byte) {
        ADB_RSA_PUB_KEY(0.toByte()),
        ADB_DEVICE_GUID(1.toByte()),
    }

    fun writeTo(buffer: ByteBuffer) {
        buffer.run {
            put(type)
            put(data)
        }

        Log.d(TAG, "write PeerInfo ${toStringShort()}")
    }

    override fun toString(): String {
        return "PeerInfo(${toStringShort()})"
    }

    fun toStringShort(): String {
        // Not the data: it is the public key being paired.
        return "type=$type, data_length=${data.size}"
    }

    companion object {

        fun readFrom(buffer: ByteBuffer): PeerInfo {
            val type = buffer.get()
            val data = ByteArray(kMaxPeerInfoSize - 1)
            buffer.get(data)
            return PeerInfo(type, data)
        }
    }
}

private class PairingPacketHeader(
        val version: Byte,
        val type: Byte,
        val payload: Int) {

    enum class Type(val value: Byte) {
        SPAKE2_MSG(0.toByte()),
        PEER_INFO(1.toByte())
    }

    fun writeTo(buffer: ByteBuffer) {
        buffer.run {
            put(version)
            put(type)
            putInt(payload)
        }

        Log.d(TAG, "write PairingPacketHeader ${toStringShort()}")
    }

    override fun toString(): String {
        return "PairingPacketHeader(${toStringShort()})"
    }

    fun toStringShort(): String {
        return "version=${version.toInt()}, type=${type.toInt()}, payload=$payload"
    }

    companion object {

        fun readFrom(buffer: ByteBuffer): PairingPacketHeader? {
            val version = buffer.get()
            val type = buffer.get()
            val payload = buffer.int

            if (version < kMinSupportedKeyHeaderVersion || version > kMaxSupportedKeyHeaderVersion) {
                Log.e(TAG, "PairingPacketHeader version mismatch (us=$kCurrentKeyHeaderVersion them=${version})")
                return null
            }
            if (type != Type.SPAKE2_MSG.value && type != Type.PEER_INFO.value) {
                Log.e(TAG, "Unknown PairingPacket type=${type}")
                return null
            }
            if (payload <= 0 || payload > kMaxPayloadSize) {
                Log.e(TAG, "header payload not within a safe payload size (size=${payload})")
                return null
            }

            val header = PairingPacketHeader(version, type, payload)
            Log.d(TAG, "read PairingPacketHeader ${header.toStringShort()}")
            return header
        }
    }
}

/**
 * Every use of the native context holds this object's lock: [destroy] frees it, and a call still
 * running in it on another thread would be reading freed memory.
 */
private class PairingContext private constructor(private var nativePtr: Long) {

    val msg: ByteArray

    init {
        val ptr = nativePtr
        msg = nativeMsg(ptr) ?: run {
            nativePtr = 0L
            nativeDestroy(ptr)
            throw IllegalStateException("PairingContext.msg is null")
        }
    }

    @Synchronized
    fun initCipher(theirMsg: ByteArray): Boolean {
        val ptr = nativePtr
        return ptr != 0L && nativeInitCipher(ptr, theirMsg)
    }

    @Synchronized
    fun encrypt(`in`: ByteArray): ByteArray? {
        val ptr = nativePtr
        return if (ptr != 0L) nativeEncrypt(ptr, `in`) else null
    }

    @Synchronized
    fun decrypt(`in`: ByteArray): ByteArray? {
        val ptr = nativePtr
        return if (ptr != 0L) nativeDecrypt(ptr, `in`) else null
    }

    @Synchronized
    fun destroy() {
        val ptr = nativePtr
        nativePtr = 0L
        if (ptr != 0L) {
            nativeDestroy(ptr)
        }
    }

    private external fun nativeMsg(nativePtr: Long): ByteArray?

    private external fun nativeInitCipher(nativePtr: Long, theirMsg: ByteArray): Boolean

    private external fun nativeEncrypt(nativePtr: Long, inbuf: ByteArray): ByteArray?

    private external fun nativeDecrypt(nativePtr: Long, inbuf: ByteArray): ByteArray?

    private external fun nativeDestroy(nativePtr: Long)

    companion object {

        fun create(password: ByteArray): PairingContext? {
            val nativePtr = nativeConstructor(true, password)
            return if (nativePtr != 0L) PairingContext(nativePtr) else null
        }

        @JvmStatic
        private external fun nativeConstructor(isClient: Boolean, password: ByteArray): Long
    }
}

@RequiresApi(Build.VERSION_CODES.R)
class AdbPairingClient(private val host: String, private val port: Int, private val pairCode: String, private val key: AdbKey) : Closeable {

    private enum class State {
        Ready,
        ExchangingMsgs,
        ExchangingPeerInfo,
        Stopped
    }

    /** Guards [socket] and [aborted] between the pairing thread and [abort]. */
    private val lock = Any()

    @Volatile
    private var socket: Socket? = null

    @Volatile
    private var aborted = false

    private lateinit var inputStream: DataInputStream
    private lateinit var outputStream: DataOutputStream

    private val peerInfo: PeerInfo = PeerInfo(PeerInfo.Type.ADB_RSA_PUB_KEY.value, key.adbPublicKey)
    private lateinit var pairingContext: PairingContext
    private var state: State = State.Ready

    fun start(): Boolean {
        setupTlsConnection()

        state = State.ExchangingMsgs

        if (!doExchangeMsgs()) {
            state = State.Stopped
            return false
        }

        state = State.ExchangingPeerInfo

        if (!doExchangePeerInfo()) {
            state = State.Stopped
            return false
        }

        state = State.Stopped
        return true
    }

    /**
     * Ends a pairing under way, from another thread: the socket it waits on is closed, and one not
     * made yet is not connected. The pairing then fails on its own thread, which [close]s it; the
     * pairing context is not touched here, as that thread may be using it.
     */
    fun abort() {
        val s = synchronized(lock) {
            aborted = true
            socket
        }
        runCatching { s?.close() }
    }

    private fun setupTlsConnection() {
        val socket = Socket()
        synchronized(lock) {
            if (aborted) {
                runCatching { socket.close() }
                throw java.io.InterruptedIOException("Pairing aborted")
            }
            this.socket = socket
        }
        socket.connect(java.net.InetSocketAddress(host, port), 5000)
        socket.soTimeout = 15000
        socket.tcpNoDelay = true

        val sslContext = key.sslContext
        val sslSocket = sslContext.socketFactory.createSocket(socket, host, port, true) as SSLSocket
        // What adbd speaks: nothing older is offered to whatever answers on this port.
        sslSocket.enabledProtocols = arrayOf("TLSv1.3")
        sslSocket.startHandshake()
        Log.d(TAG, "Handshake succeeded.")

        inputStream = DataInputStream(sslSocket.inputStream)
        outputStream = DataOutputStream(sslSocket.outputStream)

        val pairCodeBytes = pairCode.toByteArray()
        // The hidden class only where there is no public call for it, on Android 11.
        val keyMaterial = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            SSLSockets.exportKeyingMaterial(sslSocket, kExportedKeyLabel, null, kExportedKeySize)
        } else {
            Conscrypt.exportKeyingMaterial(sslSocket, kExportedKeyLabel, null, kExportedKeySize)
        }
            ?: throw IllegalStateException("The TLS session exported no keying material")
        val passwordBytes = ByteArray(pairCodeBytes.size + keyMaterial.size)
        pairCodeBytes.copyInto(passwordBytes)
        keyMaterial.copyInto(passwordBytes, pairCodeBytes.size)

        val pairingContext = try {
            PairingContext.create(passwordBytes)
        } finally {
            passwordBytes.fill(0)
        }
        checkNotNull(pairingContext) { "Unable to create PairingContext." }
        this.pairingContext = pairingContext
    }

    private fun createHeader(type: PairingPacketHeader.Type, payloadSize: Int): PairingPacketHeader {
        return PairingPacketHeader(kCurrentKeyHeaderVersion, type.value, payloadSize)
    }

    private fun readHeader(): PairingPacketHeader? {
        val bytes = ByteArray(kPairingPacketHeaderSize)
        inputStream.readFully(bytes)
        val buffer = ByteBuffer.wrap(bytes).order(ByteOrder.BIG_ENDIAN)
        return PairingPacketHeader.readFrom(buffer)
    }

    private fun writeHeader(header: PairingPacketHeader, payload: ByteArray) {
        val buffer = ByteBuffer.allocate(kPairingPacketHeaderSize).order(ByteOrder.BIG_ENDIAN)
        header.writeTo(buffer)

        outputStream.write(buffer.array())
        outputStream.write(payload)
        Log.d(TAG, "write payload, size=${payload.size}")
    }

    private fun doExchangeMsgs(): Boolean {
        val msg = pairingContext.msg
        val size = msg.size

        val ourHeader = createHeader(PairingPacketHeader.Type.SPAKE2_MSG, size)
        writeHeader(ourHeader, msg)

        val theirHeader = readHeader() ?: return false
        if (theirHeader.type != PairingPacketHeader.Type.SPAKE2_MSG.value) return false
        if (theirHeader.payload < 0 || theirHeader.payload > kMaxPayloadSize) return false

        val theirMessage = ByteArray(theirHeader.payload)
        inputStream.readFully(theirMessage)

        if (!pairingContext.initCipher(theirMessage)) return false
        return true
    }

    private fun doExchangePeerInfo(): Boolean {
        val buf = ByteBuffer.allocate(kMaxPeerInfoSize).order(ByteOrder.BIG_ENDIAN)
        peerInfo.writeTo(buf)

        val outbuf = pairingContext.encrypt(buf.array()) ?: return false

        val ourHeader = createHeader(PairingPacketHeader.Type.PEER_INFO, outbuf.size)
        writeHeader(ourHeader, outbuf)

        val theirHeader = readHeader() ?: return false
        if (theirHeader.type != PairingPacketHeader.Type.PEER_INFO.value) return false
        if (theirHeader.payload < 0 || theirHeader.payload > kMaxPayloadSize) return false

        val theirMessage = ByteArray(theirHeader.payload)
        inputStream.readFully(theirMessage)

        val decrypted = pairingContext.decrypt(theirMessage) ?: throw AdbInvalidPairingCodeException()
        if (decrypted.size != kMaxPeerInfoSize) {
            Log.e(TAG, "Got size=${decrypted.size} PeerInfo.size=$kMaxPeerInfoSize")
            return false
        }
        val theirPeerInfo = PeerInfo.readFrom(ByteBuffer.wrap(decrypted))
        Log.d(TAG, theirPeerInfo.toString())
        return true
    }

    /** Only on the thread that ran [start], once it is done: for another thread, see [abort]. */
    override fun close() {
        if (::inputStream.isInitialized) {
            try { inputStream.close() } catch (_: Throwable) {}
        }
        if (::outputStream.isInitialized) {
            try { outputStream.close() } catch (_: Throwable) {}
        }
        socket?.let { try { it.close() } catch (_: Exception) {} }

        if (::pairingContext.isInitialized) {
            pairingContext.destroy()
        }
    }

    companion object {
        private const val kMaxPayloadSize = 16 * 1024

        init {
            System.loadLibrary("adb")
        }
    }
}

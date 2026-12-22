package moe.shizuku.manager.adb

import android.util.Log
import moe.shizuku.manager.adb.AdbProtocol.ADB_AUTH_RSAPUBLICKEY
import moe.shizuku.manager.adb.AdbProtocol.ADB_AUTH_SIGNATURE
import moe.shizuku.manager.adb.AdbProtocol.ADB_AUTH_TOKEN
import moe.shizuku.manager.adb.AdbProtocol.A_AUTH
import moe.shizuku.manager.adb.AdbProtocol.A_CLSE
import moe.shizuku.manager.adb.AdbProtocol.A_CNXN
import moe.shizuku.manager.adb.AdbProtocol.A_MAXDATA
import moe.shizuku.manager.adb.AdbProtocol.A_OKAY
import moe.shizuku.manager.adb.AdbProtocol.A_OPEN
import moe.shizuku.manager.adb.AdbProtocol.A_STLS
import moe.shizuku.manager.adb.AdbProtocol.A_STLS_VERSION
import moe.shizuku.manager.adb.AdbProtocol.A_VERSION
import moe.shizuku.manager.adb.AdbProtocol.A_WRTE
import moe.shizuku.manager.ktx.logd
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import rikka.core.util.BuildUtils
import java.io.Closeable
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicBoolean
import javax.net.ssl.SSLProtocolException
import javax.net.ssl.SSLSocket

private const val TAG = "AdbClient"

private const val SOCKET_TIMEOUT_MS = 15_000
private const val MAX_PACKET_DATA = 1024 * 1024

/**
 * [requireTls]: for a wireless debugging port, whose adbd always asks for TLS. A peer there that
 * answers with A_AUTH instead is not adbd, and would get the key's signature of whatever it
 * sent: only the legacy TCP port (adb tcpip) is let to authenticate that way.
 */
class AdbClient(
    private val host: String,
    private val port: Int,
    private val key: AdbKey,
    private val requireTls: Boolean = true,
) : Closeable {

    @Volatile
    private var socket: Socket? = null

    @Volatile
    private var aborted = false
    private var plainInputStream: DataInputStream? = null
    private var plainOutputStream: DataOutputStream? = null

    private var useTls = false

    private var tlsSocket: SSLSocket? = null
    private var tlsInputStream: DataInputStream? = null
    private var tlsOutputStream: DataOutputStream? = null

    private val inputStream get() = checkNotNull(if (useTls) tlsInputStream else plainInputStream) { "Not connected" }
    private val outputStream get() = checkNotNull(if (useTls) tlsOutputStream else plainOutputStream) { "Not connected" }

    fun connect() {
        // A second connect starts over: the streams of the first are closed, and TLS is not
        // assumed for a connection that has not asked for it yet.
        close()
        useTls = false

        // Timeouts, or a peer that stops answering holds the start forever.
        val newSocket = Socket()
        socket = newSocket
        if (aborted) {
            newSocket.close()
            throw IOException("Aborted")
        }
        newSocket.connect(InetSocketAddress(host, port), 5000)
        newSocket.soTimeout = SOCKET_TIMEOUT_MS
        newSocket.tcpNoDelay = true
        plainInputStream = DataInputStream(newSocket.getInputStream())
        plainOutputStream = DataOutputStream(newSocket.getOutputStream())

        write(A_CNXN, A_VERSION, A_MAXDATA, "host::")

        var message = read()
        if (requireTls && message.command != A_STLS) {
            throw SSLProtocolException("The peer did not ask for TLS (command ${message.command})")
        }
        if (message.command == A_STLS) {
            if (!BuildUtils.atLeast29) {
                error("Connect to adb with TLS is not supported before Android 9")
            }
            write(A_STLS, A_STLS_VERSION, 0)

            val sslContext = key.sslContext
            val sslSocket = sslContext.socketFactory.createSocket(newSocket, host, port, true) as SSLSocket
            sslSocket.soTimeout = SOCKET_TIMEOUT_MS
            // What adbd speaks: nothing older is offered to whatever answers on this port.
            sslSocket.enabledProtocols = arrayOf("TLSv1.3")
            sslSocket.startHandshake()
            Log.d(TAG, "Handshake succeeded.")

            tlsSocket = sslSocket
            tlsInputStream = DataInputStream(sslSocket.inputStream)
            tlsOutputStream = DataOutputStream(sslSocket.outputStream)
            useTls = true

            message = read()
        } else if (message.command == A_AUTH) {
            if (message.arg0 != ADB_AUTH_TOKEN) error("not A_AUTH ADB_AUTH_TOKEN")
            write(A_AUTH, ADB_AUTH_SIGNATURE, 0, key.sign(message.data))

            message = read()
            if (message.command != A_CNXN) {
                write(A_AUTH, ADB_AUTH_RSAPUBLICKEY, 0, key.adbPublicKey)
                message = read()
            }
        }

        if (message.command != A_CNXN) error("not A_CNXN")
    }

    /**
     * Runs [block], which connects and runs a command, and closes this client. Ended once
     * [limitMs] has passed, or when the caller is cancelled: what answers on the port may not be
     * adbd, and one that sends a byte now and then keeps every single read from timing out. The
     * calls in [block] block on the socket, so it is closed under them.
     */
    suspend fun <T> runWithin(limitMs: Long, block: () -> T): T = coroutineScope {
        val expired = AtomicBoolean()
        // Undispatched, so that it is there to close the socket before the block begins.
        val guard = launch(Dispatchers.Default, CoroutineStart.UNDISPATCHED) {
            try {
                delay(limitMs)
                expired.set(true)
            } finally {
                abort()
            }
        }
        try {
            withContext(Dispatchers.IO) { block() }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            throw if (expired.get()) IOException("port $port: not done after $limitMs ms", e) else e
        } finally {
            guard.cancel()
            close()
        }
    }

    /**
     * Runs [command], giving its output to [listener]. At most [maxOutput] bytes of output: what
     * answers on the port may not be adbd, and could otherwise send it without end. The time it
     * takes is limited by [runWithin].
     */
    fun shellCommand(
        command: String,
        maxOutput: Int = 256 * 1024,
        stdin: ByteArray? = null,
        listener: ((ByteArray) -> Unit)?
    ) {
        val localId = 1
        var output = 0L
        write(A_OPEN, localId, 0, "shell:$command")

        var message = read()
        when (message.command) {
            A_OKAY -> {
                // A command's shell is not a terminal: what is written here is its stdin.
                if (stdin != null) write(A_WRTE, localId, message.arg0, stdin)
                while (true) {
                    message = read()
                    val remoteId = message.arg0
                    if (message.command == A_WRTE) {
                        output += message.data_length
                        if (output > maxOutput) {
                            throw IOException("more than $maxOutput bytes of output")
                        }
                        if (message.data_length > 0) {
                            listener?.invoke(message.data!!)
                        }
                        write(A_OKAY, localId, remoteId)
                    } else if (message.command == A_CLSE) {
                        write(A_CLSE, localId, remoteId)
                        break
                    } else if (message.command == A_OKAY) {
                        // adbd took what was written to stdin.
                    } else {
                        error("not A_WRTE or A_CLSE")
                    }
                }
            }
            A_CLSE -> {
                val remoteId = message.arg0
                write(A_CLSE, localId, remoteId)
            }
            else -> {
                error("not A_OKAY or A_CLSE")
            }
        }
    }

    private fun write(command: Int, arg0: Int, arg1: Int, data: ByteArray? = null) = write(AdbMessage(command, arg0, arg1, data))

    private fun write(command: Int, arg0: Int, arg1: Int, data: String) = write(AdbMessage(command, arg0, arg1, data))

    private fun write(message: AdbMessage) {
        outputStream.write(message.toByteArray())
        outputStream.flush()
        Log.d(TAG, "write ${message.toStringShort()}")
    }

    private fun read(): AdbMessage {
        val buffer = ByteBuffer.allocate(AdbMessage.HEADER_LENGTH).order(ByteOrder.LITTLE_ENDIAN)

        inputStream.readFully(buffer.array(), 0, 24)

        val command = buffer.int
        val arg0 = buffer.int
        val arg1 = buffer.int
        val dataLength = buffer.int
        val checksum = buffer.int
        val magic = buffer.int
        // Checked before anything is allocated: the length is the peer's word, and a bad one
        // asked for any amount of memory.
        require(command == (magic xor -0x1)) {
            "bad message header: cmd=$command magic=$magic"
        }
        require(dataLength in 0..MAX_PACKET_DATA) {
            "invalid adb payload length: $dataLength"
        }
        val data = ByteArray(dataLength)
        if (dataLength > 0) {
            inputStream.readFully(data, 0, dataLength)
        }
        val message = AdbMessage(command, arg0, arg1, dataLength, checksum, magic, data)
        message.validateOrThrow()
        Log.d(TAG, "read ${message.toStringShort()}")
        return message
    }

    /**
     * Ends a [connect] or command that is blocked on the socket, from another thread: closing the
     * socket under it makes the blocked call throw. Nothing else may be done with this client after.
     */
    fun abort() {
        aborted = true
        runCatching { socket?.close() }
    }

    override fun close() {
        runCatching { plainInputStream?.close() }
        plainInputStream = null
        runCatching { plainOutputStream?.close() }
        plainOutputStream = null
        runCatching { socket?.close() }
        socket = null

        runCatching { tlsInputStream?.close() }
        tlsInputStream = null
        runCatching { tlsOutputStream?.close() }
        tlsOutputStream = null
        runCatching { tlsSocket?.close() }
        tlsSocket = null
        useTls = false
    }
}

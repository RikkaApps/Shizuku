package moe.shizuku.manager.adb

import android.util.Log
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.runBlocking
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
import rikka.core.util.BuildUtils
import java.io.Closeable
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.IOException
import java.net.ConnectException
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.SSLSocket

private const val TAG = "AdbClient"

open class AdbLoopbackException(message: String, cause: Throwable? = null) : IOException(message, cause)
class AdbPortClosedException(host: String, port: Int, cause: Throwable? = null) :
    AdbLoopbackException("Port closed: $host:$port", cause)
class AdbAuthDeniedException(message: String = "ADB authorization denied", cause: Throwable? = null) :
    AdbLoopbackException(message, cause)
class AdbAuthTimeoutException(message: String = "ADB authorization timed out", cause: Throwable? = null) :
    AdbLoopbackException(message, cause)

class AdbClient(
    private val host: String,
    private val port: Int,
    private val key: AdbKey,
    private val connectTimeoutMs: Int = 5_000,
    private val handshakeTimeoutMs: Int = 10_000,
    private val authWaitTimeoutMs: Int = 60_000
) : Closeable {

    private lateinit var socket: Socket
    private lateinit var plainInputStream: DataInputStream
    private lateinit var plainOutputStream: DataOutputStream

    private var useTls = false

    private lateinit var tlsSocket: SSLSocket
    private lateinit var tlsInputStream: DataInputStream
    private lateinit var tlsOutputStream: DataOutputStream

    private val inputStream get() = if (useTls) tlsInputStream else plainInputStream
    private val outputStream get() = if (useTls) tlsOutputStream else plainOutputStream

    private val writeLock = Any()
    private val nextLocalId = AtomicInteger(1)
    private val streamChannels = ConcurrentHashMap<Int, Channel<AdbMessage>>()
    private val closed = AtomicBoolean(false)
    private val readerStarted = AtomicBoolean(false)
    @Volatile
    private var readerThread: Thread? = null

    val isConnected: Boolean
        get() = !closed.get() && ::socket.isInitialized && socket.isConnected && !socket.isClosed

    fun connect(onWaitingAuth: (() -> Unit)? = null) {
        try {
            socket = Socket()
            socket.tcpNoDelay = true
            socket.keepAlive = true
            socket.connect(InetSocketAddress(host, port), connectTimeoutMs)
            socket.soTimeout = handshakeTimeoutMs
        } catch (e: ConnectException) {
            throw AdbPortClosedException(host, port, e)
        } catch (e: SocketTimeoutException) {
            throw AdbPortClosedException(host, port, e)
        }

        plainInputStream = DataInputStream(socket.getInputStream())
        plainOutputStream = DataOutputStream(socket.getOutputStream())

        write(A_CNXN, A_VERSION, A_MAXDATA, "host::")

        var message = read()
        if (message.command == A_STLS) {
            if (!BuildUtils.atLeast29) {
                error("Connect to adb with TLS is not supported before Android 9")
            }
            write(A_STLS, A_STLS_VERSION, 0)

            val sslContext = key.sslContext
            tlsSocket = sslContext.socketFactory.createSocket(socket, host, port, true) as SSLSocket
            tlsSocket.soTimeout = handshakeTimeoutMs
            tlsSocket.startHandshake()
            Log.d(TAG, "Handshake succeeded.")

            tlsInputStream = DataInputStream(tlsSocket.inputStream)
            tlsOutputStream = DataOutputStream(tlsSocket.outputStream)
            useTls = true

            message = read()
        } else if (message.command == A_AUTH) {
            if (message.command != A_AUTH || message.arg0 != ADB_AUTH_TOKEN) {
                error("not A_AUTH ADB_AUTH_TOKEN")
            }
            write(A_AUTH, ADB_AUTH_SIGNATURE, 0, key.sign(message.data))

            message = read()
            if (message.command != A_CNXN) {
                onWaitingAuth?.invoke()
                setReadTimeout(authWaitTimeoutMs)
                write(A_AUTH, ADB_AUTH_RSAPUBLICKEY, 0, key.adbPublicKey)
                message = try {
                    read()
                } catch (e: SocketTimeoutException) {
                    close()
                    throw AdbAuthTimeoutException(cause = e)
                } catch (e: EOFException) {
                    close()
                    throw AdbAuthDeniedException(cause = e)
                }
            }
        }

        if (message.command != A_CNXN) {
            close()
            throw AdbAuthDeniedException("Unexpected response command: ${message.command}")
        }

        // Disable read timeout once connected so idle blocking read uses 0% CPU.
        setReadTimeout(0)
    }

    /**
     * Starts a dedicated single-reader thread that blocks on the socket with 0% CPU
     * when idle, demultiplexing responses by localId and invoking [onDisconnect]
     * immediately when the kernel delivers EOF / FIN / RST.
     */
    fun startReaderLoop(onDisconnect: (Throwable?) -> Unit) {
        if (!readerStarted.compareAndSet(false, true)) return
        val thread = Thread({
            var disconnectCause: Throwable? = null
            try {
                while (!closed.get()) {
                    val message = read()
                    val localId = message.arg1
                    val channel = streamChannels[localId]
                    if (channel != null) {
                        channel.trySend(message)
                    } else {
                        Log.d(TAG, "Ignoring message for closed/unknown stream localId=$localId: ${message.toStringShort()}")
                    }
                }
            } catch (e: Throwable) {
                if (!closed.get()) {
                    disconnectCause = e
                }
            } finally {
                closed.set(true)
                streamChannels.values.forEach { it.close(disconnectCause) }
                streamChannels.clear()
                close()
                onDisconnect(disconnectCause)
            }
        }, "AdbLoopbackReader-$port")
        thread.isDaemon = true
        readerThread = thread
        thread.start()
    }

    fun shellCommand(command: String, listener: ((ByteArray) -> Unit)?) {
        val localId = nextLocalId.getAndIncrement()
        if (readerStarted.get()) {
            val channel = Channel<AdbMessage>(Channel.UNLIMITED)
            streamChannels[localId] = channel
            try {
                write(A_OPEN, localId, 0, "shell:$command")
                runBlocking {
                    var message = channel.receive()
                    when (message.command) {
                        A_OKAY -> {
                            while (true) {
                                message = channel.receive()
                                val remoteId = message.arg0
                                if (message.command == A_WRTE) {
                                    if (message.data_length > 0) {
                                        listener?.invoke(message.data!!)
                                    }
                                    write(A_OKAY, localId, remoteId)
                                } else if (message.command == A_CLSE) {
                                    write(A_CLSE, localId, remoteId)
                                    break
                                } else {
                                    error("not A_WRTE or A_CLSE")
                                }
                            }
                        }
                        A_CLSE -> {
                            write(A_CLSE, localId, message.arg0)
                        }
                        else -> {
                            error("not A_OKAY or A_CLSE")
                        }
                    }
                }
            } finally {
                streamChannels.remove(localId)
                channel.close()
            }
            return
        }

        // Legacy synchronous mode (when reader loop is not started)
        write(A_OPEN, localId, 0, "shell:$command")

        var message = read()
        when (message.command) {
            A_OKAY -> {
                while (true) {
                    message = read()
                    val remoteId = message.arg0
                    if (message.command == A_WRTE) {
                        if (message.data_length > 0) {
                            listener?.invoke(message.data!!)
                        }
                        write(A_OKAY, localId, remoteId)
                    } else if (message.command == A_CLSE) {
                        write(A_CLSE, localId, remoteId)
                        break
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

    private fun setReadTimeout(timeoutMs: Int) {
        try {
            if (useTls && ::tlsSocket.isInitialized) {
                tlsSocket.soTimeout = timeoutMs
            } else if (::socket.isInitialized) {
                socket.soTimeout = timeoutMs
            }
        } catch (_: Throwable) {
        }
    }

    private fun write(command: Int, arg0: Int, arg1: Int, data: ByteArray? = null) =
        write(AdbMessage(command, arg0, arg1, data))

    private fun write(command: Int, arg0: Int, arg1: Int, data: String) =
        write(AdbMessage(command, arg0, arg1, data))

    private fun write(message: AdbMessage) {
        synchronized(writeLock) {
            outputStream.write(message.toByteArray())
            outputStream.flush()
            Log.d(TAG, "write ${message.toStringShort()}")
        }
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
        val data: ByteArray?
        if (dataLength >= 0) {
            data = ByteArray(dataLength)
            inputStream.readFully(data, 0, dataLength)
        } else {
            data = null
        }
        val message = AdbMessage(command, arg0, arg1, dataLength, checksum, magic, data)
        message.validateOrThrow()
        Log.d(TAG, "read ${message.toStringShort()}")
        return message
    }

    override fun close() {
        closed.set(true)
        try {
            if (::plainInputStream.isInitialized) plainInputStream.close()
        } catch (_: Throwable) {
        }
        try {
            if (::plainOutputStream.isInitialized) plainOutputStream.close()
        } catch (_: Throwable) {
        }
        try {
            if (::socket.isInitialized) socket.close()
        } catch (_: Exception) {
        }

        if (useTls) {
            try {
                if (::tlsInputStream.isInitialized) tlsInputStream.close()
            } catch (_: Throwable) {
            }
            try {
                if (::tlsOutputStream.isInitialized) tlsOutputStream.close()
            } catch (_: Throwable) {
            }
            try {
                if (::tlsSocket.isInitialized) tlsSocket.close()
            } catch (_: Exception) {
            }
        }
    }
}
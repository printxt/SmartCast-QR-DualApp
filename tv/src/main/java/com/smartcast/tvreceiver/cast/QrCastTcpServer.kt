package com.smartcast.tvreceiver.cast

import android.util.Log
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.atomic.AtomicBoolean

interface QrCastServerListener {
    fun onClientConnected(clientIp: String)
    fun onVideoMetadata(metadata: StreamProtocol.VideoMetadata)
    fun onH264Config(csdBytes: ByteArray)
    fun onH264Frame(nalBytes: ByteArray, ptsUs: Long, flags: Int)
    fun onClientDisconnected(reason: String)
    fun onQrCastLog(message: String)
}

/**
 * Low-latency TCP receiver accepting authenticated H.264 screen-cast streams
 * from the SmartCast Phone Sender app.
 */
class QrCastTcpServer(
    private val expectedToken: String,
    private val listener: QrCastServerListener,
    private val preferredPort: Int = StreamProtocol.DEFAULT_PORT
) {
    private val running = AtomicBoolean(false)
    private var serverSocket: ServerSocket? = null
    private var acceptThread: Thread? = null

    @Volatile
    private var activeClient: Socket? = null

    @Volatile
    var actualPort: Int = preferredPort
        private set

    fun start(): Int {
        if (running.get()) return actualPort
        var socket: ServerSocket? = null
        var boundPort = preferredPort
        for (port in preferredPort..(preferredPort + 10)) {
            try {
                socket = ServerSocket(port).apply {
                    reuseAddress = true
                    receiveBufferSize = 256 * 1024
                }
                boundPort = port
                break
            } catch (_: Exception) {
            }
        }
        if (socket == null) {
            socket = ServerSocket(0).apply { reuseAddress = true }
            boundPort = socket.localPort
        }
        actualPort = boundPort
        serverSocket = socket
        running.set(true)

        acceptThread = Thread({
            while (running.get()) {
                try {
                    val client = socket.accept()
                    client.tcpNoDelay = true
                    client.soTimeout = 15_000
                    // Single active sender session: close any stale previous socket
                    activeClient?.let { old ->
                        try {
                            old.close()
                        } catch (_: Exception) {
                        }
                    }
                    activeClient = client
                    Thread({ handleClient(client) }, "SmartCast-QR-Client").apply {
                        isDaemon = true
                        start()
                    }
                } catch (e: Exception) {
                    if (running.get()) Log.w(TAG, "Accept error: ${e.message}")
                }
            }
        }, "SmartCast-QR-Accept").apply {
            isDaemon = true
            start()
        }

        listener.onQrCastLog("扫码直连服务已就绪 (TCP 端口 $actualPort)")
        return actualPort
    }

    fun stop() {
        if (!running.compareAndSet(true, false)) return
        try {
            activeClient?.close()
        } catch (_: Exception) {
        }
        activeClient = null
        try {
            serverSocket?.close()
        } catch (_: Exception) {
        }
        serverSocket = null
    }

    private fun handleClient(socket: Socket) {
        val clientIp = socket.inetAddress?.hostAddress ?: "unknown"
        var authenticated = false
        var disconnectReason = "连接已断开"

        socket.use { s ->
            try {
                val input = DataInputStream(BufferedInputStream(s.getInputStream(), 64 * 1024))
                val output = DataOutputStream(BufferedOutputStream(s.getOutputStream(), 8 * 1024))

                // First packet must be TYPE_AUTH matching the QR pairing token
                val authPacket = StreamProtocol.readPacket(input)
                if (authPacket.type != StreamProtocol.TYPE_AUTH) {
                    StreamProtocol.writePacket(output, StreamProtocol.TYPE_AUTH_ERR, byteArrayOf(1))
                    disconnectReason = "配对协议错误"
                    return
                }
                val receivedToken = String(authPacket.payload, Charsets.UTF_8).trim()
                if (receivedToken != expectedToken) {
                    StreamProtocol.writePacket(output, StreamProtocol.TYPE_AUTH_ERR, byteArrayOf(2))
                    disconnectReason = "配对码不匹配"
                    listener.onQrCastLog("拒绝未授权连接: $clientIp")
                    return
                }

                StreamProtocol.writePacket(output, StreamProtocol.TYPE_AUTH_OK, byteArrayOf(0))
                authenticated = true
                listener.onClientConnected(clientIp)

                while (running.get()) {
                    val packet = StreamProtocol.readPacket(input)
                    when (packet.type) {
                        StreamProtocol.TYPE_METADATA -> {
                            val meta = StreamProtocol.parseMetadata(packet.payload)
                            listener.onVideoMetadata(meta)
                        }
                        StreamProtocol.TYPE_H264_CONFIG -> {
                            listener.onH264Config(packet.payload)
                        }
                        StreamProtocol.TYPE_H264_FRAME -> {
                            if (packet.payload.size > 12) {
                                val frameIn = DataInputStream(packet.payload.inputStream())
                                val ptsUs = frameIn.readLong()
                                val flags = frameIn.readInt()
                                val nalLen = packet.payload.size - 12
                                val nalBytes = ByteArray(nalLen)
                                frameIn.readFully(nalBytes)
                                listener.onH264Frame(nalBytes, ptsUs, flags)
                            }
                        }
                        StreamProtocol.TYPE_PING -> {
                            StreamProtocol.writePacket(output, StreamProtocol.TYPE_PONG)
                        }
                        StreamProtocol.TYPE_STOP -> {
                            disconnectReason = "手机端已停止投屏"
                            break
                        }
                    }
                }
            } catch (e: Exception) {
                Log.d(TAG, "Client closed: ${e.message}")
                disconnectReason = "连接中断"
            } finally {
                if (activeClient === socket) {
                    activeClient = null
                }
                if (authenticated) {
                    listener.onClientDisconnected(disconnectReason)
                }
            }
        }
    }

    companion object {
        private const val TAG = "QrCastTcpServer"
    }
}

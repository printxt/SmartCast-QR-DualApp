package com.smartcast.tvreceiver.dlna

import android.content.Context
import android.net.wifi.WifiManager
import android.util.Log
import com.smartcast.tvreceiver.util.NetworkUtils
import java.net.DatagramPacket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.MulticastSocket
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Lightweight SSDP multicast discovery server (239.255.255.250:1900).
 * Responds to M-SEARCH requests and broadcasts periodic ssdp:alive / ssdp:byebye notices.
 */
class SsdpService(
    private val context: Context,
    private val uuid: String,
    private val httpPort: Int,
    private val onLog: (String) -> Unit
) {
    private val running = AtomicBoolean(false)
    private var multicastSocket: MulticastSocket? = null
    private var multicastLock: WifiManager.MulticastLock? = null
    private var listenThread: Thread? = null
    private var notifyThread: Thread? = null

    private val advertisedTargets = listOf(
        "upnp:rootdevice",
        "uuid:$uuid",
        UpnpXmlBuilder.DEVICE_TYPE,
        UpnpXmlBuilder.AV_TRANSPORT_TYPE,
        UpnpXmlBuilder.RENDERING_CONTROL_TYPE,
        UpnpXmlBuilder.CONNECTION_MANAGER_TYPE
    )

    fun start() {
        if (!running.compareAndSet(false, true)) return

        try {
            val wifiManager = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            multicastLock = wifiManager?.createMulticastLock("SmartCastTV_SSDP")?.apply {
                setReferenceCounted(false)
                acquire()
            }

            val group = InetAddress.getByName(SSDP_ADDRESS)
            val nif = NetworkUtils.findMulticastInterface()
            val socket = MulticastSocket(null).apply {
                reuseAddress = true
                soTimeout = 1500
                bind(InetSocketAddress(SSDP_PORT))
                if (nif != null) {
                    joinGroup(InetSocketAddress(group, SSDP_PORT), nif)
                } else {
                    @Suppress("DEPRECATION")
                    joinGroup(group)
                }
            }
            multicastSocket = socket

            listenThread = Thread({ listenLoop(socket) }, "SmartCast-SSDP-Listen").apply {
                isDaemon = true
                start()
            }

            notifyThread = Thread({ notifyLoop(socket, group) }, "SmartCast-SSDP-Notify").apply {
                isDaemon = true
                start()
            }

            onLog("SSDP 组播已启动 ($SSDP_ADDRESS:$SSDP_PORT)")
        } catch (e: Exception) {
            Log.e(TAG, "Failed to start SSDP", e)
            onLog("SSDP 启动失败: ${e.message}")
            stop()
        }
    }

    fun stop() {
        if (!running.compareAndSet(true, false)) return
        val socket = multicastSocket
        if (socket != null && !socket.isClosed) {
            try {
                val group = InetAddress.getByName(SSDP_ADDRESS)
                sendNotifyAll(socket, group, nts = "ssdp:byebye")
            } catch (_: Exception) {
            }
            try {
                socket.close()
            } catch (_: Exception) {
            }
        }
        multicastSocket = null
        try {
            multicastLock?.takeIf { it.isHeld }?.release()
        } catch (_: Exception) {
        }
        multicastLock = null
    }

    private fun listenLoop(socket: MulticastSocket) {
        val buf = ByteArray(4096)
        while (running.get()) {
            try {
                val packet = DatagramPacket(buf, buf.size)
                socket.receive(packet)
                val msg = String(packet.data, 0, packet.length, Charsets.UTF_8)
                if (msg.startsWith("M-SEARCH", ignoreCase = true)) {
                    handleMSearch(socket, msg, packet.address, packet.port)
                }
            } catch (_: java.net.SocketTimeoutException) {
                // Loop check
            } catch (e: Exception) {
                if (running.get()) {
                    Log.w(TAG, "SSDP receive error: ${e.message}")
                }
            }
        }
    }

    private fun handleMSearch(socket: MulticastSocket, message: String, senderAddr: InetAddress, senderPort: Int) {
        val stLine = message.lineSequence().firstOrNull {
            it.startsWith("ST:", ignoreCase = true)
        } ?: return
        val st = stLine.substringAfter(":").trim()
        val ip = NetworkUtils.getLocalIpv4Address()
        val location = "http://$ip:$httpPort/device.xml"

        val targetsToReply = if (st.equals("ssdp:all", ignoreCase = true)) {
            advertisedTargets
        } else {
            advertisedTargets.filter { it.equals(st, ignoreCase = true) }
        }

        for (target in targetsToReply) {
            val usn = if (target.startsWith("uuid:")) target else "uuid:$uuid::$target"
            val response = buildString {
                append("HTTP/1.1 200 OK\r\n")
                append("CACHE-CONTROL: max-age=1800\r\n")
                append("EXT:\r\n")
                append("LOCATION: ").append(location).append("\r\n")
                append("SERVER: Android/SmartCastTV UPnP/1.0\r\n")
                append("ST: ").append(target).append("\r\n")
                append("USN: ").append(usn).append("\r\n")
                append("\r\n")
            }
            val bytes = response.toByteArray(Charsets.UTF_8)
            try {
                socket.send(DatagramPacket(bytes, bytes.size, senderAddr, senderPort))
            } catch (_: Exception) {
            }
        }
    }

    private fun notifyLoop(socket: MulticastSocket, group: InetAddress) {
        while (running.get()) {
            try {
                sendNotifyAll(socket, group, nts = "ssdp:alive")
                Thread.sleep(30_000L)
            } catch (_: InterruptedException) {
                break
            } catch (_: Exception) {
            }
        }
    }

    private fun sendNotifyAll(socket: MulticastSocket, group: InetAddress, nts: String) {
        val ip = NetworkUtils.getLocalIpv4Address()
        val location = "http://$ip:$httpPort/device.xml"
        for (target in advertisedTargets) {
            val usn = if (target.startsWith("uuid:")) target else "uuid:$uuid::$target"
            val msg = buildString {
                append("NOTIFY * HTTP/1.1\r\n")
                append("HOST: ").append(SSDP_ADDRESS).append(":").append(SSDP_PORT).append("\r\n")
                append("CACHE-CONTROL: max-age=1800\r\n")
                append("LOCATION: ").append(location).append("\r\n")
                append("NT: ").append(target).append("\r\n")
                append("NTS: ").append(nts).append("\r\n")
                append("SERVER: Android/SmartCastTV UPnP/1.0\r\n")
                append("USN: ").append(usn).append("\r\n")
                append("\r\n")
            }
            val bytes = msg.toByteArray(Charsets.UTF_8)
            try {
                socket.send(DatagramPacket(bytes, bytes.size, group, SSDP_PORT))
            } catch (_: Exception) {
            }
        }
    }

    companion object {
        private const val TAG = "SsdpService"
        private const val SSDP_ADDRESS = "239.255.255.250"
        private const val SSDP_PORT = 1900
    }
}

package com.smartcast.tvreceiver.dlna

import android.content.Context
import com.smartcast.tvreceiver.util.NetworkUtils

/**
 * Coordinates the DLNA HTTP/SOAP server and SSDP multicast discovery service.
 */
class DlnaRendererManager(
    private val context: Context,
    private val uuid: String,
    private val deviceNameProvider: () -> String,
    private val listener: DlnaControlListener
) {
    private var httpServer: DlnaHttpServer? = null
    private var ssdpService: SsdpService? = null

    @Volatile
    var isRunning: Boolean = false
        private set

    val endpointUrl: String
        get() {
            val port = httpServer?.actualPort ?: DlnaHttpServer.DEFAULT_PORT
            return "http://${NetworkUtils.getLocalIpv4Address()}:$port/device.xml"
        }

    fun start() {
        if (isRunning) return
        val server = DlnaHttpServer(
            uuid = uuid,
            deviceNameProvider = deviceNameProvider,
            listener = listener
        )
        val port = server.start()
        httpServer = server

        val ssdp = SsdpService(
            context = context,
            uuid = uuid,
            httpPort = port,
            onLog = { listener.onDlnaLog(it) }
        )
        ssdp.start()
        ssdpService = ssdp
        isRunning = true
        listener.onDlnaLog("DLNA DMR 已就绪 (端口 $port)")
    }

    fun stop() {
        if (!isRunning) return
        ssdpService?.stop()
        ssdpService = null
        httpServer?.stop()
        httpServer = null
        isRunning = false
        listener.onDlnaLog("DLNA DMR 已停止")
    }

    fun restart() {
        stop()
        start()
    }
}

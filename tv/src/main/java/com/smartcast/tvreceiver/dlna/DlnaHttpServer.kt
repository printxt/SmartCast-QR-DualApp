package com.smartcast.tvreceiver.dlna

import android.util.Log
import com.smartcast.tvreceiver.model.PlaybackState
import java.io.BufferedInputStream
import java.io.OutputStream
import java.net.ServerSocket
import java.net.Socket
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Callback interface bridging DLNA SOAP actions to the TV playback engine.
 */
interface DlnaControlListener {
    fun onSetTransportUri(uri: String, title: String, metadata: String)
    fun onPlay()
    fun onPause()
    fun onStop()
    fun onSeek(positionMs: Long)
    fun onSetVolume(volumePercent: Int)
    fun onSetMute(muted: Boolean)
    fun getPlaybackState(): PlaybackState
    fun getPositionMs(): Long
    fun getDurationMs(): Long
    fun getVolumePercent(): Int
    fun isMuted(): Boolean
    fun onDlnaLog(message: String)
}

/**
 * Zero-dependency embedded HTTP/1.1 server handling UPnP device/SCPD XMLs,
 * SOAP control requests (AVTransport / RenderingControl / ConnectionManager),
 * and basic GENA SUBSCRIBE/UNSUBSCRIBE requests.
 */
class DlnaHttpServer(
    private val uuid: String,
    private val deviceNameProvider: () -> String,
    private val listener: DlnaControlListener,
    preferredPort: Int = DEFAULT_PORT
) {
    private val running = AtomicBoolean(false)
    private var serverSocket: ServerSocket? = null
    private val executor = Executors.newCachedThreadPool()

    @Volatile
    var actualPort: Int = preferredPort
        private set

    @Volatile
    private var currentUri: String = ""

    @Volatile
    private var currentMetadata: String = ""

    fun start(): Int {
        if (running.get()) return actualPort
        var socket: ServerSocket? = null
        var boundPort = actualPort
        for (port in actualPort..(actualPort + 15)) {
            try {
                socket = ServerSocket(port).apply { reuseAddress = true }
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

        executor.execute {
            while (running.get()) {
                try {
                    val client = socket.accept()
                    executor.execute { handleClient(client) }
                } catch (e: Exception) {
                    if (running.get()) Log.w(TAG, "Accept error: ${e.message}")
                }
            }
        }
        return actualPort
    }

    fun stop() {
        if (!running.compareAndSet(true, false)) return
        try {
            serverSocket?.close()
        } catch (_: Exception) {
        }
        serverSocket = null
        executor.shutdownNow()
    }

    private fun handleClient(socket: Socket) {
        socket.use { s ->
            s.soTimeout = 8000
            try {
                val input = BufferedInputStream(s.getInputStream())
                val output = s.getOutputStream()

                val requestLine = readLine(input) ?: return
                val parts = requestLine.split(" ")
                if (parts.size < 2) return
                val method = parts[0].uppercase()
                val path = parts[1].substringBefore("?")

                val headers = mutableMapOf<String, String>()
                while (true) {
                    val line = readLine(input) ?: break
                    if (line.isEmpty()) break
                    val idx = line.indexOf(":")
                    if (idx > 0) {
                        headers[line.substring(0, idx).trim().lowercase()] =
                            line.substring(idx + 1).trim()
                    }
                }

                val contentLength = headers["content-length"]?.toIntOrNull() ?: 0
                val body = if (contentLength > 0 && contentLength < 1024 * 1024) {
                    val buf = ByteArray(contentLength)
                    var read = 0
                    while (read < contentLength) {
                        val n = input.read(buf, read, contentLength - read)
                        if (n <= 0) break
                        read += n
                    }
                    String(buf, 0, read, Charsets.UTF_8)
                } else {
                    ""
                }

                when (method) {
                    "GET", "HEAD" -> handleGet(path, method == "HEAD", output)
                    "POST" -> handlePost(path, headers["soapaction"].orEmpty(), body, output)
                    "SUBSCRIBE" -> handleSubscribe(output)
                    "UNSUBSCRIBE" -> sendResponse(output, 200, "OK", "text/plain", "")
                    else -> sendResponse(output, 405, "Method Not Allowed", "text/plain", "Method Not Allowed")
                }
            } catch (e: Exception) {
                Log.d(TAG, "Client handler error: ${e.message}")
            }
        }
    }

    private fun handleGet(path: String, headOnly: Boolean, output: OutputStream) {
        val xml = when (path) {
            "/device.xml", "/description.xml" ->
                UpnpXmlBuilder.buildDeviceDescription(uuid, deviceNameProvider())
            "/scpd/avtransport.xml" -> UpnpXmlBuilder.buildAvTransportScpd()
            "/scpd/renderingcontrol.xml" -> UpnpXmlBuilder.buildRenderingControlScpd()
            "/scpd/connectionmanager.xml" -> UpnpXmlBuilder.buildConnectionManagerScpd()
            else -> {
                sendResponse(output, 404, "Not Found", "text/plain", "Not Found", headOnly)
                return
            }
        }
        sendResponse(output, 200, "OK", "text/xml; charset=\"utf-8\"", xml, headOnly)
    }

    private fun handlePost(path: String, soapActionHeader: String, body: String, output: OutputStream) {
        val cleaned = soapActionHeader.trim('"')
        val action = cleaned.substringAfterLast("#", "").ifBlank {
            Regex("<(?:[\\w-]+:)?([A-Za-z0-9_]+)\\s+xmlns").find(body)?.groupValues?.get(1).orEmpty()
        }

        val (statusCode, responseXml) = when (path) {
            "/control/avtransport" -> handleAvTransport(action, body)
            "/control/renderingcontrol" -> handleRenderingControl(action, body)
            "/control/connectionmanager" -> handleConnectionManager(action)
            else -> 404 to UpnpXmlBuilder.soapError(401, "Invalid Action")
        }
        val statusText = if (statusCode == 200) "OK" else "Internal Server Error"
        sendResponse(output, statusCode, statusText, "text/xml; charset=\"utf-8\"", responseXml)
    }

    private fun handleAvTransport(action: String, body: String): Pair<Int, String> {
        val st = UpnpXmlBuilder.AV_TRANSPORT_TYPE
        return when (action) {
            "SetAVTransportURI" -> {
                val uri = UpnpXmlBuilder.extractTagValue(body, "CurrentURI").orEmpty()
                val meta = UpnpXmlBuilder.extractTagValue(body, "CurrentURIMetaData").orEmpty()
                val title = UpnpXmlBuilder.extractTagValue(meta, "dc:title")
                    ?: UpnpXmlBuilder.extractTagValue(meta, "title")
                    ?: uri.substringAfterLast("/").substringBefore("?").ifBlank { "DLNA 视频" }
                currentUri = uri
                currentMetadata = meta
                listener.onDlnaLog("收到投屏地址: $title")
                if (uri.isNotBlank()) {
                    listener.onSetTransportUri(uri, title, meta)
                }
                200 to UpnpXmlBuilder.soapResponse(st, action)
            }
            "Play" -> {
                listener.onPlay()
                200 to UpnpXmlBuilder.soapResponse(st, action)
            }
            "Pause" -> {
                listener.onPause()
                200 to UpnpXmlBuilder.soapResponse(st, action)
            }
            "Stop" -> {
                listener.onStop()
                200 to UpnpXmlBuilder.soapResponse(st, action)
            }
            "Seek" -> {
                val target = UpnpXmlBuilder.extractTagValue(body, "Target").orEmpty()
                val targetMs = UpnpXmlBuilder.parseDurationToMs(target)
                listener.onSeek(targetMs)
                200 to UpnpXmlBuilder.soapResponse(st, action)
            }
            "GetTransportInfo" -> {
                val state = listener.getPlaybackState().upnpValue
                val xml = """<CurrentTransportState>$state</CurrentTransportState>
<CurrentTransportStatus>OK</CurrentTransportStatus>
<CurrentSpeed>1</CurrentSpeed>"""
                200 to UpnpXmlBuilder.soapResponse(st, action, xml)
            }
            "GetPositionInfo" -> {
                val pos = UpnpXmlBuilder.formatDurationMs(listener.getPositionMs())
                val dur = UpnpXmlBuilder.formatDurationMs(listener.getDurationMs())
                val escapedUri = UpnpXmlBuilder.escapeXml(currentUri)
                val escapedMeta = UpnpXmlBuilder.escapeXml(currentMetadata)
                val xml = """<Track>1</Track>
<TrackDuration>$dur</TrackDuration>
<TrackMetaData>$escapedMeta</TrackMetaData>
<TrackURI>$escapedUri</TrackURI>
<RelTime>$pos</RelTime>
<AbsTime>$pos</AbsTime>
<RelCount>2147483647</RelCount>
<AbsCount>2147483647</AbsCount>"""
                200 to UpnpXmlBuilder.soapResponse(st, action, xml)
            }
            "GetMediaInfo" -> {
                val dur = UpnpXmlBuilder.formatDurationMs(listener.getDurationMs())
                val escapedUri = UpnpXmlBuilder.escapeXml(currentUri)
                val escapedMeta = UpnpXmlBuilder.escapeXml(currentMetadata)
                val xml = """<NrTracks>1</NrTracks>
<MediaDuration>$dur</MediaDuration>
<CurrentURI>$escapedUri</CurrentURI>
<CurrentURIMetaData>$escapedMeta</CurrentURIMetaData>
<NextURI></NextURI>
<NextURIMetaData></NextURIMetaData>
<PlayMedium>NETWORK</PlayMedium>
<RecordMedium>NOT_IMPLEMENTED</RecordMedium>
<WriteStatus>NOT_IMPLEMENTED</WriteStatus>"""
                200 to UpnpXmlBuilder.soapResponse(st, action, xml)
            }
            "GetDeviceCapabilities" -> {
                val xml = """<PlayMedia>NETWORK</PlayMedium>
<RecMedia>NOT_IMPLEMENTED</RecMedia>
<RecQualityModes>NOT_IMPLEMENTED</RecQualityModes>"""
                200 to UpnpXmlBuilder.soapResponse(st, action, xml)
            }
            "GetTransportSettings" -> {
                val xml = """<PlayMode>NORMAL</PlayMode>
<RecQualityMode>NOT_IMPLEMENTED</RecQualityMode>"""
                200 to UpnpXmlBuilder.soapResponse(st, action, xml)
            }
            else -> 500 to UpnpXmlBuilder.soapError(401, "Invalid Action: $action")
        }
    }

    private fun handleRenderingControl(action: String, body: String): Pair<Int, String> {
        val st = UpnpXmlBuilder.RENDERING_CONTROL_TYPE
        return when (action) {
            "GetVolume" -> {
                val vol = listener.getVolumePercent().coerceIn(0, 100)
                200 to UpnpXmlBuilder.soapResponse(st, action, "<CurrentVolume>$vol</CurrentVolume>")
            }
            "SetVolume" -> {
                val vol = UpnpXmlBuilder.extractTagValue(body, "DesiredVolume")?.toIntOrNull() ?: 50
                listener.onSetVolume(vol.coerceIn(0, 100))
                200 to UpnpXmlBuilder.soapResponse(st, action)
            }
            "GetMute" -> {
                val mute = if (listener.isMuted()) "1" else "0"
                200 to UpnpXmlBuilder.soapResponse(st, action, "<CurrentMute>$mute</CurrentMute>")
            }
            "SetMute" -> {
                val raw = UpnpXmlBuilder.extractTagValue(body, "DesiredMute").orEmpty()
                val muted = raw == "1" || raw.equals("true", ignoreCase = true)
                listener.onSetMute(muted)
                200 to UpnpXmlBuilder.soapResponse(st, action)
            }
            "ListPresets" -> {
                200 to UpnpXmlBuilder.soapResponse(st, action, "<CurrentPresetNameList>FactoryDefaults</CurrentPresetNameList>")
            }
            "SelectPreset" -> {
                200 to UpnpXmlBuilder.soapResponse(st, action)
            }
            else -> 500 to UpnpXmlBuilder.soapError(401, "Invalid Action: $action")
        }
    }

    private fun handleConnectionManager(action: String): Pair<Int, String> {
        val st = UpnpXmlBuilder.CONNECTION_MANAGER_TYPE
        return when (action) {
            "GetProtocolInfo" -> {
                val sink = listOf(
                    "http-get:*:video/mp4:*",
                    "http-get:*:video/x-matroska:*",
                    "http-get:*:video/webm:*",
                    "http-get:*:video/mpeg:*",
                    "http-get:*:video/MP2T:*",
                    "http-get:*:application/vnd.apple.mpegurl:*",
                    "http-get:*:audio/mpeg:*",
                    "http-get:*:audio/mp4:*",
                    "http-get:*:image/jpeg:*",
                    "http-get:*:image/png:*"
                ).joinToString(",")
                val xml = "<Source></Source><Sink>$sink</Sink>"
                200 to UpnpXmlBuilder.soapResponse(st, action, xml)
            }
            "GetCurrentConnectionIDs" -> {
                200 to UpnpXmlBuilder.soapResponse(st, action, "<ConnectionIDs>0</ConnectionIDs>")
            }
            "GetCurrentConnectionInfo" -> {
                val xml = """<RcsID>0</RcsID>
<AVTransportID>0</AVTransportID>
<ProtocolInfo></ProtocolInfo>
<PeerConnectionManager></PeerConnectionManager>
<PeerConnectionID>-1</PeerConnectionID>
<Direction>Input</Direction>
<Status>OK</Status>"""
                200 to UpnpXmlBuilder.soapResponse(st, action, xml)
            }
            else -> 500 to UpnpXmlBuilder.soapError(401, "Invalid Action: $action")
        }
    }

    private fun handleSubscribe(output: OutputStream) {
        val sid = "uuid:${UUID.randomUUID()}"
        val headers = buildString {
            append("HTTP/1.1 200 OK\r\n")
            append("SID: ").append(sid).append("\r\n")
            append("TIMEOUT: Second-1800\r\n")
            append("CONTENT-LENGTH: 0\r\n")
            append("CONNECTION: close\r\n")
            append("\r\n")
        }
        output.write(headers.toByteArray(Charsets.UTF_8))
        output.flush()
    }

    private fun sendResponse(
        output: OutputStream,
        statusCode: Int,
        statusText: String,
        contentType: String,
        body: String,
        headOnly: Boolean = false
    ) {
        val bytes = body.toByteArray(Charsets.UTF_8)
        val headers = buildString {
            append("HTTP/1.1 ").append(statusCode).append(" ").append(statusText).append("\r\n")
            append("CONTENT-TYPE: ").append(contentType).append("\r\n")
            append("CONTENT-LENGTH: ").append(bytes.size).append("\r\n")
            append("SERVER: Android/SmartCastTV UPnP/1.0\r\n")
            append("CONNECTION: close\r\n")
            append("\r\n")
        }
        output.write(headers.toByteArray(Charsets.UTF_8))
        if (!headOnly) {
            output.write(bytes)
        }
        output.flush()
    }

    private fun readLine(input: BufferedInputStream): String? {
        val sb = StringBuilder()
        while (true) {
            val ch = input.read()
            if (ch == -1) {
                return if (sb.isEmpty()) null else sb.toString()
            }
            if (ch == '\n'.code) break
            if (ch != '\r'.code) sb.append(ch.toChar())
        }
        return sb.toString()
    }

    companion object {
        private const val TAG = "DlnaHttpServer"
        const val DEFAULT_PORT = 49152
    }
}

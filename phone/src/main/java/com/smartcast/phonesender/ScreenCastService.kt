package com.smartcast.phonesender

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.DisplayMetrics
import android.util.Log
import android.view.Display
import android.view.Surface
import android.view.WindowManager
import androidx.core.app.NotificationCompat
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Orientation mode selectable by the user before or during casting.
 */
enum class OrientationMode {
    AUTO,
    FORCE_PORTRAIT,
    FORCE_LANDSCAPE
}

/**
 * ForegroundService capturing the phone screen via MediaProjection + VirtualDisplay,
 * hardware-encoding H.264 (video/avc) up to 1920x1080 @ 8 Mbps / 30 fps via MediaCodec,
 * dynamically adapting to portrait/landscape rotations or manual orientation overrides,
 * and streaming low-latency framed packets over TCP to the TV.
 */
class ScreenCastService : Service() {

    private var mediaProjection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var mediaCodec: MediaCodec? = null
    private var inputSurface: Surface? = null
    private var socket: Socket? = null
    private var dataOut: DataOutputStream? = null
    private var workerThread: Thread? = null
    private val streaming = AtomicBoolean(false)
    private val reconfiguring = AtomicBoolean(false)

    @Volatile
    private var orientationMode: OrientationMode = OrientationMode.AUTO

    private var lastWidth = 0
    private var lastHeight = 0
    private var lastRotation = -1

    private lateinit var displayManager: DisplayManager
    private val mainHandler = Handler(Looper.getMainLooper())

    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) = Unit
        override fun onDisplayRemoved(displayId: Int) = Unit
        override fun onDisplayChanged(displayId: Int) {
            if (displayId == Display.DEFAULT_DISPLAY &&
                streaming.get() &&
                orientationMode == OrientationMode.AUTO
            ) {
                val (w, h, rot) = queryTargetEncoderSize()
                if (w != lastWidth || h != lastHeight || rot != lastRotation) {
                    reconfigureForRotation(w, h, rot)
                }
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        displayManager = getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
        createNotificationChannel()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopCasting("已停止投屏")
                return START_NOT_STICKY
            }
            ACTION_SET_ORIENTATION -> {
                val modeName = intent.getStringExtra(EXTRA_ORIENTATION_MODE) ?: OrientationMode.AUTO.name
                orientationMode = try {
                    OrientationMode.valueOf(modeName)
                } catch (_: Exception) {
                    OrientationMode.AUTO
                }
                if (streaming.get()) {
                    val (w, h, rot) = queryTargetEncoderSize()
                    reconfigureForRotation(w, h, rot)
                }
                return START_NOT_STICKY
            }
            ACTION_START -> {
                val host = intent.getStringExtra(EXTRA_HOST).orEmpty()
                val port = intent.getIntExtra(EXTRA_PORT, StreamProtocol.DEFAULT_PORT)
                val token = intent.getStringExtra(EXTRA_TOKEN).orEmpty()
                val modeName = intent.getStringExtra(EXTRA_ORIENTATION_MODE) ?: OrientationMode.AUTO.name
                orientationMode = try {
                    OrientationMode.valueOf(modeName)
                } catch (_: Exception) {
                    OrientationMode.AUTO
                }
                val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, 0)
                val resultData: Intent? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableExtra(EXTRA_RESULT_DATA, Intent::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableExtra(EXTRA_RESULT_DATA)
                }

                if (host.isBlank() || token.isBlank() || resultData == null) {
                    broadcastStatus("参数不完整，无法启动投屏")
                    stopSelf()
                    return START_NOT_STICKY
                }

                startForegroundCompat()
                startCasting(host, port, token, resultCode, resultData)
            }
        }
        return START_NOT_STICKY
    }

    private fun startForegroundCompat() {
        val notif = buildNotification()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIFICATION_ID,
                notif,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            )
        } else {
            startForeground(NOTIFICATION_ID, notif)
        }
    }

    private fun startCasting(
        host: String,
        port: Int,
        token: String,
        resultCode: Int,
        resultData: Intent
    ) {
        if (!streaming.compareAndSet(false, true)) return

        val mpMgr = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val projection = mpMgr.getMediaProjection(resultCode, resultData)
        if (projection == null) {
            broadcastStatus("无法获取屏幕捕获授权")
            stopCasting("无法获取屏幕捕获授权")
            return
        }
        mediaProjection = projection
        projection.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() {
                stopCasting("屏幕捕获已结束")
            }
        }, mainHandler)

        displayManager.registerDisplayListener(displayListener, mainHandler)

        workerThread = Thread({
            try {
                val sock = Socket()
                sock.tcpNoDelay = true
                sock.sendBufferSize = 512 * 1024
                sock.connect(InetSocketAddress(host, port), 5000)
                socket = sock

                val out = DataOutputStream(BufferedOutputStream(sock.getOutputStream(), 128 * 1024))
                val inp = DataInputStream(BufferedInputStream(sock.getInputStream(), 8 * 1024))
                dataOut = out

                // Handshake authentication
                StreamProtocol.writePacket(out, StreamProtocol.TYPE_AUTH, token.toByteArray(Charsets.UTF_8))
                val ack = StreamProtocol.readPacket(inp)
                if (ack.type != StreamProtocol.TYPE_AUTH_OK) {
                    stopCasting("电视端拒绝连接：配对码错误")
                    return@Thread
                }

                val (w, h, rot) = queryTargetEncoderSize()
                setupEncoderAndDisplay(w, h, rot)
                drainEncoderLoop()
            } catch (e: Exception) {
                Log.e(TAG, "Streaming failed", e)
                stopCasting("连接电视失败: ${e.message}")
            }
        }, "SmartCast-Phone-Stream").apply {
            isDaemon = true
            start()
        }
    }

    private fun setupEncoderAndDisplay(width: Int, height: Int, rotationDeg: Int) {
        lastWidth = width
        lastHeight = height
        lastRotation = rotationDeg
        val isPortrait = height > width

        // Notify TV of exact stream dimensions & orientation
        dataOut?.let { out ->
            val meta = StreamProtocol.buildMetadataPayload(width, height, rotationDeg, isPortrait)
            StreamProtocol.writePacket(out, StreamProtocol.TYPE_METADATA, meta)
        }

        val orientText = if (isPortrait) getString(R.string.orient_portrait) else getString(R.string.orient_landscape)
        broadcastStatus(getString(R.string.status_casting, orientText, width, height))

        val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height).apply {
            setInteger(
                MediaFormat.KEY_COLOR_FORMAT,
                MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface
            )
            setInteger(MediaFormat.KEY_BIT_RATE, BITRATE_BPS)
            setInteger(MediaFormat.KEY_FRAME_RATE, FRAME_RATE)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, I_FRAME_INTERVAL_SEC)
            setLong(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, 100_000L)
        }

        val codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        val surface = codec.createInputSurface()
        codec.start()

        val dpi = resources.displayMetrics.densityDpi
        val vd = mediaProjection?.createVirtualDisplay(
            "SmartCastVD",
            width,
            height,
            dpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            surface,
            null,
            null
        )

        mediaCodec = codec
        inputSurface = surface
        virtualDisplay = vd
    }

    private fun reconfigureForRotation(newW: Int, newH: Int, newRot: Int) {
        if (!reconfiguring.compareAndSet(false, true)) return
        Thread({
            try {
                releaseEncoderAndDisplay()
                if (streaming.get()) {
                    setupEncoderAndDisplay(newW, newH, newRot)
                }
            } catch (e: Exception) {
                Log.w(TAG, "Reconfigure error: ${e.message}")
            } finally {
                reconfiguring.set(false)
            }
        }, "SmartCast-Rotate").start()
    }

    private fun drainEncoderLoop() {
        val info = MediaCodec.BufferInfo()
        while (streaming.get()) {
            if (reconfiguring.get()) {
                Thread.sleep(20)
                continue
            }
            val codec = mediaCodec
            if (codec == null) {
                Thread.sleep(20)
                continue
            }
            val out = dataOut ?: break

            val index = try {
                codec.dequeueOutputBuffer(info, 15_000L)
            } catch (_: Exception) {
                Thread.sleep(10)
                continue
            }

            if (index >= 0) {
                val encoded = codec.getOutputBuffer(index)
                if (encoded != null && info.size > 0) {
                    encoded.position(info.offset)
                    encoded.limit(info.offset + info.size)
                    val bytes = ByteArray(info.size)
                    encoded.get(bytes)

                    if ((info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) {
                        StreamProtocol.writePacket(out, StreamProtocol.TYPE_H264_CONFIG, bytes)
                    } else {
                        val payload = StreamProtocol.buildFramePayload(info.presentationTimeUs, info.flags, bytes)
                        StreamProtocol.writePacket(out, StreamProtocol.TYPE_H264_FRAME, payload)
                    }
                }
                try {
                    codec.releaseOutputBuffer(index, false)
                } catch (_: Exception) {
                }
            }
        }
    }

    private fun queryTargetEncoderSize(): Triple<Int, Int, Int> {
        val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val metrics = DisplayMetrics()
        @Suppress("DEPRECATION")
        wm.defaultDisplay.getRealMetrics(metrics)
        @Suppress("DEPRECATION")
        val rotIndex = wm.defaultDisplay.rotation
        val rotDeg = when (rotIndex) {
            Surface.ROTATION_90 -> 90
            Surface.ROTATION_180 -> 180
            Surface.ROTATION_270 -> 270
            else -> 0
        }

        var rawW = metrics.widthPixels.coerceAtLeast(2)
        var rawH = metrics.heightPixels.coerceAtLeast(2)

        when (orientationMode) {
            OrientationMode.FORCE_PORTRAIT -> {
                if (rawW > rawH) {
                    val tmp = rawW
                    rawW = rawH
                    rawH = tmp
                }
            }
            OrientationMode.FORCE_LANDSCAPE -> {
                if (rawH > rawW) {
                    val tmp = rawW
                    rawW = rawH
                    rawH = tmp
                }
            }
            OrientationMode.AUTO -> Unit
        }

        val scale = if (maxOf(rawW, rawH) > MAX_ENCODER_EDGE) {
            MAX_ENCODER_EDGE / maxOf(rawW, rawH)
        } else {
            1f
        }
        // MediaCodec H.264 requires even dimensions (multiple of 2)
        val encW = ((rawW * scale).toInt() / 2) * 2
        val encH = ((rawH * scale).toInt() / 2) * 2
        return Triple(encW.coerceAtLeast(320), encH.coerceAtLeast(320), rotDeg)
    }

    private fun releaseEncoderAndDisplay() {
        try {
            virtualDisplay?.release()
        } catch (_: Exception) {
        }
        virtualDisplay = null
        try {
            mediaCodec?.stop()
        } catch (_: Exception) {
        }
        try {
            mediaCodec?.release()
        } catch (_: Exception) {
        }
        mediaCodec = null
        try {
            inputSurface?.release()
        } catch (_: Exception) {
        }
        inputSurface = null
    }

    private fun stopCasting(message: String) {
        if (!streaming.compareAndSet(true, false)) {
            stopSelf()
            return
        }
        try {
            displayManager.unregisterDisplayListener(displayListener)
        } catch (_: Exception) {
        }
        dataOut?.let { out ->
            try {
                StreamProtocol.writePacket(out, StreamProtocol.TYPE_STOP)
            } catch (_: Exception) {
            }
        }
        releaseEncoderAndDisplay()
        try {
            socket?.close()
        } catch (_: Exception) {
        }
        socket = null
        dataOut = null
        try {
            mediaProjection?.stop()
        } catch (_: Exception) {
        }
        mediaProjection = null
        broadcastStatus(message)
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun broadcastStatus(text: String) {
        val intent = Intent(ACTION_STATUS_UPDATE).apply {
            setPackage(packageName)
            putExtra(EXTRA_STATUS_TEXT, text)
        }
        sendBroadcast(intent)
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                getString(R.string.notif_channel_name),
                NotificationManager.IMPORTANCE_LOW
            )
            val nm = getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(channel)
        }
    }

    private fun buildNotification(): Notification {
        val openIntent = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val stopIntent = PendingIntent.getService(
            this, 1,
            Intent(this, ScreenCastService::class.java).apply { action = ACTION_STOP },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_launcher_phone)
            .setContentTitle(getString(R.string.notif_title))
            .setContentText(getString(R.string.notif_text))
            .setContentIntent(openIntent)
            .addAction(0, getString(R.string.notif_action_stop), stopIntent)
            .setOngoing(true)
            .build()
    }

    override fun onDestroy() {
        stopCasting("已停止投屏")
        super.onDestroy()
    }

    companion object {
        private const val TAG = "ScreenCastService"
        private const val CHANNEL_ID = "smartcast_projection_channel"
        private const val NOTIFICATION_ID = 1001
        const val MAX_ENCODER_EDGE = 1920f
        const val BITRATE_BPS = 8_000_000
        const val FRAME_RATE = 30
        private const val I_FRAME_INTERVAL_SEC = 1

        const val ACTION_START = "com.smartcast.phonesender.ACTION_START"
        const val ACTION_STOP = "com.smartcast.phonesender.ACTION_STOP"
        const val ACTION_SET_ORIENTATION = "com.smartcast.phonesender.ACTION_SET_ORIENTATION"
        const val ACTION_STATUS_UPDATE = "com.smartcast.phonesender.ACTION_STATUS_UPDATE"

        const val EXTRA_HOST = "host"
        const val EXTRA_PORT = "port"
        const val EXTRA_TOKEN = "token"
        const val EXTRA_ORIENTATION_MODE = "orientation_mode"
        const val EXTRA_RESULT_CODE = "result_code"
        const val EXTRA_RESULT_DATA = "result_data"
        const val EXTRA_STATUS_TEXT = "status_text"
    }
}

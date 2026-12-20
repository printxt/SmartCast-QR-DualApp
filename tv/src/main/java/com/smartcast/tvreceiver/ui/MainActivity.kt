package com.smartcast.tvreceiver.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Shader
import android.graphics.SurfaceTexture
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.MediaPlayer
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.KeyEvent
import android.view.Surface
import android.view.TextureView
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import com.smartcast.tvreceiver.R
import com.smartcast.tvreceiver.SmartCastApp
import com.smartcast.tvreceiver.cast.H264SurfaceDecoder
import com.smartcast.tvreceiver.cast.QrCastServerListener
import com.smartcast.tvreceiver.cast.QrCastTcpServer
import com.smartcast.tvreceiver.cast.QrCodeGenerator
import com.smartcast.tvreceiver.cast.StreamProtocol
import com.smartcast.tvreceiver.dlna.DlnaControlListener
import com.smartcast.tvreceiver.dlna.DlnaRendererManager
import com.smartcast.tvreceiver.model.BlackBarBounds
import com.smartcast.tvreceiver.model.CastProtocol
import com.smartcast.tvreceiver.model.CropMode
import com.smartcast.tvreceiver.model.PlaybackState
import com.smartcast.tvreceiver.util.NetworkUtils
import com.smartcast.tvreceiver.video.FrameCropController
import kotlin.math.roundToInt
import kotlin.random.Random

class MainActivity : AppCompatActivity(), DlnaControlListener, QrCastServerListener {

    private lateinit var app: SmartCastApp
    private lateinit var audioManager: AudioManager
    private lateinit var dlnaManager: DlnaRendererManager
    private lateinit var cropController: FrameCropController
    private lateinit var h264Decoder: H264SurfaceDecoder
    private var qrCastServer: QrCastTcpServer? = null
    private var pairingToken: String = generateToken()

    // Views
    private lateinit var dashboardLayer: LinearLayout
    private lateinit var playbackLayer: FrameLayout
    private lateinit var videoTextureView: TextureView
    private lateinit var hudOverlay: LinearLayout

    private lateinit var tvDeviceName: TextView
    private lateinit var tvIpAddress: TextView
    private lateinit var badgeQrCast: TextView
    private lateinit var tvQrPairInfo: TextView
    private lateinit var tvQrStatusLog: TextView
    private lateinit var ivQrCode: ImageView
    private lateinit var badgeDlna: TextView
    private lateinit var tvDlnaEndpoint: TextView
    private lateinit var tvDlnaStatusLog: TextView
    private lateinit var btnCropMode: Button
    private lateinit var btnRefreshQr: Button
    private lateinit var btnToggleService: Button
    private lateinit var btnRenameDevice: Button
    private lateinit var btnDemoLetterbox: Button
    private lateinit var btnDemoPillarbox: Button

    private lateinit var tvHudTitle: TextView
    private lateinit var tvHudMeta: TextView
    private lateinit var btnHudPlayPause: Button
    private lateinit var btnHudCrop: Button
    private lateinit var btnHudStop: Button

    private val mainHandler = Handler(Looper.getMainLooper())
    private var mediaPlayer: MediaPlayer? = null
    private var surface: Surface? = null
    private var surfaceReady = false
    private var pendingUri: String? = null
    private var currentTitle: String = ""
    private var activeProtocol: CastProtocol = CastProtocol.NONE
    private var playbackState: PlaybackState = PlaybackState.STOPPED
    private var streamMetaLabel: String = ""

    // Synthetic demo renderer for verifying automatic black-bar cropping
    private var demoRunning = false
    private var demoPillarbox = false
    private var demoTick = 0
    private val demoRunnable = object : Runnable {
        override fun run() {
            if (!demoRunning || !surfaceReady) return
            drawDemoFrame(demoPillarbox)
            demoTick++
            mainHandler.postDelayed(this, 80L)
        }
    }

    private val hideHudRunnable = Runnable {
        hudOverlay.visibility = View.GONE
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        app = application as SmartCastApp
        audioManager = getSystemService(Context.AUDIO_SERVICE) as AudioManager

        bindViews()
        setupCropController()
        setupDecoder()
        setupTextureView()
        setupManagers()
        setupListeners()

        startQrCastServer()
        dlnaManager.start()
        refreshDashboardUi()
        btnCropMode.requestFocus()
    }

    private fun bindViews() {
        dashboardLayer = findViewById(R.id.dashboardLayer)
        playbackLayer = findViewById(R.id.playbackLayer)
        videoTextureView = findViewById(R.id.videoTextureView)
        hudOverlay = findViewById(R.id.hudOverlay)

        tvDeviceName = findViewById(R.id.tvDeviceName)
        tvIpAddress = findViewById(R.id.tvIpAddress)
        badgeQrCast = findViewById(R.id.badgeQrCast)
        tvQrPairInfo = findViewById(R.id.tvQrPairInfo)
        tvQrStatusLog = findViewById(R.id.tvQrStatusLog)
        ivQrCode = findViewById(R.id.ivQrCode)
        badgeDlna = findViewById(R.id.badgeDlna)
        tvDlnaEndpoint = findViewById(R.id.tvDlnaEndpoint)
        tvDlnaStatusLog = findViewById(R.id.tvDlnaStatusLog)

        btnCropMode = findViewById(R.id.btnCropMode)
        btnRefreshQr = findViewById(R.id.btnRefreshQr)
        btnToggleService = findViewById(R.id.btnToggleService)
        btnRenameDevice = findViewById(R.id.btnRenameDevice)
        btnDemoLetterbox = findViewById(R.id.btnDemoLetterbox)
        btnDemoPillarbox = findViewById(R.id.btnDemoPillarbox)

        tvHudTitle = findViewById(R.id.tvHudTitle)
        tvHudMeta = findViewById(R.id.tvHudMeta)
        btnHudPlayPause = findViewById(R.id.btnHudPlayPause)
        btnHudCrop = findViewById(R.id.btnHudCrop)
        btnHudStop = findViewById(R.id.btnHudStop)
    }

    private fun setupCropController() {
        cropController = FrameCropController(videoTextureView) { bounds, mode ->
            updateHudMeta(bounds, mode)
        }
    }

    private fun setupDecoder() {
        h264Decoder = H264SurfaceDecoder { errMsg ->
            runOnUiThread { tvQrStatusLog.text = errMsg }
        }
    }

    private fun setupTextureView() {
        videoTextureView.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(st: SurfaceTexture, width: Int, height: Int) {
                val newSurface = Surface(st)
                surface = newSurface
                surfaceReady = true
                if (activeProtocol == CastProtocol.QR_DIRECT) {
                    h264Decoder.setSurface(newSurface)
                } else if (demoRunning) {
                    mainHandler.post(demoRunnable)
                } else {
                    pendingUri?.let { uri ->
                        pendingUri = null
                        prepareAndPlayMedia(uri)
                    }
                }
            }

            override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, width: Int, height: Int) = Unit

            override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean {
                surfaceReady = false
                h264Decoder.setSurface(null)
                surface?.release()
                surface = null
                return true
            }

            override fun onSurfaceTextureUpdated(st: SurfaceTexture) = Unit
        }
    }

    private fun setupManagers() {
        dlnaManager = DlnaRendererManager(
            context = this,
            uuid = app.getDeviceUuid(),
            deviceNameProvider = { app.getDeviceName() },
            listener = this
        )
    }

    private fun startQrCastServer() {
        qrCastServer?.stop()
        qrCastServer = QrCastTcpServer(
            expectedToken = pairingToken,
            listener = this
        ).also { it.start() }
    }

    private fun setupListeners() {
        btnCropMode.setOnClickListener {
            cropController.cycleCropMode()
            refreshCropLabel()
        }
        btnRefreshQr.setOnClickListener {
            pairingToken = generateToken()
            startQrCastServer()
            refreshDashboardUi()
        }
        btnToggleService.setOnClickListener {
            startQrCastServer()
            dlnaManager.restart()
            refreshDashboardUi()
        }
        btnRenameDevice.setOnClickListener {
            showRenameDialog()
        }
        btnDemoLetterbox.setOnClickListener {
            startDemoPlayback(pillarbox = false)
        }
        btnDemoPillarbox.setOnClickListener {
            startDemoPlayback(pillarbox = true)
        }

        btnHudPlayPause.setOnClickListener {
            if (activeProtocol == CastProtocol.DLNA) {
                togglePlayPause()
            }
            showHudTemporarily()
        }
        btnHudCrop.setOnClickListener {
            cropController.cycleCropMode()
            refreshCropLabel()
            showHudTemporarily()
        }
        btnHudStop.setOnClickListener {
            stopPlaybackAndReturnToDashboard()
        }
    }

    private fun refreshDashboardUi() {
        val ip = NetworkUtils.getLocalIpv4Address()
        val port = qrCastServer?.actualPort ?: StreamProtocol.DEFAULT_PORT
        val tvName = app.getDeviceName()

        tvDeviceName.text = getString(R.string.label_device_name, tvName)
        tvIpAddress.text = getString(R.string.label_ip_address, ip)
        tvQrPairInfo.text = getString(R.string.label_qr_pair_info, port, pairingToken)
        tvDlnaEndpoint.text = dlnaManager.endpointUrl

        val pairingUri = QrCodeGenerator.buildPairingUri(ip, port, pairingToken, tvName)
        val qrBitmap = QrCodeGenerator.generateBitmap(pairingUri, 380)
        ivQrCode.setImageBitmap(qrBitmap)

        if (dlnaManager.isRunning) {
            badgeDlna.setBackgroundResource(R.drawable.bg_badge_green)
            badgeDlna.setText(R.string.card_dlna_badge_active)
        } else {
            badgeDlna.setBackgroundResource(R.drawable.bg_badge_red)
            badgeDlna.setText(R.string.card_dlna_badge_off)
        }
        refreshCropLabel()
    }

    private fun refreshCropLabel() {
        val modeLabel = getCropModeLabel(cropController.getCropMode())
        btnCropMode.text = getString(R.string.btn_crop_mode, modeLabel)
    }

    private fun getCropModeLabel(mode: CropMode): String {
        return when (mode) {
            CropMode.AUTO -> getString(R.string.crop_mode_auto)
            CropMode.ORIGINAL -> getString(R.string.crop_mode_original)
            CropMode.FILL_CROP -> getString(R.string.crop_mode_fill)
        }
    }

    private fun updateHudMeta(bounds: BlackBarBounds, mode: CropMode) {
        val modeLabel = getCropModeLabel(mode)
        val barText = if (bounds.hasSignificantBars()) {
            getString(
                R.string.label_black_bar_info,
                (bounds.topRatio * 100f).roundToInt(),
                (bounds.bottomRatio * 100f).roundToInt(),
                (bounds.leftRatio * 100f).roundToInt(),
                (bounds.rightRatio * 100f).roundToInt()
            )
        } else {
            getString(R.string.label_black_bar_none)
        }
        val prefix = if (streamMetaLabel.isNotBlank()) "$streamMetaLabel  |  " else ""
        tvHudMeta.text = "$prefix${getString(R.string.label_crop_status, modeLabel)}  |  $barText"
    }

    private fun showRenameDialog() {
        val input = EditText(this).apply {
            setText(app.getDeviceName())
            hint = getString(R.string.dialog_rename_hint)
            setSingleLine(true)
        }
        AlertDialog.Builder(this)
            .setTitle(R.string.dialog_rename_title)
            .setView(input)
            .setPositiveButton(R.string.dialog_save) { _, _ ->
                val newName = input.text.toString().trim()
                if (newName.isNotEmpty()) {
                    app.setDeviceName(newName)
                    dlnaManager.restart()
                    refreshDashboardUi()
                }
            }
            .setNegativeButton(R.string.dialog_cancel, null)
            .show()
    }

    private fun enterPlaybackScreen(title: String, protocol: CastProtocol) {
        activeProtocol = protocol
        currentTitle = title
        tvHudTitle.text = title
        btnHudPlayPause.visibility = if (protocol == CastProtocol.DLNA) View.VISIBLE else View.GONE
        dashboardLayer.visibility = View.GONE
        playbackLayer.visibility = View.VISIBLE
        cropController.start()
        showHudTemporarily()
    }

    private fun showHudTemporarily() {
        hudOverlay.visibility = View.VISIBLE
        btnHudCrop.requestFocus()
        mainHandler.removeCallbacks(hideHudRunnable)
        mainHandler.postDelayed(hideHudRunnable, HUD_TIMEOUT_MS)
    }

    private fun startDemoPlayback(pillarbox: Boolean) {
        releaseMediaPlayer()
        h264Decoder.release()
        streamMetaLabel = if (pillarbox) "4:3" else "2.39:1"
        demoPillarbox = pillarbox
        demoRunning = true
        demoTick = 0
        playbackState = PlaybackState.PLAYING
        val title = if (pillarbox) {
            getString(R.string.demo_title_pillarbox)
        } else {
            getString(R.string.demo_title_letterbox)
        }
        enterPlaybackScreen(title, CastProtocol.DEMO)
        if (surfaceReady) {
            mainHandler.post(demoRunnable)
        }
    }

    private fun drawDemoFrame(pillarbox: Boolean) {
        val s = surface ?: return
        val canvas: Canvas = try {
            s.lockCanvas(null)
        } catch (_: Exception) {
            return
        }
        try {
            val w = canvas.width.toFloat()
            val h = canvas.height.toFloat()
            canvas.drawColor(Color.BLACK)

            val left = if (pillarbox) w * 0.14f else 0f
            val right = if (pillarbox) w * 0.86f else w
            val top = if (pillarbox) 0f else h * 0.14f
            val bottom = if (pillarbox) h else h * 0.86f

            val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                shader = LinearGradient(
                    left, top, right, bottom,
                    Color.rgb(18, 52, 92),
                    Color.rgb(16, 148, 136),
                    Shader.TileMode.CLAMP
                )
            }
            canvas.drawRect(left, top, right, bottom, bgPaint)

            val barPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.rgb(34, 211, 238)
            }
            val progress = (demoTick % 120) / 120f
            val cx = left + (right - left) * progress
            val cy = (top + bottom) * 0.5f
            canvas.drawCircle(cx, cy, (bottom - top) * 0.08f, barPaint)

            val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.WHITE
                textSize = (bottom - top) * 0.075f
                textAlign = Paint.Align.CENTER
                isFakeBoldText = true
            }
            val label = if (pillarbox) "4:3 内容区域（左右黑边测试）" else "2.39:1 宽屏电影内容（上下黑边测试）"
            canvas.drawText(label, (left + right) * 0.5f, cy - (bottom - top) * 0.16f, textPaint)
        } finally {
            try {
                s.unlockCanvasAndPost(canvas)
            } catch (_: Exception) {
            }
        }
    }

    private fun prepareAndPlayMedia(uri: String) {
        demoRunning = false
        mainHandler.removeCallbacks(demoRunnable)
        h264Decoder.release()
        releaseMediaPlayer()

        if (!surfaceReady || surface == null) {
            pendingUri = uri
            return
        }

        playbackState = PlaybackState.TRANSITIONING
        try {
            val mp = MediaPlayer().apply {
                setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE)
                        .build()
                )
                setSurface(surface)
                setDataSource(uri)
                setOnVideoSizeChangedListener { _, w, h ->
                    if (w > 0 && h > 0) {
                        streamMetaLabel = "${w}×${h}"
                        cropController.setStreamDimensions(w, h)
                    }
                }
                setOnPreparedListener { player ->
                    player.start()
                    playbackState = PlaybackState.PLAYING
                    onDlnaLog("开始播放: $currentTitle")
                }
                setOnCompletionListener {
                    playbackState = PlaybackState.STOPPED
                }
                setOnErrorListener { _, what, extra ->
                    playbackState = PlaybackState.STOPPED
                    onDlnaLog("播放出错 ($what/$extra)")
                    true
                }
                prepareAsync()
            }
            mediaPlayer = mp
        } catch (e: Exception) {
            playbackState = PlaybackState.STOPPED
            onDlnaLog("无法加载媒体: ${e.message}")
        }
    }

    private fun togglePlayPause() {
        val mp = mediaPlayer ?: return
        if (mp.isPlaying) {
            mp.pause()
            playbackState = PlaybackState.PAUSED
        } else {
            mp.start()
            playbackState = PlaybackState.PLAYING
        }
    }

    private fun stopPlaybackAndReturnToDashboard() {
        demoRunning = false
        mainHandler.removeCallbacks(demoRunnable)
        mainHandler.removeCallbacks(hideHudRunnable)
        cropController.stop()
        h264Decoder.release()
        releaseMediaPlayer()
        streamMetaLabel = ""
        playbackState = PlaybackState.STOPPED
        activeProtocol = CastProtocol.NONE
        hudOverlay.visibility = View.GONE
        playbackLayer.visibility = View.GONE
        dashboardLayer.visibility = View.VISIBLE
        badgeQrCast.setBackgroundResource(R.drawable.bg_badge_green)
        badgeQrCast.setText(R.string.card_qr_badge_ready)
        btnCropMode.requestFocus()
    }

    private fun releaseMediaPlayer() {
        try {
            mediaPlayer?.stop()
        } catch (_: Exception) {
        }
        try {
            mediaPlayer?.reset()
            mediaPlayer?.release()
        } catch (_: Exception) {
        }
        mediaPlayer = null
    }

    // ======================== TV Remote Key Handling ========================
    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (playbackLayer.visibility == View.VISIBLE) {
            when (keyCode) {
                KeyEvent.KEYCODE_BACK -> {
                    stopPlaybackAndReturnToDashboard()
                    return true
                }
                KeyEvent.KEYCODE_DPAD_CENTER,
                KeyEvent.KEYCODE_ENTER,
                KeyEvent.KEYCODE_MENU -> {
                    if (hudOverlay.visibility != View.VISIBLE) {
                        showHudTemporarily()
                        return true
                    }
                }
                KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> {
                    if (activeProtocol == CastProtocol.DLNA) {
                        togglePlayPause()
                        showHudTemporarily()
                        return true
                    }
                }
            }
        }
        return super.onKeyDown(keyCode, event)
    }

    // ======================== QrCastServerListener ========================
    override fun onClientConnected(clientIp: String) {
        runOnUiThread {
            demoRunning = false
            mainHandler.removeCallbacks(demoRunnable)
            releaseMediaPlayer()
            badgeQrCast.setBackgroundResource(R.drawable.bg_badge_amber)
            badgeQrCast.setText(R.string.card_qr_badge_connected)
            tvQrStatusLog.text = "已连接手机: $clientIp"
            playbackState = PlaybackState.PLAYING
            enterPlaybackScreen(getString(R.string.qr_cast_title, clientIp), CastProtocol.QR_DIRECT)
            if (surfaceReady && surface != null) {
                h264Decoder.setSurface(surface)
            }
        }
    }

    override fun onVideoMetadata(metadata: StreamProtocol.VideoMetadata) {
        h264Decoder.updateMetadata(metadata.width, metadata.height)
        runOnUiThread {
            val orient = getString(
                if (metadata.isPortrait) R.string.label_orientation_portrait
                else R.string.label_orientation_landscape
            )
            streamMetaLabel = getString(R.string.label_stream_info, orient, metadata.width, metadata.height)
            cropController.setStreamDimensions(metadata.width, metadata.height)
            tvQrStatusLog.text = "正在接收: $streamMetaLabel"
        }
    }

    override fun onH264Config(csdBytes: ByteArray) {
        h264Decoder.updateConfig(csdBytes)
    }

    override fun onH264Frame(nalBytes: ByteArray, ptsUs: Long, flags: Int) {
        h264Decoder.decodeFrame(nalBytes, ptsUs, flags)
    }

    override fun onClientDisconnected(reason: String) {
        runOnUiThread {
            tvQrStatusLog.text = reason
            if (activeProtocol == CastProtocol.QR_DIRECT) {
                stopPlaybackAndReturnToDashboard()
            }
        }
    }

    override fun onQrCastLog(message: String) {
        runOnUiThread {
            tvQrStatusLog.text = message
        }
    }

    // ======================== DlnaControlListener ========================
    override fun onSetTransportUri(uri: String, title: String, metadata: String) {
        runOnUiThread {
            enterPlaybackScreen(title, CastProtocol.DLNA)
            prepareAndPlayMedia(uri)
        }
    }

    override fun onPlay() {
        runOnUiThread {
            val mp = mediaPlayer
            if (mp != null && !mp.isPlaying) {
                mp.start()
                playbackState = PlaybackState.PLAYING
            }
        }
    }

    override fun onPause() {
        runOnUiThread {
            val mp = mediaPlayer
            if (mp != null && mp.isPlaying) {
                mp.pause()
                playbackState = PlaybackState.PAUSED
            }
        }
    }

    override fun onStop() {
        runOnUiThread {
            stopPlaybackAndReturnToDashboard()
        }
    }

    override fun onSeek(positionMs: Long) {
        runOnUiThread {
            try {
                mediaPlayer?.seekTo(positionMs.toInt())
            } catch (_: Exception) {
            }
        }
    }

    override fun onSetVolume(volumePercent: Int) {
        val maxVol = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
        val target = ((volumePercent / 100f) * maxVol).roundToInt().coerceIn(0, maxVol)
        audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, target, 0)
    }

    override fun onSetMute(muted: Boolean) {
        audioManager.adjustStreamVolume(
            AudioManager.STREAM_MUSIC,
            if (muted) AudioManager.ADJUST_MUTE else AudioManager.ADJUST_UNMUTE,
            0
        )
    }

    override fun getPlaybackState(): PlaybackState = playbackState

    override fun getPositionMs(): Long = try {
        mediaPlayer?.currentPosition?.toLong() ?: 0L
    } catch (_: Exception) {
        0L
    }

    override fun getDurationMs(): Long = try {
        mediaPlayer?.duration?.toLong()?.coerceAtLeast(0L) ?: 0L
    } catch (_: Exception) {
        0L
    }

    override fun getVolumePercent(): Int {
        val max = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
        val cur = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC)
        return ((cur.toFloat() / max) * 100f).roundToInt()
    }

    override fun isMuted(): Boolean = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC) == 0

    override fun onDlnaLog(message: String) {
        runOnUiThread {
            tvDlnaStatusLog.text = message
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        demoRunning = false
        mainHandler.removeCallbacksAndMessages(null)
        cropController.stop()
        h264Decoder.release()
        releaseMediaPlayer()
        qrCastServer?.stop()
        dlnaManager.stop()
    }

    companion object {
        private const val HUD_TIMEOUT_MS = 5000L
        private const val TOKEN_CHARS = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789"

        private fun generateToken(): String {
            return (1..6).map { TOKEN_CHARS[Random.nextInt(TOKEN_CHARS.length)] }.joinToString("")
        }
    }
}

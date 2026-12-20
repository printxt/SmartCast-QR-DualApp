package com.smartcast.phonesender

import android.Manifest
import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions

class MainActivity : AppCompatActivity() {

    private lateinit var tvStatus: TextView
    private lateinit var etHost: EditText
    private lateinit var etPort: EditText
    private lateinit var etToken: EditText
    private lateinit var btnScanQr: Button
    private lateinit var btnOrientationMode: Button
    private lateinit var btnStartCast: Button
    private lateinit var btnStopCast: Button

    private var pairedTvName: String = "电视"
    private var pendingHost: String = ""
    private var pendingPort: Int = StreamProtocol.DEFAULT_PORT
    private var pendingToken: String = ""
    private var orientationMode: OrientationMode = OrientationMode.AUTO
    private var isCasting: Boolean = false

    private val statusReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val text = intent?.getStringExtra(ScreenCastService.EXTRA_STATUS_TEXT) ?: return
            tvStatus.text = text
            if (text.contains("停止") || text.contains("失败") || text.contains("结束") || text.contains("拒绝")) {
                isCasting = false
            } else if (text.contains("正在投屏")) {
                isCasting = true
            }
        }
    }

    private val qrLauncher = registerForActivityResult(ScanContract()) { result ->
        val contents = result.contents ?: return@registerForActivityResult
        handleQrResult(contents)
    }

    private val notificationPermLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) {
        requestScreenCapturePermission()
    }

    private val projectionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK && result.data != null) {
            val svcIntent = Intent(this, ScreenCastService::class.java).apply {
                action = ScreenCastService.ACTION_START
                putExtra(ScreenCastService.EXTRA_HOST, pendingHost)
                putExtra(ScreenCastService.EXTRA_PORT, pendingPort)
                putExtra(ScreenCastService.EXTRA_TOKEN, pendingToken)
                putExtra(ScreenCastService.EXTRA_ORIENTATION_MODE, orientationMode.name)
                putExtra(ScreenCastService.EXTRA_RESULT_CODE, result.resultCode)
                putExtra(ScreenCastService.EXTRA_RESULT_DATA, result.data)
            }
            ContextCompat.startForegroundService(this, svcIntent)
            isCasting = true
        } else {
            Toast.makeText(this, "未授予屏幕录制权限", Toast.LENGTH_SHORT).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        tvStatus = findViewById(R.id.tvStatus)
        etHost = findViewById(R.id.etHost)
        etPort = findViewById(R.id.etPort)
        etToken = findViewById(R.id.etToken)
        btnScanQr = findViewById(R.id.btnScanQr)
        btnOrientationMode = findViewById(R.id.btnOrientationMode)
        btnStartCast = findViewById(R.id.btnStartCast)
        btnStopCast = findViewById(R.id.btnStopCast)

        refreshOrientationButton()

        btnScanQr.setOnClickListener {
            val options = ScanOptions().apply {
                setDesiredBarcodeFormats(ScanOptions.QR_CODE)
                setPrompt(getString(R.string.scan_prompt))
                setBeepEnabled(false)
                setOrientationLocked(false)
            }
            qrLauncher.launch(options)
        }

        btnOrientationMode.setOnClickListener {
            orientationMode = when (orientationMode) {
                OrientationMode.AUTO -> OrientationMode.FORCE_PORTRAIT
                OrientationMode.FORCE_PORTRAIT -> OrientationMode.FORCE_LANDSCAPE
                OrientationMode.FORCE_LANDSCAPE -> OrientationMode.AUTO
            }
            refreshOrientationButton()
            if (isCasting) {
                val updateIntent = Intent(this, ScreenCastService::class.java).apply {
                    action = ScreenCastService.ACTION_SET_ORIENTATION
                    putExtra(ScreenCastService.EXTRA_ORIENTATION_MODE, orientationMode.name)
                }
                startService(updateIntent)
            }
        }

        btnStartCast.setOnClickListener {
            prepareAndStartCasting()
        }

        btnStopCast.setOnClickListener {
            val stopIntent = Intent(this, ScreenCastService::class.java).apply {
                action = ScreenCastService.ACTION_STOP
            }
            startService(stopIntent)
            isCasting = false
            tvStatus.text = getString(R.string.status_stopped)
        }

        val filter = IntentFilter(ScreenCastService.ACTION_STATUS_UPDATE)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(statusReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("DEPRECATION")
            registerReceiver(statusReceiver, filter)
        }
    }

    private fun refreshOrientationButton() {
        val label = when (orientationMode) {
            OrientationMode.AUTO -> getString(R.string.orient_mode_auto)
            OrientationMode.FORCE_PORTRAIT -> getString(R.string.orient_mode_portrait)
            OrientationMode.FORCE_LANDSCAPE -> getString(R.string.orient_mode_landscape)
        }
        btnOrientationMode.text = getString(R.string.btn_orientation_mode, label)
    }

    private fun handleQrResult(raw: String) {
        try {
            val uri = Uri.parse(raw)
            if (uri.scheme != "smartcast" || uri.host != "pair") {
                Toast.makeText(this, R.string.error_invalid_qr, Toast.LENGTH_LONG).show()
                return
            }
            val host = uri.getQueryParameter("host").orEmpty()
            val port = uri.getQueryParameter("port")?.toIntOrNull() ?: StreamProtocol.DEFAULT_PORT
            val token = uri.getQueryParameter("token").orEmpty()
            val name = uri.getQueryParameter("name") ?: "SmartCast TV"

            if (host.isBlank() || token.isBlank()) {
                Toast.makeText(this, R.string.error_invalid_qr, Toast.LENGTH_LONG).show()
                return
            }

            pairedTvName = name
            etHost.setText(host)
            etPort.setText(port.toString())
            etToken.setText(token)
            tvStatus.text = getString(R.string.status_paired, name, host, port)

            prepareAndStartCasting()
        } catch (_: Exception) {
            Toast.makeText(this, R.string.error_invalid_qr, Toast.LENGTH_LONG).show()
        }
    }

    private fun prepareAndStartCasting() {
        val host = etHost.text.toString().trim()
        val port = etPort.text.toString().trim().toIntOrNull() ?: StreamProtocol.DEFAULT_PORT
        val token = etToken.text.toString().trim().uppercase()

        if (host.isBlank() || token.isBlank()) {
            Toast.makeText(this, R.string.error_missing_fields, Toast.LENGTH_SHORT).show()
            return
        }

        pendingHost = host
        pendingPort = port
        pendingToken = token

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
            != PackageManager.PERMISSION_GRANTED
        ) {
            notificationPermLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        } else {
            requestScreenCapturePermission()
        }
    }

    private fun requestScreenCapturePermission() {
        val mpMgr = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        projectionLauncher.launch(mpMgr.createScreenCaptureIntent())
    }

    override fun onDestroy() {
        try {
            unregisterReceiver(statusReceiver)
        } catch (_: Exception) {
        }
        super.onDestroy()
    }
}

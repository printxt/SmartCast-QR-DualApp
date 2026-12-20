package com.smartcast.tvreceiver.cast

import android.media.MediaCodec
import android.media.MediaFormat
import android.os.Build
import android.util.Log
import android.view.Surface
import java.nio.ByteBuffer

/**
 * Low-latency H.264 (video/avc) hardware decoder rendering directly to a TextureView Surface.
 * Automatically reconfigures when phone rotation or resolution metadata changes.
 */
class H264SurfaceDecoder(private val onError: (String) -> Unit) {

    private var codec: MediaCodec? = null
    private var outputSurface: Surface? = null
    private var currentWidth: Int = 0
    private var currentHeight: Int = 0
    private var csdBuffer: ByteArray? = null
    private val bufferInfo = MediaCodec.BufferInfo()
    private val lock = Any()

    fun setSurface(surface: Surface?) {
        synchronized(lock) {
            outputSurface = surface
            if (surface == null) {
                releaseLocked()
            } else if (currentWidth > 0 && currentHeight > 0 && csdBuffer != null) {
                configureLocked(currentWidth, currentHeight, csdBuffer)
            }
        }
    }

    fun updateMetadata(width: Int, height: Int) {
        synchronized(lock) {
            val safeW = width.coerceAtLeast(16)
            val safeH = height.coerceAtLeast(16)
            val sizeChanged = (safeW != currentWidth || safeH != currentHeight)
            currentWidth = safeW
            currentHeight = safeH
            if (sizeChanged && outputSurface != null && csdBuffer != null) {
                configureLocked(currentWidth, currentHeight, csdBuffer)
            }
        }
    }

    fun updateConfig(csd: ByteArray) {
        synchronized(lock) {
            csdBuffer = csd.copyOf()
            if (outputSurface != null && currentWidth > 0 && currentHeight > 0) {
                configureLocked(currentWidth, currentHeight, csdBuffer)
            }
        }
    }

    fun decodeFrame(nalBytes: ByteArray, ptsUs: Long, flags: Int) {
        synchronized(lock) {
            val decoder = codec ?: run {
                if (outputSurface != null && currentWidth > 0 && currentHeight > 0) {
                    configureLocked(currentWidth, currentHeight, csdBuffer)
                    codec
                } else {
                    null
                }
            } ?: return

            try {
                val inputIndex = decoder.dequeueInputBuffer(TIMEOUT_US)
                if (inputIndex >= 0) {
                    val inputBuffer: ByteBuffer? = decoder.getInputBuffer(inputIndex)
                    inputBuffer?.clear()
                    inputBuffer?.put(nalBytes)
                    decoder.queueInputBuffer(inputIndex, 0, nalBytes.size, ptsUs, flags)
                }

                var outputIndex = decoder.dequeueOutputBuffer(bufferInfo, 0L)
                while (outputIndex >= 0) {
                    decoder.releaseOutputBuffer(outputIndex, true)
                    outputIndex = decoder.dequeueOutputBuffer(bufferInfo, 0L)
                }
            } catch (e: Exception) {
                Log.w(TAG, "Decode error: ${e.message}")
            }
        }
    }

    fun release() {
        synchronized(lock) {
            releaseLocked()
            csdBuffer = null
            currentWidth = 0
            currentHeight = 0
        }
    }

    private fun configureLocked(width: Int, height: Int, csd: ByteArray?) {
        releaseLocked()
        val surface = outputSurface ?: return
        try {
            val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height)
            if (csd != null && csd.isNotEmpty()) {
                format.setByteBuffer("csd-0", ByteBuffer.wrap(csd))
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                format.setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
            }
            val newCodec = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
            newCodec.configure(format, surface, null, 0)
            newCodec.start()
            codec = newCodec
            Log.i(TAG, "H264 decoder configured: ${width}x${height}")
        } catch (e: Exception) {
            Log.e(TAG, "Failed to configure H264 decoder", e)
            onError("解码器初始化失败: ${e.message}")
            releaseLocked()
        }
    }

    private fun releaseLocked() {
        try {
            codec?.stop()
        } catch (_: Exception) {
        }
        try {
            codec?.release()
        } catch (_: Exception) {
        }
        codec = null
    }

    companion object {
        private const val TAG = "H264SurfaceDecoder"
        private const val TIMEOUT_US = 10_000L
    }
}

package com.github.digitallyrefined.androidipcamera.helpers

import android.content.Context
import android.hardware.display.DisplayManager
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.util.DisplayMetrics
import android.util.Log
import android.view.Surface
import android.view.WindowManager

/**
 * User-consented screen capture encoded as an independent H.264 source for the RTSP server.
 * The caller must put its service in the mediaProjection foreground-service state before
 * constructing this class. A projection token is single-use on Android 14+.
 */
internal class ScreenCaptureStreamer(
    context: Context,
    resultCode: Int,
    resultData: android.content.Intent,
    private val onFrame: (ByteArray, Boolean, Long) -> Unit,
    private val onStopped: () -> Unit
) {
    private val projection: MediaProjection
    private val encoder: H264HardwareEncoder
    private val display: android.hardware.display.VirtualDisplay
    private val callback = object : MediaProjection.Callback() {
        override fun onStop() {
            stopInternal(notify = true)
        }
    }
    @Volatile private var stopped = false
    private val inputSurface: Surface

    init {
        val manager = context.getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        projection = manager.getMediaProjection(resultCode, resultData)
            ?: throw IllegalStateException("Android did not grant a screen-capture session")

        val metrics = DisplayMetrics()
        @Suppress("DEPRECATION")
        val windowManager = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        @Suppress("DEPRECATION")
        windowManager.defaultDisplay.getRealMetrics(metrics)

        // Keep the source within broadly supported hardware encoder limits and make dimensions even.
        val scale = minOf(1f, 1920f / metrics.widthPixels, 1080f / metrics.heightPixels)
        val width = ((metrics.widthPixels * scale).toInt() / 2) * 2
        val height = ((metrics.heightPixels * scale).toInt() / 2) * 2
        val fps = 15
        val bitrate = (width * height * fps / 18).coerceIn(700_000, 5_000_000)

        encoder = try {
            H264HardwareEncoder(
                width = width,
                height = height,
                frameRate = fps,
                bitRate = bitrate,
                useSurface = true,
                keyFrameIntervalSec = 1
            ) { bytes, key, pts -> onFrame(bytes, key, pts) }
        } catch (e: Exception) {
            projection.stop()
            throw e
        }

        inputSurface = encoder.inputSurface ?: run {
            encoder.stop()
            encoder.release()
            projection.stop()
            throw IllegalStateException("H.264 encoder did not provide an input surface")
        }
        encoder.hasSurfaceBeenProvided = true

        projection.registerCallback(callback, android.os.Handler(context.mainLooper))
        val createdDisplay = try {
            projection.createVirtualDisplay(
                "AndroidIPCamera-Screen",
                width,
                height,
                metrics.densityDpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                inputSurface,
                null,
                null
            )
        } catch (e: Exception) {
            inputSurface.release()
            encoder.stop()
            encoder.release()
            projection.unregisterCallback(callback)
            projection.stop()
            throw e
        }
        display = createdDisplay ?: run {
            inputSurface.release()
            encoder.stop()
            encoder.release()
            projection.unregisterCallback(callback)
            projection.stop()
            throw IllegalStateException("Could not create the screen virtual display")
        }
        Log.i(TAG, "Screen capture started at ${width}x${height} @${fps}fps")
    }

    fun requestKeyFrame() = encoder.requestKeyFrame()

    fun stop() = stopInternal(notify = false)

    @Synchronized
    private fun stopInternal(notify: Boolean) {
        if (stopped) return
        stopped = true
        try { display.release() } catch (_: Exception) {}
        try { projection.unregisterCallback(callback) } catch (_: Exception) {}
        try { projection.stop() } catch (_: Exception) {}
        try { inputSurface.release() } catch (_: Exception) {}
        try { encoder.stop() } catch (_: Exception) {}
        try { encoder.release() } catch (_: Exception) {}
        Log.i(TAG, "Screen capture stopped")
        if (notify) onStopped()
    }

    private companion object { const val TAG = "ScreenCaptureStreamer" }
}

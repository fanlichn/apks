package com.example

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.util.Base64
import android.util.DisplayMetrics
import android.view.WindowManager
import java.io.ByteArrayOutputStream
import kotlin.math.roundToInt

data class ScreenDimensions(
    val width: Int,
    val height: Int,
    val densityDpi: Int
)

data class CaptureResult(
    val base64: String,
    val width: Int,
    val height: Int
)

class ScreenCaptureManager(private val context: Context) {

    private val projectionManager =
        context.getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager

    private var mediaProjection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private var handlerThread: HandlerThread? = null
    private var captureHandler: Handler? = null

    @Volatile
    private var lastCaptureResult: CaptureResult? = null

    private val lock = Any()

    val isReady: Boolean
        get() = mediaProjection != null && imageReader != null

    fun getScreenDimensions(): ScreenDimensions {
        val windowManager = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val density = context.resources.displayMetrics.densityDpi
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val bounds = windowManager.currentWindowMetrics.bounds
            ScreenDimensions(bounds.width(), bounds.height(), density)
        } else {
            @Suppress("DEPRECATION")
            val metrics = DisplayMetrics()
            @Suppress("DEPRECATION")
            windowManager.defaultDisplay.getRealMetrics(metrics)
            ScreenDimensions(metrics.widthPixels, metrics.heightPixels, metrics.densityDpi)
        }
    }

    fun start(resultCode: Int, data: Intent) {
        synchronized(lock) {
            stopInternal()

            val dims = getScreenDimensions()
            val thread = HandlerThread("ScreenCaptureThread").apply { start() }
            val handler = Handler(thread.looper)
            handlerThread = thread
            captureHandler = handler

            val projection = projectionManager.getMediaProjection(resultCode, data)
                ?: throw IllegalStateException("MediaProjection returned null")

            projection.registerCallback(object : MediaProjection.Callback() {
                override fun onStop() {
                    AgentStateBus.log("[截图] MediaProjection 会话已停止")
                    stop()
                }
            }, handler)

            val reader = ImageReader.newInstance(
                dims.width,
                dims.height,
                PixelFormat.RGBA_8888,
                2
            )

            val display = projection.createVirtualDisplay(
                "GameTestAgentDisplay",
                dims.width,
                dims.height,
                dims.densityDpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                reader.surface,
                null,
                handler
            )

            mediaProjection = projection
            imageReader = reader
            virtualDisplay = display
            lastCaptureResult = null
            AgentStateBus.setMediaProjectionReady(true)
            AgentStateBus.log("[截图] VirtualDisplay 已启动 (${dims.width}x${dims.height})")
        }
    }

    fun captureLatestFrameAsBase64(maxWidth: Int = 720, quality: Int = 75): CaptureResult? {
        val reader = synchronized(lock) { imageReader } ?: return null

        var image = reader.acquireLatestImage()
        if (image == null) {
            val maxAttempts = if (lastCaptureResult == null) 12 else 2
            repeat(maxAttempts) {
                Thread.sleep(50)
                image = reader.acquireLatestImage()
                if (image != null) return@repeat
            }
        }

        val acquiredImage = image
        if (acquiredImage == null) {
            return lastCaptureResult
        }

        var fullBitmap: Bitmap? = null
        var croppedBitmap: Bitmap? = null
        var scaledBitmap: Bitmap? = null

        return try {
            val width = acquiredImage.width
            val height = acquiredImage.height
            val plane = acquiredImage.planes[0]
            val buffer = plane.buffer
            val pixelStride = plane.pixelStride
            val rowStride = plane.rowStride
            val rowPadding = rowStride - pixelStride * width
            val bitmapWidth = width + rowPadding / pixelStride

            fullBitmap = Bitmap.createBitmap(bitmapWidth, height, Bitmap.Config.ARGB_8888)
            fullBitmap.copyPixelsFromBuffer(buffer)

            croppedBitmap = if (bitmapWidth != width) {
                Bitmap.createBitmap(fullBitmap, 0, 0, width, height)
            } else {
                fullBitmap
            }

            val finalBitmap: Bitmap
            val outWidth: Int
            val outHeight: Int
            if (width > maxWidth) {
                outWidth = maxWidth
                outHeight = ((height.toFloat() / width.toFloat()) * maxWidth)
                    .roundToInt()
                    .coerceAtLeast(1)
                scaledBitmap = Bitmap.createScaledBitmap(croppedBitmap, outWidth, outHeight, true)
                finalBitmap = scaledBitmap
            } else {
                outWidth = width
                outHeight = height
                finalBitmap = croppedBitmap
            }

            val outputStream = ByteArrayOutputStream()
            finalBitmap.compress(Bitmap.CompressFormat.JPEG, quality, outputStream)
            val base64 = Base64.encodeToString(outputStream.toByteArray(), Base64.NO_WRAP)

            CaptureResult(base64, outWidth, outHeight).also {
                lastCaptureResult = it
            }
        } finally {
            acquiredImage.close()
            if (scaledBitmap != null && !scaledBitmap.isRecycled) {
                scaledBitmap.recycle()
            }
            if (croppedBitmap != null && croppedBitmap !== fullBitmap && !croppedBitmap.isRecycled) {
                croppedBitmap.recycle()
            }
            if (fullBitmap != null && !fullBitmap.isRecycled) {
                fullBitmap.recycle()
            }
        }
    }

    fun stop() {
        synchronized(lock) {
            stopInternal()
        }
    }

    private fun stopInternal() {
        virtualDisplay?.release()
        virtualDisplay = null

        imageReader?.close()
        imageReader = null

        mediaProjection?.stop()
        mediaProjection = null

        handlerThread?.quitSafely()
        handlerThread = null
        captureHandler = null

        lastCaptureResult = null
        AgentStateBus.setMediaProjectionReady(false)
    }
}

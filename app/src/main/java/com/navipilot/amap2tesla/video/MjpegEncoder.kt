package com.navipilot.amap2tesla.video

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.PixelFormat
import android.graphics.Rect
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.view.Surface
import java.io.ByteArrayOutputStream

class MjpegEncoder(
    private val width: Int,
    private val height: Int,
    private val frameStore: LatestFrameStore,
    fps: Int = 30,
    quality: Int = 72
) : AutoCloseable {
    /** P2-11：质量可运行时调整；只在编码线程读取，用 Volatile 保证可见性。 */
    @Volatile
    private var currentQuality = quality.coerceIn(1, 100)
    private val thread = HandlerThread("Amap2Tesla-mjpeg").apply { start() }
    private val handler = Handler(thread.looper)
    private val reader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 2)
    private val output = ByteArrayOutputStream(512 * 1024)
    private var paddedBitmap: Bitmap? = null
    private var croppedBitmap: Bitmap? = null
    private var cropCanvas: Canvas? = null
    private val cropRect = Rect(0, 0, width, height)
    private val framePacer = FramePacer(fps)
    @Volatile private var closed = false

    val surface: Surface
        get() = reader.surface

    init {
        reader.setOnImageAvailableListener({ source ->
            if (closed) return@setOnImageAvailableListener
            val image = try {
                source.acquireLatestImage()
            } catch (error: IllegalStateException) {
                if (!closed) Log.e("MjpegEncoder", "Cannot acquire projection image", error)
                null
            } ?: return@setOnImageAvailableListener
            val bitmap = try {
                if (!framePacer.shouldEncode(System.nanoTime())) return@setOnImageAvailableListener

                val plane = image.planes.firstOrNull() ?: return@setOnImageAvailableListener
                val pixelStride = plane.pixelStride
                val rowStride = plane.rowStride
                if (pixelStride <= 0 || rowStride < width * pixelStride) {
                    Log.e("MjpegEncoder", "Invalid image stride: pixel=$pixelStride row=$rowStride")
                    return@setOnImageAvailableListener
                }
                val paddedWidth = rowStride / pixelStride
                ensureBitmaps(paddedWidth)

                plane.buffer.rewind()
                paddedBitmap!!.copyPixelsFromBuffer(plane.buffer)
                if (paddedWidth == width) {
                    paddedBitmap!!
                } else {
                    cropCanvas!!.drawBitmap(paddedBitmap!!, cropRect, cropRect, null)
                    croppedBitmap!!
                }
            } finally {
                image.close()
            }
            if (closed) return@setOnImageAvailableListener
            output.reset()
            if (bitmap.compress(Bitmap.CompressFormat.JPEG, currentQuality, output)) {
                synchronized(this) {
                    if (!closed) frameStore.publish(output.toByteArray())
                }
            } else {
                Log.e("MjpegEncoder", "Projection JPEG compression failed")
            }
        }, handler)
    }

    private fun ensureBitmaps(paddedWidth: Int) {
        if (paddedBitmap?.width != paddedWidth || paddedBitmap?.height != height) {
            paddedBitmap?.recycle()
            paddedBitmap = Bitmap.createBitmap(paddedWidth, height, Bitmap.Config.ARGB_8888)
        }
        if (paddedWidth != width &&
            (croppedBitmap?.width != width || croppedBitmap?.height != height)
        ) {
            croppedBitmap?.recycle()
            croppedBitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
            cropCanvas = Canvas(croppedBitmap!!)
        }
    }

    /**
     * P2-11：运行时切换帧率与 JPEG 质量，不重建 ImageReader / Surface。
     * 这样自适应档位不会触发虚拟屏重建，也就不会打断正在运行的导航。
     */
    @Synchronized
    fun updateProfile(fps: Int, quality: Int) {
        if (closed) return
        framePacer.updateFps(fps)
        currentQuality = quality.coerceIn(1, 100)
    }

    @Synchronized
    override fun close() {
        if (closed) return
        closed = true
        reader.setOnImageAvailableListener(null, null)
        // Cleanup runs after any in-flight compression, not concurrently with bitmap access.
        if (!handler.post { releaseResources(); thread.quitSafely() }) {
            releaseResources()
            thread.quitSafely()
        }
    }

    private fun releaseResources() {
        reader.close()
        paddedBitmap?.recycle()
        croppedBitmap?.recycle()
        paddedBitmap = null
        croppedBitmap = null
        cropCanvas = null
    }
}

internal class FramePacer(fps: Int) {
    @Volatile
    private var intervalNanos = intervalFor(fps)
    @Volatile
    private var toleranceNanos = minOf(2_000_000L, intervalNanos / 10)
    private var nextFrameAtNanos: Long? = null

    /** P2-11：换档后重置节拍，避免用旧帧率的 deadline 继续压帧。 */
    @Synchronized
    fun updateFps(fps: Int) {
        intervalNanos = intervalFor(fps)
        toleranceNanos = minOf(2_000_000L, intervalNanos / 10)
        nextFrameAtNanos = null
    }

    @Synchronized
    fun shouldEncode(nowNanos: Long): Boolean {
        val deadline = nextFrameAtNanos
        if (deadline != null && nowNanos + toleranceNanos < deadline) return false
        nextFrameAtNanos = if (deadline == null) nowNanos + intervalNanos else {
            deadline + ((nowNanos - deadline).coerceAtLeast(0) / intervalNanos + 1) * intervalNanos
        }
        return true
    }

    companion object {
        private fun intervalFor(fps: Int): Long =
            1_000_000_000L / fps.also { require(it > 0) { "FPS must be positive" } }
    }
}

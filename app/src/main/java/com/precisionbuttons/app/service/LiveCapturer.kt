package com.precisionbuttons.app.service

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper

/**
 * Owns a MediaProjection session and turns it into a stream of full-screen [Bitmap] frames for the
 * magnify zones. This is the "live video" pixel source: unlike the accessibility screenshot (rate
 * limited to ~2fps), the projection VirtualDisplay delivers frames continuously (30-60fps), which
 * the service crops per zone.
 *
 * Frames are produced on a background thread (a reused full-frame bitmap is filled from the latest
 * image) and delivered on the main thread via [onFrame]. The caller must NOT recycle or hold the
 * bitmap past the next frame — it is reused. [onStopped] fires if the projection ends (user taps the
 * cast "stop", or the system revokes it).
 */
class LiveCapturer(
    private val context: Context,
    private val onFrame: (Bitmap) -> Unit,
    private val onStopped: () -> Unit
) {
    private var projection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private var thread: HandlerThread? = null
    private var bgHandler: Handler? = null
    private val mainHandler = Handler(Looper.getMainLooper())

    private var frameBitmap: Bitmap? = null
    private var width = 0
    private var height = 0
    @Volatile private var running = false
    // True while a frame is being consumed on the main thread. Additional images that arrive are
    // drained (so the producer isn't blocked) but skipped, so we never build a backlog or overwrite
    // the shared frame bitmap while the main thread is still reading it. Effect: we process frames at
    // whatever rate the main thread sustains and drop the rest — natural, jank-free frame pacing.
    @Volatile private var frameInFlight = false

    val isRunning: Boolean get() = running

    private val projectionCallback = object : MediaProjection.Callback() {
        override fun onStop() {
            // The projection ended (user stopped casting or system revoked). Tear down and notify.
            stop()
            mainHandler.post { onStopped() }
        }
    }

    /**
     * Starts capture from a granted projection [resultCode]/[data] at the given display size. Returns
     * true if the pipeline started. On Android 14+ the owning service must already be a
     * mediaProjection-typed foreground service before this is called.
     */
    fun start(resultCode: Int, data: Intent, w: Int, h: Int, densityDpi: Int): Boolean {
        if (running) return true
        if (w <= 0 || h <= 0) return false
        val mpm = context.getSystemService(Context.MEDIA_PROJECTION_SERVICE) as? MediaProjectionManager
            ?: return false
        val proj = runCatching { mpm.getMediaProjection(resultCode, data) }.getOrNull() ?: return false

        width = w
        height = h
        val ht = HandlerThread("pb-live-capture").apply { start() }
        val handler = Handler(ht.looper)

        // Android 14+ requires a registered callback before creating the virtual display.
        runCatching { proj.registerCallback(projectionCallback, handler) }

        val reader = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 2)
        val vd = runCatching {
            proj.createVirtualDisplay(
                "pb-live",
                w, h, densityDpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                reader.surface,
                null,
                handler
            )
        }.getOrNull()
        if (vd == null) {
            runCatching { reader.close() }
            runCatching { proj.unregisterCallback(projectionCallback) }
            ht.quitSafely()
            return false
        }

        reader.setOnImageAvailableListener({ r -> onImage(r) }, handler)

        projection = proj
        imageReader = reader
        virtualDisplay = vd
        thread = ht
        bgHandler = handler
        running = true
        return true
    }

    private fun onImage(reader: ImageReader) {
        if (!running) return
        val image = runCatching { reader.acquireLatestImage() }.getOrNull() ?: return
        try {
            // Still consuming the previous frame on the main thread: drain this image (close in
            // finally) but skip the expensive copy/post, so we don't backlog or race the shared bmp.
            if (frameInFlight) return
            val plane = image.planes[0]
            val pixelStride = plane.pixelStride
            val rowStride = plane.rowStride
            // The buffer row may be padded (rowStride > width*pixelStride); build the bitmap at the
            // padded width, then the real content occupies the left [width] columns.
            val bufferWidth = if (pixelStride > 0) rowStride / pixelStride else width
            var bmp = frameBitmap
            if (bmp == null || bmp.width != bufferWidth || bmp.height != height) {
                bmp?.recycle()
                bmp = Bitmap.createBitmap(bufferWidth, height, Bitmap.Config.ARGB_8888)
                frameBitmap = bmp
            }
            plane.buffer.rewind()
            bmp!!.copyPixelsFromBuffer(plane.buffer)
            frameInFlight = true
            mainHandler.post {
                try {
                    if (running) onFrame(bmp!!)
                } finally {
                    // Main thread is done reading the shared bitmap; allow the next frame.
                    frameInFlight = false
                }
            }
        } catch (_: Throwable) {
            frameInFlight = false
            // Drop this frame; the next one will come along.
        } finally {
            runCatching { image.close() }
        }
    }

    /** The captured frame's usable width (may be less than the bitmap width due to row padding). */
    val contentWidth: Int get() = width
    val contentHeight: Int get() = height

    fun stop() {
        if (!running && projection == null) return
        running = false
        runCatching { virtualDisplay?.release() }
        virtualDisplay = null
        runCatching { imageReader?.close() }
        imageReader = null
        projection?.let { p ->
            runCatching { p.unregisterCallback(projectionCallback) }
            runCatching { p.stop() }
        }
        projection = null
        thread?.quitSafely()
        thread = null
        bgHandler = null
        frameBitmap?.recycle()
        frameBitmap = null
    }
}

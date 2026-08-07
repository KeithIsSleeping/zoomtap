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
    private val onFrame: (bmp: Bitmap, contentW: Int, contentH: Int) -> Unit,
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
    // When the in-flight gate was raised. If a posted frame is ever lost (e.g. the consumer is torn
    // down mid-flight) the gate could wedge true and freeze the feed forever; if it's been held far
    // longer than any real frame, we force-release it so the next image is processed.
    @Volatile private var frameInFlightSince = 0L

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
            // Release the single-use projection token too; otherwise it (and the system recording
            // indicator) leaks until the process dies and the consent can't be reused this session.
            runCatching { proj.stop() }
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
            // Safety: if the gate has been held far longer than any real frame, the posted consumer
            // was lost (e.g. torn down mid-flight) — force-release so the feed can't wedge forever.
            if (frameInFlight) {
                if (android.os.SystemClock.uptimeMillis() - frameInFlightSince < GATE_STALE_MS) return
                frameInFlight = false
            }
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
            frameInFlightSince = android.os.SystemClock.uptimeMillis()
            // Capture the exact content dims that produced THIS frame, so the consumer's crop scale
            // always matches the frame it's handed (never a stale service-side size during a resize).
            val cw = width
            val ch = height
            mainHandler.post {
                try {
                    if (running) onFrame(bmp!!, cw, ch)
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

    /**
     * Resizes the capture to a new display size (e.g. after a rotation). Without this, the
     * VirtualDisplay keeps producing frames at the size it was created with, so a portrait→landscape
     * flip leaves the mirror letterboxed and scaled into the old aspect ratio — the crop then pulls
     * from the wrong screen region (its coordinates no longer line up with the source outline).
     *
     * We fully RECREATE the VirtualDisplay + ImageReader at the new size rather than calling
     * VirtualDisplay.resize()/setSurface(): on an AUTO_MIRROR display those don't reliably re-fit the
     * mirrored content to the new surface (it stays letterboxed into the old aspect on many devices),
     * whereas a freshly created auto-mirror display always mirrors the current screen cleanly and
     * screen-aligned. The MediaProjection token is reused (only the virtual display is remade).
     *
     * Runs on the capture thread so it can't race [onImage]; no-op if not running or size unchanged.
     */
    fun resize(w: Int, h: Int, densityDpi: Int) {
        if (!running || w <= 0 || h <= 0) return
        val handler = bgHandler ?: return
        handler.post {
            if (!running) return@post
            if (w == width && h == height) return@post
            val proj = projection ?: return@post
            val newReader = runCatching {
                ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 2)
            }.getOrNull() ?: return@post
            newReader.setOnImageAvailableListener({ r -> onImage(r) }, handler)
            val newVd = runCatching {
                proj.createVirtualDisplay(
                    "pb-live",
                    w, h, densityDpi,
                    DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                    newReader.surface,
                    null,
                    handler
                )
            }.getOrNull()
            if (newVd == null) {
                // Couldn't remake it; keep the old display running rather than going black.
                runCatching { newReader.close() }
                return@post
            }
            val oldVd = virtualDisplay
            val oldReader = imageReader
            virtualDisplay = newVd
            imageReader = newReader
            width = w
            height = h
            // Don't touch frameInFlight here: it guards the shared frame bitmap against being
            // recycled while the main thread is still reading it. It clears itself when the in-flight
            // consumer finishes (or via the stale-gate safety), and the next image rebuilds the
            // bitmap at the new size.
            runCatching { oldVd?.release() }
            runCatching { oldReader?.close() }
        }
    }

    fun stop() {
        if (!running && projection == null) return
        // Flip running synchronously so onImage bails immediately and no new frames are processed.
        running = false
        // Snapshot + detach the owned resources, then tear them down on the capture thread so we
        // never close the reader / recycle the shared frame bitmap while onImage is mid-read on the
        // bg thread (a native buffer access there can't be guarded by a Kotlin try/catch).
        val handler = bgHandler
        val ht = thread
        val vd = virtualDisplay
        val reader = imageReader
        val proj = projection
        val bmp = frameBitmap
        virtualDisplay = null
        imageReader = null
        projection = null
        thread = null
        bgHandler = null
        frameBitmap = null

        val teardown = Runnable {
            runCatching { vd?.release() }
            runCatching { reader?.close() }
            proj?.let { p ->
                runCatching { p.unregisterCallback(projectionCallback) }
                runCatching { p.stop() }
            }
            runCatching { bmp?.recycle() }
            ht?.quitSafely()
        }
        // Prefer the capture thread (serializes with onImage). If it's gone or the post fails, run
        // inline so resources are never leaked.
        if (handler != null && ht != null && ht.isAlive && handler.post(teardown)) return
        teardown.run()
    }

    private companion object {
        // Max plausible time to consume one frame on the main thread; past this the gate is assumed
        // wedged (lost consumer) and force-released so the live feed can recover.
        const val GATE_STALE_MS = 750L
    }
}

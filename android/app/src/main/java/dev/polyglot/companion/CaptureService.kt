package dev.polyglot.companion

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.IBinder
import android.util.DisplayMetrics
import android.view.WindowManager
import java.io.ByteArrayOutputStream
import java.util.concurrent.TimeUnit

/** User-consented, bounded JPEG capture. Frames are never written to disk. */
class CaptureService : Service() {
    private var projection: MediaProjection? = null
    init { instance = this }
    private var reader: ImageReader? = null
    private var display: VirtualDisplay? = null
    private val frameLock = Any()
    @Volatile private var latestJpeg: ByteArray? = null
    @Volatile private var latestFrameAt: Long = 0L
    @Volatile private var stopping = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) { stopCapture(); return START_NOT_STICKY }
        if (intent?.action != ACTION_START || projection != null) { if (projection == null) stopSelf(); return START_NOT_STICKY }
        stopping = false
        startForeground(NOTIFICATION_ID, notification())
        val code = intent.getIntExtra(EXTRA_RESULT_CODE, 0)
        val data = intent.getParcelableExtraCompat(EXTRA_DATA)
        if (data == null) { stopCapture(); return START_NOT_STICKY }
        try {
            val manager = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            projection = manager.getMediaProjection(code, data)
            val p = projection ?: error("media_projection_unavailable")
            p.registerCallback(object : MediaProjection.Callback() {
                override fun onStop() { stopCapture() }
            }, android.os.Handler(mainLooper))
            val metrics = DisplayMetrics()
            @Suppress("DEPRECATION")
            (getSystemService(WINDOW_SERVICE) as WindowManager).defaultDisplay.getRealMetrics(metrics)
            val scale = minOf(1f, 1280f / metrics.widthPixels, 720f / metrics.heightPixels)
            val width = (metrics.widthPixels * scale).toInt().coerceAtLeast(1)
            val height = (metrics.heightPixels * scale).toInt().coerceAtLeast(1)
            val density = metrics.densityDpi
            val r = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 2)
            reader = r
            r.setOnImageAvailableListener({ source ->
                val image = runCatching { source.acquireLatestImage() }.getOrNull() ?: return@setOnImageAvailableListener
                image.use {
                    val plane = it.planes[0]
                    val buffer = plane.buffer
                    val pixelStride = plane.pixelStride
                    val rowStride = plane.rowStride
                    val rowPadding = rowStride - pixelStride * width
                    val paddedWidth = width + rowPadding / pixelStride
                    val bitmap = Bitmap.createBitmap(paddedWidth, height, Bitmap.Config.ARGB_8888)
                    bitmap.copyPixelsFromBuffer(buffer)
                    val cropped = if (paddedWidth != width) Bitmap.createBitmap(bitmap, 0, 0, width, height) else bitmap
                    val out = ByteArrayOutputStream()
                    cropped.compress(Bitmap.CompressFormat.JPEG, 65, out)
                    val bytes = out.toByteArray()
                    if (bytes.size <= MAX_FRAME_BYTES) synchronized(frameLock) { latestJpeg = bytes; latestFrameAt = System.currentTimeMillis() }
                    if (cropped !== bitmap) cropped.recycle()
                    bitmap.recycle()
                }
            }, android.os.Handler(mainLooper))
            display = p.createVirtualDisplay("PolyglotCompanion", width, height, density,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, r.surface, null, null)
            isActive = true
        } catch (_: Exception) { stopCapture() }
        return START_NOT_STICKY
    }

    fun captureJpeg(timeoutMs: Long = 2_500): ByteArray? {
        if (!isActive) return null
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            synchronized(frameLock) {
                val frame = latestJpeg
                if (frame != null && System.currentTimeMillis() - latestFrameAt <= 2_000L) return frame.copyOf()
            }
            try { Thread.sleep(80) } catch (_: InterruptedException) { Thread.currentThread().interrupt(); return null }
        }
        return null
    }

    private fun stopCapture() {
        if (stopping) return
        stopping = true
        isActive = false
        runCatching { display?.release() }; display = null
        runCatching { reader?.close() }; reader = null
        val oldProjection = projection
        projection = null
        runCatching { oldProjection?.stop() }
        synchronized(frameLock) { latestJpeg = null; latestFrameAt = 0L }
        if (Build.VERSION.SDK_INT >= 24) stopForeground(STOP_FOREGROUND_REMOVE) else @Suppress("DEPRECATION") stopForeground(true)
        stopSelf()
    }

    private fun notification(): Notification {
        val manager = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= 26) manager.createNotificationChannel(NotificationChannel(CHANNEL, "Screen sharing", NotificationManager.IMPORTANCE_LOW))
        val builder = if (Build.VERSION.SDK_INT >= 26) Notification.Builder(this, CHANNEL) else Notification.Builder(this)
        return builder.setContentTitle("Polyglot Companion: captura ativa")
            .setContentText("Captura autorizada pelo Android. Pare pelo aplicativo a qualquer momento.")
            .setSmallIcon(android.R.drawable.ic_menu_view).setOngoing(true).build()
    }

    override fun onDestroy() { stopping = true; if (instance === this) instance = null; isActive = false; runCatching { display?.release() }; display = null; runCatching { reader?.close() }; reader = null; val old = projection; projection = null; runCatching { old?.stop() }; super.onDestroy() }

    companion object {
        @Volatile private var instance: CaptureService? = null
        fun captureJpeg(context: android.content.Context): ByteArray? = instance?.captureJpeg()

        @Volatile var isActive: Boolean = false
            private set
        const val ACTION_START = "dev.polyglot.companion.START_CAPTURE"
        const val ACTION_STOP = "dev.polyglot.companion.STOP_CAPTURE"
        const val EXTRA_RESULT_CODE = "result_code"
        const val EXTRA_DATA = "projection_data"
        private const val CHANNEL = "polyglot_capture"
        private const val NOTIFICATION_ID = 701
        const val MAX_FRAME_BYTES = 280 * 1024
    }
}

@Suppress("DEPRECATION")
private fun Intent.getParcelableExtraCompat(name: String): Intent? =
    if (Build.VERSION.SDK_INT >= 33) getParcelableExtra(name, Intent::class.java) else getParcelableExtra(name)

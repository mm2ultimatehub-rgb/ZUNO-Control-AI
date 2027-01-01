package ai.zuno.control.capture

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.Matrix
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.util.Base64
import ai.zuno.control.BridgeUiState
import java.io.ByteArrayOutputStream
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.max
import kotlin.math.min

class ScreenCaptureService : Service() {
    private var projection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private var workerThread: HandlerThread? = null
    private var workerHandler: Handler? = null
    private var projectionCallback: MediaProjection.Callback? = null
    private val lastFrameProcessedAt = AtomicLong(0L)
    // Reuse the compression buffer on the capture worker to reduce per-frame allocations.
    private val frameOutput = ReusableFrameOutputStream(512 * 1024)
    private var released = false

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopCapture()
            return START_NOT_STICKY
        }

        if (projection != null) return START_NOT_STICKY

        val resultCode = intent?.getIntExtra(EXTRA_RESULT_CODE, 0) ?: 0
        val resultData = if (Build.VERSION.SDK_INT >= 33) {
            intent?.getParcelableExtra(EXTRA_RESULT_DATA, Intent::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent?.getParcelableExtra(EXTRA_RESULT_DATA)
        }

        if (resultCode == 0 || resultData == null) {
            BridgeUiState.updateCapture("Ekran paylaşımı başlatılamadı")
            stopSelf(startId)
            return START_NOT_STICKY
        }

        try {
            startCapture(resultCode, resultData)
        } catch (error: Exception) {
            BridgeUiState.updateCapture("Ekran paylaşımı hatası: " + (error.message ?: "bilinmiyor"))
            stopCapture()
        }
        return START_NOT_STICKY
    }

    private fun startCapture(resultCode: Int, resultData: Intent) {
        val notification = buildNotification()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }

        val manager = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val activeProjection = manager.getMediaProjection(resultCode, resultData)
            ?: throw IllegalStateException("Android ekran paylaşımını başlatamadı.")
        projection = activeProjection

        workerThread = HandlerThread("ZunoScreenCapture").also { it.start() }
        workerHandler = Handler(workerThread!!.looper)

        projectionCallback = object : MediaProjection.Callback() {
            override fun onStop() {
                BridgeUiState.updateCapture("Ekran paylaşımı Android tarafından durduruldu")
                stopCapture(stopProjection = false)
            }

            override fun onCapturedContentResize(width: Int, height: Int) {
                if (width > 0 && height > 0) {
                    workerHandler?.post { resizeCaptureSurface(width, height) }
                }
            }

            override fun onCapturedContentVisibilityChanged(isVisible: Boolean) {
                if (!isVisible) {
                    latestCapturedFrame = null
                    BridgeUiState.updateCapture("Paylaşılan uygulama görünmüyor")
                } else {
                    BridgeUiState.updateCapture("Ekran paylaşımı açık · Android bildirimi etkin")
                }
            }
        }
        activeProjection.registerCallback(projectionCallback!!, workerHandler)

        val metrics = resources.displayMetrics
        val width = metrics.widthPixels.coerceAtLeast(1)
        val height = metrics.heightPixels.coerceAtLeast(1)
        val density = metrics.densityDpi

        val reader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 2)
        imageReader = reader
        reader.setOnImageAvailableListener({ source ->
            processLatestImage(source)
        }, workerHandler)

        virtualDisplay = activeProjection.createVirtualDisplay(
            "ZUNO Control AI screen",
            width,
            height,
            density,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            reader.surface,
            null,
            workerHandler
        ) ?: throw IllegalStateException("Ekran yakalama yüzeyi oluşturulamadı.")

        BridgeUiState.updateCapture("Ekran paylaşımı açık · Android bildirimi etkin")
    }

    private fun resizeCaptureSurface(width: Int, height: Int) {
        if (released || projection == null || width <= 0 || height <= 0) return

        val display = virtualDisplay ?: return
        val nextReader = try {
            ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 2)
        } catch (_: Exception) {
            BridgeUiState.updateCapture("Yeni ekran boyutu için görüntü alanı oluşturulamadı")
            return
        }

        try {
            nextReader.setOnImageAvailableListener({ source ->
                processLatestImage(source)
            }, workerHandler)

            display.resize(width, height, resources.displayMetrics.densityDpi)
            display.setSurface(nextReader.surface)

            val previousReader = imageReader
            imageReader = nextReader
            previousReader?.setOnImageAvailableListener(null, null)
            previousReader?.close()
            latestCapturedFrame = null
        } catch (_: Exception) {
            runCatching { nextReader.close() }
            BridgeUiState.updateCapture("Ekran boyutu değiştirilemedi")
        }
    }

    private fun processLatestImage(source: ImageReader) {
        var image: Image? = null
        var paddedBitmap: Bitmap? = null
        var encodedBitmap: Bitmap? = null

        try {
            val currentImage = source.acquireLatestImage() ?: return
            image = currentImage
            val now = System.currentTimeMillis()
            val frameInterval = if (gameModeEnabled) GAME_FRAME_INTERVAL_MS else NORMAL_FRAME_INTERVAL_MS
            if (now - lastFrameProcessedAt.get() < frameInterval) return
            lastFrameProcessedAt.set(now)

            val plane = currentImage.planes.firstOrNull() ?: return
            val width = currentImage.width
            val height = currentImage.height
            val pixelStride = plane.pixelStride
            val rowStride = plane.rowStride
            if (width <= 0 || height <= 0 || pixelStride <= 0) return

            val paddedWidth = rowStride / pixelStride
            val buffer = plane.buffer
            buffer.rewind()

            paddedBitmap = Bitmap.createBitmap(
                paddedWidth.coerceAtLeast(width),
                height,
                Bitmap.Config.ARGB_8888
            )
            paddedBitmap.copyPixelsFromBuffer(buffer)
            val maxImageSide = if (gameModeEnabled) GAME_MAX_IMAGE_SIDE else NORMAL_MAX_IMAGE_SIDE
            val scale = min(1f, maxImageSide.toFloat() / max(width, height).toFloat())
            val cropAndScale = Matrix().apply { setScale(scale, scale) }
            // Crop row-stride padding and resize in one bitmap operation to reduce peak memory.
            val outputBitmap = Bitmap.createBitmap(
                paddedBitmap,
                0,
                0,
                width,
                height,
                cropAndScale,
                true
            )
            encodedBitmap = outputBitmap

            val output = frameOutput
            output.reset()
            val jpegQuality = if (gameModeEnabled) GAME_JPEG_QUALITY else NORMAL_JPEG_QUALITY
            val maxFrameBytes = if (gameModeEnabled) GAME_MAX_FRAME_BYTES else NORMAL_MAX_FRAME_BYTES
            outputBitmap.compress(Bitmap.CompressFormat.JPEG, jpegQuality, output)

            if (output.size() > maxFrameBytes) {
                output.reset()
                outputBitmap.compress(Bitmap.CompressFormat.JPEG, 45, output)
            }

            if (output.size() in 1..maxFrameBytes) {
                latestCapturedFrame = CapturedFrame(
                    output.encodeBase64(),
                    System.currentTimeMillis()
                )
            }
        } catch (_: Exception) {
            // Keep the last successfully captured frame; do not crash the service.
        } finally {
            image?.close()
            if (encodedBitmap !== paddedBitmap) encodedBitmap?.recycle()
            paddedBitmap?.recycle()
        }
    }

    private fun buildNotification(): Notification {
        val stopIntent = Intent(this, ScreenCaptureService::class.java).apply {
            action = ACTION_STOP
        }
        val stopPendingIntent = PendingIntent.getService(
            this,
            31,
            stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL_ID)
                .setSmallIcon(android.R.drawable.ic_menu_view)
                .setContentTitle("ZUNO ekran paylaşımı açık")
                .setContentText("Bağlı AI istemcisi izin verilen ekran görüntüsünü okuyabilir.")
                .setOngoing(true)
                .setCategory(Notification.CATEGORY_SERVICE)
                .addAction(
                    Notification.Action.Builder(
                        android.R.drawable.ic_menu_close_clear_cancel,
                        "Paylaşımı durdur",
                        stopPendingIntent
                    ).build()
                )
                .build()
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
                .setSmallIcon(android.R.drawable.ic_menu_view)
                .setContentTitle("ZUNO ekran paylaşımı açık")
                .setContentText("Ekran paylaşımı etkin.")
                .setOngoing(true)
                .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Durdur", stopPendingIntent)
                .build()
        }
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Ekran paylaşımı",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "ZUNO ekran yakalama oturumu açıkken gösterilir."
            }
            getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }
    }

    private fun stopCapture(stopProjection: Boolean = true) {
        if (released) {
            stopSelf()
            return
        }
        released = true

        latestCapturedFrame = null

        val activeProjection = projection
        val activeCallback = projectionCallback
        if (activeProjection != null && activeCallback != null) {
            runCatching { activeProjection.unregisterCallback(activeCallback) }
        }
        projectionCallback = null

        virtualDisplay?.let { display ->
            runCatching { display.release() }
        }
        virtualDisplay = null

        imageReader?.let { reader ->
            runCatching { reader.setOnImageAvailableListener(null, null) }
            runCatching { reader.close() }
        }
        imageReader = null

        if (stopProjection && activeProjection != null) {
            runCatching { activeProjection.stop() }
        }
        projection = null

        workerThread?.quitSafely()
        workerThread = null
        workerHandler = null

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } else {
            @Suppress("DEPRECATION")
            stopForeground(true)
        }
        BridgeUiState.updateCapture("Ekran paylaşımı kapalı")
        stopSelf()
    }

    override fun onDestroy() {
        stopCapture()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        const val EXTRA_RESULT_CODE = "ai.zuno.control.capture.RESULT_CODE"
        const val EXTRA_RESULT_DATA = "ai.zuno.control.capture.RESULT_DATA"
        private const val ACTION_STOP = "ai.zuno.control.capture.STOP"
        private const val CHANNEL_ID = "zuno_screen_capture"
        private const val NOTIFICATION_ID = 4201
        private const val NORMAL_MAX_IMAGE_SIDE = 1440
        private const val NORMAL_MAX_FRAME_BYTES = 1_500_000
        private const val NORMAL_JPEG_QUALITY = 68
        private const val NORMAL_FRAME_INTERVAL_MS = 250L
        private const val GAME_MAX_IMAGE_SIDE = 960
        private const val GAME_MAX_FRAME_BYTES = 700_000
        private const val GAME_JPEG_QUALITY = 48
        private const val GAME_FRAME_INTERVAL_MS = 140L
        @Volatile private var gameModeEnabled = false

        fun setGameMode(enabled: Boolean) {
            gameModeEnabled = enabled
        }
        private const val MAX_FRAME_AGE_MS = 3_000L

        private data class CapturedFrame(val data: String, val capturedAt: Long)
        @Volatile private var latestCapturedFrame: CapturedFrame? = null

        fun latestFrame(): Pair<String, Long>? {
            val frame = latestCapturedFrame ?: return null
            if (System.currentTimeMillis() - frame.capturedAt > MAX_FRAME_AGE_MS) return null
            return frame.data to frame.capturedAt
        }
    }
}


/**
 * Reusable JPEG buffer that Base64-encodes only the active bytes.
 * ByteArrayOutputStream.toByteArray() clones the entire payload; using the
 * protected backing buffer avoids that extra per-frame allocation and copy.
 * Access is confined to the single ScreenCaptureService worker thread.
 */
private class ReusableFrameOutputStream(initialCapacity: Int) : ByteArrayOutputStream(initialCapacity) {
    fun encodeBase64(): String = Base64.encodeToString(buf, 0, count, Base64.NO_WRAP)
}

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
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Rect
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
import android.os.SystemClock
import android.util.Base64
import ai.zuno.control.BridgeUiState
import ai.zuno.control.control.ZunoAccessibilityService
import ai.zuno.control.stream.LiveStreamController
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

class ScreenCaptureService : Service() {
    private var projection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private var workerThread: HandlerThread? = null
    private var workerHandler: Handler? = null
    private var projectionCallback: MediaProjection.Callback? = null
    private val lastFrameProcessedAt = AtomicLong(0L)
    // Reuse bitmaps, canvas, and the JPEG output buffer on the capture worker.
    // This avoids allocating two large bitmaps for every inspected frame.
    private val frameOutput = ByteArrayOutputStream(512 * 1024)
    private val frameCanvas = Canvas()
    private val framePaint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.DITHER_FLAG)
    private var sourceBitmapBuffer: Bitmap? = null
    private var outputBitmapBuffer: Bitmap? = null
    private val frameTimesMs = ArrayDeque<Long>()
    private var framesCaptured = 0L
    private var framesThrottled = 0L
    private var framesDroppedOversize = 0L
    private var encodeFailures = 0L
    private var lastFrameBytes = 0
    private var lastFrameAtMs = 0L
    private var averageEncodeMs = 0.0
    @Volatile private var released = false
    @Volatile private var liveStreamController: LiveStreamController? = null
    @Volatile private var liveStreamSessionId: String? = null

    override fun onCreate() {
        super.onCreate()
        activeInstance = this
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopCapture()
            return START_NOT_STICKY
        }

        if (intent?.action == ACTION_START_LIVE_STREAM) {
            val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, 0)
            val resultData = if (Build.VERSION.SDK_INT >= 33) {
                intent.getParcelableExtra(EXTRA_RESULT_DATA, Intent::class.java)
            } else {
                @Suppress("DEPRECATION")
                intent.getParcelableExtra(EXTRA_RESULT_DATA)
            }
            val sessionId = intent.getStringExtra(EXTRA_STREAM_SESSION_ID).orEmpty()
            if (resultCode != android.app.Activity.RESULT_OK || resultData == null || sessionId.isBlank()) {
                BridgeUiState.updateCapture("Canlı aktarım başlatılamadı · izin veya oturum eksik")
                if (sessionId.isNotBlank()) ZunoAccessibilityService.sendLiveStreamStatus(sessionId, "permission_missing")
                stopSelf(startId)
                return START_NOT_STICKY
            }
            if (projection != null || liveStreamController != null) stopCapture(stopService = false)
            startLiveStream(resultCode, resultData, sessionId)
            return START_NOT_STICKY
        }

        if (projection != null || liveStreamController != null) return START_NOT_STICKY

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

    private fun startLiveStream(resultCode: Int, resultData: Intent, sessionId: String) {
        released = false
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIFICATION_ID,
                buildNotification(),
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            )
        } else {
            startForeground(NOTIFICATION_ID, buildNotification())
        }
        liveStreamSessionId = sessionId
        val controller = LiveStreamController(
            context = this,
            resultCode = resultCode,
            permissionData = resultData,
            onSignal = { signal -> ZunoAccessibilityService.sendLiveStreamSignal(sessionId, signal) },
            onState = { state ->
                BridgeUiState.updateCapture("Canlı aktarım · $state")
                if (state == "closed" && liveStreamSessionId == sessionId) {
                    BridgeUiState.updateCapture("Ekran paylaşımı kapalı")
                    liveStreamController = null
                    liveStreamSessionId = null
                    ZunoAccessibilityService.sendLiveStreamStatus(sessionId, "closed")
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    stopSelf()
                }
            }
        )
        liveStreamController = controller
        controller.start()
    }

    private fun acceptLiveStreamSignal(sessionId: String, payload: JSONObject): Boolean {
        if (released || liveStreamSessionId != sessionId) return false
        liveStreamController?.acceptRemoteSignal(payload) ?: return false
        return true
    }

    private fun stopLiveStream(sessionId: String) {
        if (liveStreamSessionId != sessionId) return
        liveStreamController?.close()
    }

    private fun startCapture(resultCode: Int, resultData: Intent) {
        released = false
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

        resetCaptureMetrics()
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
        if (released) return
        var image: Image? = null
        val startedAtNs = SystemClock.elapsedRealtimeNanos()

        try {
            val currentImage = source.acquireLatestImage() ?: return
            image = currentImage

            val profile = captureProfile
            val nowElapsedMs = SystemClock.elapsedRealtime()
            val lastProcessed = lastFrameProcessedAt.get()
            if (lastProcessed > 0L && nowElapsedMs - lastProcessed < profile.frameIntervalMs) {
                framesThrottled += 1
                publishCaptureMetrics(active = true)
                return
            }
            lastFrameProcessedAt.set(nowElapsedMs)

            val plane = currentImage.planes.firstOrNull() ?: return
            val width = currentImage.width
            val height = currentImage.height
            val pixelStride = plane.pixelStride
            val rowStride = plane.rowStride
            if (width <= 0 || height <= 0 || pixelStride <= 0 || rowStride <= 0) return

            val paddedWidth = (rowStride / pixelStride).coerceAtLeast(width)
            val buffer = plane.buffer
            buffer.rewind()

            val sourceBitmap = obtainBitmap(sourceBitmapBuffer, paddedWidth, height).also {
                sourceBitmapBuffer = it
            }
            sourceBitmap.copyPixelsFromBuffer(buffer)

            val scale = min(1f, profile.maxImageSide.toFloat() / max(width, height).toFloat())
            val outputWidth = (width * scale).roundToInt().coerceAtLeast(1)
            val outputHeight = (height * scale).roundToInt().coerceAtLeast(1)
            val outputBitmap = obtainBitmap(outputBitmapBuffer, outputWidth, outputHeight).also {
                outputBitmapBuffer = it
            }

            // Crop row-stride padding and scale in one draw into a reusable target bitmap.
            frameCanvas.setBitmap(outputBitmap)
            frameCanvas.drawColor(Color.BLACK)
            frameCanvas.drawBitmap(
                sourceBitmap,
                Rect(0, 0, width, height),
                Rect(0, 0, outputWidth, outputHeight),
                framePaint
            )
            frameCanvas.setBitmap(null)

            frameOutput.reset()
            outputBitmap.compress(Bitmap.CompressFormat.JPEG, profile.jpegQuality, frameOutput)
            var bytes = frameOutput.toByteArray()

            if (bytes.size > profile.maxFrameBytes) {
                frameOutput.reset()
                val fallbackQuality = (profile.jpegQuality - 14).coerceAtLeast(35)
                outputBitmap.compress(Bitmap.CompressFormat.JPEG, fallbackQuality, frameOutput)
                bytes = frameOutput.toByteArray()
            }

            if (bytes.size > profile.maxFrameBytes) {
                framesDroppedOversize += 1
                publishCaptureMetrics(active = true)
                return
            }

            if (released) return
            val capturedAt = System.currentTimeMillis()
            latestCapturedFrame = CapturedFrame(
                Base64.encodeToString(bytes, Base64.NO_WRAP),
                capturedAt
            )
            framesCaptured += 1
            lastFrameBytes = bytes.size
            lastFrameAtMs = capturedAt
            frameTimesMs.addLast(nowElapsedMs)
            while (frameTimesMs.isNotEmpty() && nowElapsedMs - frameTimesMs.first() > FPS_WINDOW_MS) {
                frameTimesMs.removeFirst()
            }

            val encodeMs = (SystemClock.elapsedRealtimeNanos() - startedAtNs) / 1_000_000.0
            averageEncodeMs = if (framesCaptured == 1L) encodeMs
                else averageEncodeMs * 0.85 + encodeMs * 0.15
            publishCaptureMetrics(active = true)
        } catch (_: Exception) {
            encodeFailures += 1
            publishCaptureMetrics(active = true)
            // Keep the last successfully captured frame; do not crash the service.
        } finally {
            image?.close()
        }
    }

    private fun obtainBitmap(current: Bitmap?, width: Int, height: Int): Bitmap {
        if (current != null && !current.isRecycled && current.width == width && current.height == height) {
            return current
        }
        if (current != null && !current.isRecycled) current.recycle()
        return Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
    }

    private fun releaseFrameBuffers() {
        frameCanvas.setBitmap(null)
        sourceBitmapBuffer?.let { if (!it.isRecycled) it.recycle() }
        outputBitmapBuffer?.let { if (!it.isRecycled) it.recycle() }
        sourceBitmapBuffer = null
        outputBitmapBuffer = null
    }

    private fun resetCaptureMetrics() {
        framesCaptured = 0L
        framesThrottled = 0L
        framesDroppedOversize = 0L
        encodeFailures = 0L
        lastFrameBytes = 0
        lastFrameAtMs = 0L
        averageEncodeMs = 0.0
        frameTimesMs.clear()
        lastFrameProcessedAt.set(0L)
        publishCaptureMetrics(active = true)
    }

    private fun publishCaptureMetrics(active: Boolean) {
        val profile = captureProfile
        val now = SystemClock.elapsedRealtime()
        while (frameTimesMs.isNotEmpty() && now - frameTimesMs.first() > FPS_WINDOW_MS) {
            frameTimesMs.removeFirst()
        }
        val measuredFps = if (frameTimesMs.size >= 2) {
            val elapsed = frameTimesMs.last() - frameTimesMs.first()
            if (elapsed > 0L) (frameTimesMs.size - 1) * 1000.0 / elapsed else 0.0
        } else 0.0

        publishedMetrics = CaptureMetrics(
            active = active,
            profile = profile.wireName,
            targetIntervalMs = profile.frameIntervalMs,
            measuredFps = measuredFps,
            framesCaptured = framesCaptured,
            framesThrottled = framesThrottled,
            framesDroppedOversize = framesDroppedOversize,
            encodeFailures = encodeFailures,
            averageEncodeMs = averageEncodeMs,
            lastFrameBytes = lastFrameBytes,
            lastFrameAtMs = lastFrameAtMs
        )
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

    private fun stopCapture(stopProjection: Boolean = true, stopService: Boolean = true) {
        if (released) {
            stopSelf()
            return
        }
        released = true

        latestCapturedFrame = null
        val activeStream = liveStreamController
        val activeSession = liveStreamSessionId
        liveStreamController = null
        liveStreamSessionId = null
        if (activeStream != null) activeStream.close()
        if (activeSession != null) ZunoAccessibilityService.sendLiveStreamStatus(activeSession, "closed")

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

        val captureHandler = workerHandler
        if (captureHandler != null) {
            captureHandler.post {
                releaseFrameBuffers()
                publishCaptureMetrics(active = false)
            }
            workerThread?.quitSafely()
        } else {
            releaseFrameBuffers()
            publishCaptureMetrics(active = false)
        }
        workerThread = null
        workerHandler = null

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } else {
            @Suppress("DEPRECATION")
            stopForeground(true)
        }
        BridgeUiState.updateCapture("Ekran paylaşımı kapalı")
        if (stopService) stopSelf()
    }

    override fun onDestroy() {
        stopCapture()
        if (activeInstance === this) activeInstance = null
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        @Volatile private var activeInstance: ScreenCaptureService? = null

        fun acceptLiveStreamSignal(sessionId: String, payload: JSONObject): Boolean =
            activeInstance?.acceptLiveStreamSignal(sessionId, payload) ?: false

        fun stopLiveStream(sessionId: String) {
            activeInstance?.stopLiveStream(sessionId)
        }

        const val EXTRA_RESULT_CODE = "ai.zuno.control.capture.RESULT_CODE"
        const val EXTRA_RESULT_DATA = "ai.zuno.control.capture.RESULT_DATA"
        const val EXTRA_STREAM_SESSION_ID = "ai.zuno.control.capture.STREAM_SESSION_ID"
        const val ACTION_START_LIVE_STREAM = "ai.zuno.control.capture.START_LIVE_STREAM"
        private const val ACTION_STOP = "ai.zuno.control.capture.STOP"
        private const val CHANNEL_ID = "zuno_screen_capture"
        private const val NOTIFICATION_ID = 4201
        private const val FPS_WINDOW_MS = 3_000L

        @Volatile private var captureProfile = CaptureProfile.BALANCED
        @Volatile private var publishedMetrics = CaptureMetrics(
            active = false,
            profile = CaptureProfile.BALANCED.wireName,
            targetIntervalMs = CaptureProfile.BALANCED.frameIntervalMs,
            measuredFps = 0.0,
            framesCaptured = 0L,
            framesThrottled = 0L,
            framesDroppedOversize = 0L,
            encodeFailures = 0L,
            averageEncodeMs = 0.0,
            lastFrameBytes = 0,
            lastFrameAtMs = 0L
        )

        fun setCaptureProfile(profile: CaptureProfile) {
            captureProfile = profile
        }

        fun currentProfile(): CaptureProfile = captureProfile

        fun metrics(): CaptureMetrics {
            val current = publishedMetrics
            val profile = captureProfile
            return current.copy(
                profile = profile.wireName,
                targetIntervalMs = profile.frameIntervalMs
            )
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

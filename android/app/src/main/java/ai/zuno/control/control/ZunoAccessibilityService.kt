package ai.zuno.control.control

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Context
import android.content.pm.ApplicationInfo
import android.app.DownloadManager
import android.os.Environment
import android.provider.Settings
import android.webkit.URLUtil
import android.content.Intent
import android.graphics.Path
import android.net.Uri
import android.os.Build
import android.graphics.Rect
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.accessibility.AccessibilityEvent
import android.view.WindowManager
import android.view.accessibility.AccessibilityNodeInfo
import ai.zuno.control.BridgeUiState
import ai.zuno.control.capture.ScreenCaptureService
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicBoolean

class ZunoAccessibilityService : AccessibilityService() {
    private val httpClient by lazy {
        OkHttpClient.Builder()
            .readTimeout(0, TimeUnit.MILLISECONDS)
            .pingInterval(25, TimeUnit.SECONDS)
            .build()
    }
    @Volatile private var deviceSocket: WebSocket? = null
    @Volatile private var connectionGeneration = 0
    @Volatile private var reconnectUrl: String? = null
    @Volatile private var reconnectToken: String? = null
    @Volatile private var reconnectAttempts = 0
    private val mainHandler = Handler(Looper.getMainLooper())
    private val gestureCallbackThreadDelegate = lazy {
        android.os.HandlerThread("ZunoGestureCallbacks").also { it.start() }
    }
    private val gestureCallbackThread by gestureCallbackThreadDelegate
    private val gestureCallbackHandler by lazy { Handler(gestureCallbackThread.looper) }
    private val reconnectRunnable = Runnable {
        val url = reconnectUrl
        val token = reconnectToken
        if (url != null && token != null) openDeviceSocket(url, token, connectionGeneration)
    }
    private val heartbeatRunnable = object : Runnable {
        override fun run() {
            val socket = deviceSocket ?: return
            val heartbeat = JSONObject()
                .put("type", "heartbeat")
                .put("sent_at", System.currentTimeMillis())
            if (socket === deviceSocket && socket.send(heartbeat.toString())) {
                mainHandler.postDelayed(this, HEARTBEAT_INTERVAL_MS)
            }
        }
    }
    private val nodeCache = mutableMapOf<String, AccessibilityNodeInfo>()
    private val pendingHighImpactApprovals = ConcurrentHashMap.newKeySet<String>()
    @Volatile private var approvedUnknownAppsSettingsUntil = 0L
    private val approvedHighImpactActions = ConcurrentHashMap<String, Long>()
    // Per-app access is a short-lived ZUNO session permission, separate from Android OS permissions.
    private val approvedAppSessions = ConcurrentHashMap<String, Long>()
    private val controlPreferences by lazy {
        getSharedPreferences("zuno_control_settings", Context.MODE_PRIVATE)
    }
    private fun isAllowAllAppsAccessEnabled(): Boolean =
        controlPreferences.getBoolean("allow_all_apps_access", false)

    private fun setAllowAllAppsAccessEnabled(enabled: Boolean) {
        controlPreferences.edit().putBoolean("allow_all_apps_access", enabled).apply()
        if (enabled) {
            approvedAppSessions.clear()
            pendingAppAccessApprovals.clear()
            deniedAppAccessUntil.clear()
            BridgeUiState.update("Otomatik uygulama erişimi açık · hassas işlemler yine onay ister")
        } else {
            BridgeUiState.update("Uygulama erişimi uygulama bazlı onaya döndü")
        }
    }
    private val pendingAppAccessApprovals = ConcurrentHashMap.newKeySet<String>()
    private val deniedAppAccessUntil = ConcurrentHashMap<String, Long>()
    private var lastSnapshotPackage: String? = null
    private var lastSnapshotAt: Long = 0L
    private var lastScreenReadPackage: String? = null
    private var lastScreenReadAt: Long = 0L
    private var lastScreenReadActivityAt: Long = 0L
    @Volatile private var lastScreenActivityAt: Long = 0L
    private var lastScreenActivitySignature: String? = null
    private var lastScreenActivitySignatureAt: Long = 0L
    private var floatingBot: FloatingBotController? = null
    @Volatile private var gameModeEnabled = false

    override fun onServiceConnected() {
        super.onServiceConnected()
        activeInstance = this
        BridgeUiState.update("Erişilebilirlik hazır · MCP bekleniyor")
        if (floatingBot == null) floatingBot = FloatingBotController(this)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        val current = event ?: return
        if (
            current.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED ||
            current.eventType == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED ||
            current.eventType == AccessibilityEvent.TYPE_WINDOWS_CHANGED
        ) {
            nodeCache.clear()
            lastSnapshotAt = 0L
        }
        sendScreenActivity(current)
    }

    /**
     * Forward only low-sensitivity activity metadata. Visible text, view labels,
     * screenshots, and editable field contents are deliberately never included.
     */
    private fun sendScreenActivity(event: AccessibilityEvent) {
        val eventType = event.eventType
        if (eventType !in setOf(
                AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED,
                AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED,
                AccessibilityEvent.TYPE_WINDOWS_CHANGED,
                AccessibilityEvent.TYPE_VIEW_SCROLLED,
                AccessibilityEvent.TYPE_VIEW_CLICKED
            )
        ) return

        val packageName = event.packageName?.toString()?.take(160).orEmpty()
        if (packageName.isBlank() || packageName == this.packageName) return

        if (eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            requestAppSessionApproval(packageName)
        }

        val now = System.currentTimeMillis()
        val signature = packageName + ":" + eventType + ":" + event.contentChangeTypes
        val isNavigationEvent = eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED ||
            eventType == AccessibilityEvent.TYPE_WINDOWS_CHANGED
        val duplicateWindowMs = if (isNavigationEvent) 100L else 320L

        if (
            signature == lastScreenActivitySignature &&
            now - lastScreenActivitySignatureAt < duplicateWindowMs
        ) return
        if (now - lastScreenActivityAt < 90L) return

        lastScreenActivitySignature = signature
        lastScreenActivitySignatureAt = now
        lastScreenActivityAt = now

        val socket = deviceSocket ?: return
        val activity = JSONObject()
            .put("type", "screen_activity")
            .put("package_name", packageName)
            .put("event_type", eventType)
            .put("content_change_types", event.contentChangeTypes)
            .put("occurred_at", now)
        socket.send(activity.toString())
    }

    override fun onInterrupt() {
        disconnect()
    }

    override fun onDestroy() {
        floatingBot?.destroy()
        floatingBot = null
        disconnect()
        if (gestureCallbackThreadDelegate.isInitialized()) gestureCallbackThread.quitSafely()
        if (activeInstance === this) activeInstance = null
        super.onDestroy()
    }

    fun connect(url: String, token: String) {
        connectionGeneration += 1
        val generation = connectionGeneration
        reconnectUrl = url
        reconnectToken = token
        reconnectAttempts = 0
        mainHandler.removeCallbacks(reconnectRunnable)
        stopHeartbeat()
        deviceSocket?.close(1000, "Reconnecting")
        deviceSocket = null
        openDeviceSocket(url, token, generation)
    }

    private fun openDeviceSocket(url: String, token: String, generation: Int) {
        if (generation != connectionGeneration) return
        try {
            val request = Request.Builder()
                .url(url)
                .header("Authorization", "Bearer $token")
                .build()

            BridgeUiState.update("MCP sunucusuna bağlanıyor…")
            val socket = httpClient.newWebSocket(request, object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    if (generation != connectionGeneration) {
                        webSocket.close(1000, "Connection no longer requested")
                        return
                    }
                    deviceSocket = webSocket
                    reconnectAttempts = 0
                    BridgeUiState.update("MCP sunucusuna bağlı")
                    startHeartbeat(webSocket)
                }

                override fun onMessage(webSocket: WebSocket, text: String) {
                    if (generation == connectionGeneration) handleSocketMessage(webSocket, text)
                }

                override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                    if (generation == connectionGeneration && deviceSocket === webSocket) {
                        BridgeUiState.update("Bağlantı kapatılıyor")
                    }
                }

                override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                    if (generation == connectionGeneration && deviceSocket === webSocket) {
                        deviceSocket = null
                        stopHeartbeat()
                        scheduleReconnect(generation)
                    }
                }

                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                    if (generation == connectionGeneration) {
                        if (deviceSocket === webSocket) deviceSocket = null
                        stopHeartbeat()
                        scheduleReconnect(generation)
                    }
                }
            })
            if (generation == connectionGeneration) {
                deviceSocket = socket
            } else {
                socket.cancel()
            }
        } catch (error: Exception) {
            if (generation == connectionGeneration) {
                BridgeUiState.update("Bağlantı hatası: " + (error.message ?: "geçersiz adres"))
                scheduleReconnect(generation)
            }
        }
    }

    private fun scheduleReconnect(generation: Int) {
        if (generation != connectionGeneration || reconnectUrl.isNullOrBlank() || reconnectToken.isNullOrBlank()) return
        val exponent = reconnectAttempts.coerceAtMost(5)
        val delayMs = (1_500L shl exponent).coerceAtMost(30_000L)
        reconnectAttempts = (reconnectAttempts + 1).coerceAtMost(6)
        mainHandler.removeCallbacks(reconnectRunnable)
        BridgeUiState.update("Bağlantı koptu · ${delayMs / 1000} sn sonra yeniden denenecek")
        mainHandler.postDelayed(reconnectRunnable, delayMs)
    }

    fun disconnect(stopScreenShare: Boolean = true) {
        connectionGeneration += 1
        reconnectUrl = null
        reconnectToken = null
        reconnectAttempts = 0
        mainHandler.removeCallbacks(reconnectRunnable)
        stopHeartbeat()
        deviceSocket?.close(1000, "User disconnected")
        deviceSocket = null
        if (stopScreenShare) {
            stopService(Intent(this, ScreenCaptureService::class.java))
        }
        BridgeUiState.update("Bağlantı kurulmadı")
    }

    private fun startHeartbeat(socket: WebSocket) {
        stopHeartbeat()
        if (socket !== deviceSocket) return
        socket.send(
            JSONObject()
                .put("type", "heartbeat")
                .put("sent_at", System.currentTimeMillis())
                .toString()
        )
        mainHandler.postDelayed(heartbeatRunnable, HEARTBEAT_INTERVAL_MS)
    }

    private fun stopHeartbeat() {
        mainHandler.removeCallbacks(heartbeatRunnable)
    }

    private fun handleSocketMessage(socket: WebSocket, raw: String) {
        val request = try {
            JSONObject(raw)
        } catch (_: Exception) {
            return
        }
        if (request.optString("type") != "request") return

        val id = request.optString("id")
        val action = request.optString("action")
        val args = request.optJSONObject("args") ?: JSONObject()

        val actionTask = {
            val response = try {
                val result = executeAction(action, args)
                JSONObject()
                    .put("type", "response")
                    .put("id", id)
                    .put("ok", result.optBoolean("ok"))
                    .put("data", result.opt("data") ?: JSONObject.NULL)
                    .put("error", result.opt("error") ?: JSONObject.NULL)
            } catch (error: Exception) {
                JSONObject()
                    .put("type", "response")
                    .put("id", id)
                    .put("ok", false)
                    .put("error", error.message ?: "ACTION_FAILED")
            }
            if (socket === deviceSocket) socket.send(response.toString())
        }

        if (action == "wait_for_screen") {
            val timeout = args.optLong("timeout_ms", 1000L).coerceIn(500L, 5000L)
            val quiet = args.optLong("quiet_ms", 220L).coerceIn(120L, 1000L)
            val poll = args.optLong("poll_ms", 50L).coerceIn(40L, 200L)
            scheduleStableScreenResponse(timeout, quiet, poll, actionTask)
        } else if (action == "wait_for_text") {
            val timeout = args.optLong("timeout_ms", 5000L).coerceIn(500L, 20_000L)
            val poll = args.optLong("poll_ms", 250L).coerceIn(100L, 1000L)
            scheduleTextWaitResponse(args, timeout, poll, actionTask)
        } else if (action == "assist_ad") {
            scheduleAdAssistResponse(args, actionTask)
        } else if (action == "screen_read") {
            val timeout = if (gameModeEnabled) GAME_SCREEN_READ_WAIT_MS else SCREEN_READ_WAIT_MS
            scheduleScreenReadResponse(timeout, actionTask)
        } else if (action == "screen_burst") {
            // Collect frames away from the main thread so capture never blocks UI or gestures.
            Thread({
                val response = try {
                    val result = captureScreenBurst(args)
                    JSONObject()
                        .put("type", "response")
                        .put("id", id)
                        .put("ok", result.optBoolean("ok"))
                        .put("data", result.opt("data") ?: JSONObject.NULL)
                        .put("error", result.opt("error") ?: JSONObject.NULL)
                } catch (error: Exception) {
                    JSONObject()
                        .put("type", "response")
                        .put("id", id)
                        .put("ok", false)
                        .put("error", error.message ?: "SCREEN_BURST_FAILED")
                }
                if (socket === deviceSocket) socket.send(response.toString())
            }, "ZunoScreenBurst").start()
        } else if (action == "batch_actions") {
            // Run the sequence on a worker thread, but dispatch each Android
            // accessibility operation to the main looper separately.
            Thread({
                val response = try {
                    val result = batchActions(args)
                    JSONObject()
                        .put("type", "response")
                        .put("id", id)
                        .put("ok", result.optBoolean("ok"))
                        .put("data", result.opt("data") ?: JSONObject.NULL)
                        .put("error", result.opt("error") ?: JSONObject.NULL)
                } catch (error: Exception) {
                    JSONObject()
                        .put("type", "response")
                        .put("id", id)
                        .put("ok", false)
                        .put("error", error.message ?: "BATCH_ACTIONS_FAILED")
                }
                if (socket === deviceSocket) socket.send(response.toString())
            }, "ZunoBatchActions").start()
        } else {
            mainHandler.post { actionTask() }
        }
    }

    private fun captureScreenBurst(args: JSONObject): JSONObject {
        val requested = args.optInt("frames", 2).coerceIn(2, 4)
        val intervalMs = args.optLong("interval_ms", 160L).coerceIn(80L, 1200L)
        val frames = JSONArray()
        var previousAt = -1L
        val deadline = System.currentTimeMillis() + (requested * (intervalMs + 250L))
        while (frames.length() < requested && System.currentTimeMillis() < deadline) {
            val current = ScreenCaptureService.latestFrame()
            if (current != null && current.second > previousAt) {
                val age = System.currentTimeMillis() - current.second
                if (age in 0..2_500L) {
                    frames.put(
                        JSONObject()
                            .put("mimeType", "image/jpeg")
                            .put("data", current.first)
                            .put("capturedAt", current.second)
                    )
                    previousAt = current.second
                }
            }
            if (frames.length() < requested) Thread.sleep(25L)
        }
        if (frames.length() == 0) {
            return failure("SCREEN_CAPTURE_NOT_ACTIVE: start Android screen sharing and approve the system prompt first.")
        }
        return success(
            JSONObject()
                .put("frames", frames)
                .put("requested", requested)
                .put("received", frames.length())
                .put("intervalMs", intervalMs)
        )
    }

    /**
     * Execute a short, pre-planned sequence in one phone round trip.
     * Each action is posted separately to the main looper so Accessibility
     * events can run between steps and invalidate stale screen/node state.
     * Existing action handlers keep their own safety checks and approvals.
     */
    private fun batchActions(args: JSONObject): JSONObject {
        val steps = args.optJSONArray("actions") ?: return failure("INVALID_BATCH_ACTIONS")
        if (steps.length() !in 1..8) {
            return failure("INVALID_BATCH_SIZE: send between one and eight actions.")
        }

        val allowedActions = setOf(
            "tap", "tap_by_label", "tap_at", "swipe", "long_press", "type_text",
            "press_back", "open_app", "open_app_settings", "open_url", "open_google",
            "google_search", "set_game_mode", "game_touch"
        )
        val prepared = mutableListOf<Pair<String, JSONObject>>()
        for (index in 0 until steps.length()) {
            val step = steps.optJSONObject(index)
                ?: return failure("INVALID_BATCH_STEP:" + index)
            val actionName = step.optString("action")
            if (actionName !in allowedActions) {
                return failure("BATCH_ACTION_NOT_ALLOWED:" + actionName)
            }
            prepared.add(actionName to (step.optJSONObject("args") ?: JSONObject()))
        }

        val results = JSONArray()
        var completed = 0
        val startedAt = System.currentTimeMillis()
        val deadline = startedAt + BATCH_TIMEOUT_MS

        fun stopped(index: Int, error: String): JSONObject = success(
            JSONObject()
                .put("completed", completed)
                .put("total", prepared.size)
                .put("complete", false)
                .put("stoppedAt", index)
                .put("stopError", error)
                .put("elapsedMs", System.currentTimeMillis() - startedAt)
                .put("results", results)
        )

        for ((index, step) in prepared.withIndex()) {
            val actionName = step.first
            val stepStartedAt = System.currentTimeMillis()
            val remainingMs = deadline - stepStartedAt
            if (remainingMs <= 0L) {
                return stopped(index, "BATCH_TIMEOUT: stopped before action " + (index + 1))
            }

            val resultRef = arrayOfNulls<JSONObject>(1)
            val latch = CountDownLatch(1)
            val cancelled = AtomicBoolean(false)
            val posted = mainHandler.post {
                if (cancelled.get()) {
                    latch.countDown()
                } else {
                    try {
                        resultRef[0] = executeAction(actionName, step.second)
                    } catch (error: Exception) {
                        resultRef[0] = failure(error.message ?: "BATCH_STEP_FAILED")
                    } finally {
                        latch.countDown()
                    }
                }
            }
            if (!posted) return stopped(index, "BATCH_DISPATCH_FAILED")
            if (!latch.await(remainingMs, TimeUnit.MILLISECONDS)) {
                cancelled.set(true)
                return stopped(index, "BATCH_TIMEOUT: action " + (index + 1) + " exceeded the batch deadline.")
            }

            val result = resultRef[0] ?: return stopped(index, "BATCH_EMPTY_RESULT:" + index)
            val entry = JSONObject()
                .put("index", index)
                .put("action", actionName)
                .put("ok", result.optBoolean("ok"))
                .put("elapsedMs", System.currentTimeMillis() - stepStartedAt)

            if (result.optBoolean("ok")) {
                completed += 1
                entry.put("data", result.opt("data") ?: JSONObject.NULL)
            } else {
                val error = result.optString("error", "BATCH_STEP_FAILED")
                entry.put("error", error)
                results.put(entry)
                return stopped(index, error)
            }
            results.put(entry)

            // Let Android deliver screen-change events before the next step.
            if (index < prepared.lastIndex) Thread.sleep(BATCH_STEP_YIELD_MS)
        }

        return success(
            JSONObject()
                .put("completed", completed)
                .put("total", prepared.size)
                .put("complete", true)
                .put("elapsedMs", System.currentTimeMillis() - startedAt)
                .put("results", results)
        )
    }

    private fun executeAction(action: String, args: JSONObject): JSONObject {
        // App discovery and launching are allowed before a session is granted. All
        // inspection and control actions against the foreground app require approval.
        val foregroundPackage = rootInActiveWindow?.packageName?.toString()
        if (!foregroundPackage.isNullOrBlank() && isSystemConfirmationUi(foregroundPackage)) {
            return failure("SYSTEM_CONFIRMATION_REQUIRES_DEVICE_OWNER: complete Android permission or installation dialogs directly on the phone.")
        }
        if (!isAllowAllAppsAccessEnabled() &&
            !foregroundPackage.isNullOrBlank() &&
            foregroundPackage != this.packageName &&
            action !in setOf("list_apps", "open_app", "open_app_settings")
        ) {
            val expiresAt = approvedAppSessions[foregroundPackage]
            if (expiresAt == null || expiresAt <= System.currentTimeMillis()) {
                approvedAppSessions.remove(foregroundPackage)
                requestAppSessionApproval(foregroundPackage)
                return failure("APP_ACCESS_APPROVAL_REQUIRED: approve ZUNO access to the foreground app on the phone, then retry.")
            }
        }
        return when (action) {
            "set_game_mode" -> setGameMode(args.optBoolean("enabled", false))
            "game_touch" -> gameTouch(args)
            "get_ui_tree" -> success(readUiTree())
            "inspect_screen" -> inspectScreen()
            "list_apps" -> listApps()
            "open_url" -> openUrl(args.optString("url"))
            "open_google" -> openUrl("https://www.google.com/")
            "google_search" -> googleSearch(args.optString("query"))
            "download_file" -> downloadFile(args)
            "download_status" -> downloadStatus(args.optLong("download_id", -1L))
            "open_download" -> openDownload(args.optLong("download_id", -1L))
            "install_apk" -> installApk(args.optLong("download_id", -1L))
            "tap" -> tapNode(args.optString("node_id"))
            "tap_by_label" -> tapByLabel(args)
            "tap_at" -> tapAt(args)
            "long_press" -> longPress(args)
            "swipe" -> swipe(args)
            "type_text" -> typeText(args.optString("text"))
            "press_back" -> if (performGlobalAction(GLOBAL_ACTION_BACK)) {
                success(JSONObject().put("performed", true))
            } else {
                failure("ACTION_NOT_PERFORMED: Android rejected the Back action.")
            }
            "open_app" -> openApp(args.optString("package_name"))
            "open_app_settings" -> openAppSettings(args.optString("package_name"))
            "wait_for_screen" -> success(readUiTree())
            "wait_for_text" -> waitForText(args)
            "assist_ad" -> assistAd(args)
            "screen_read" -> readScreenImage(waitForFresh = false)
            else -> failure("UNKNOWN_ACTION")
        }
    }


    private fun readScreenImage(waitForFresh: Boolean = false): JSONObject {
        var frame = ScreenCaptureService.latestFrame()
        if (waitForFresh) {
            for (attempt in 0 until 3) {
                val age = frame?.let { System.currentTimeMillis() - it.second } ?: Long.MAX_VALUE
                val changedAfterFrame = frame != null && lastScreenActivityAt > frame.second
                if (frame != null && age in 0..2_500L && !changedAfterFrame) break
                if (attempt < 2) {
                    try { Thread.sleep(100L) } catch (_: InterruptedException) {
                        Thread.currentThread().interrupt()
                        return failure("SCREEN_READ_INTERRUPTED")
                    }
                    frame = ScreenCaptureService.latestFrame()
                }
            }
        }
        val current = frame ?: return failure(
            "SCREEN_CAPTURE_NOT_ACTIVE: start Android screen sharing and approve the system prompt first."
        )
        val ageMs = System.currentTimeMillis() - current.second
        if (ageMs !in 0..2_500L) {
            return failure("SCREEN_FRAME_STALE: no fresh frame arrived after three short retries.")
        }
        if (lastScreenActivityAt > current.second) {
            return failure("SCREEN_STATE_CHANGED: the UI changed after this frame; wait for stability and read again.")
        }
        val activePackage = rootInActiveWindow?.packageName?.toString()
        lastScreenReadPackage = activePackage
        lastScreenReadAt = current.second
        lastScreenReadActivityAt = lastScreenActivityAt
        return success(
            JSONObject()
                .put("mimeType", "image/jpeg")
                .put("data", current.first)
                .put("capturedAt", current.second)
                .put("frameAgeMs", ageMs)
                .put("activePackage", activePackage ?: JSONObject.NULL)
                .put("uiObservedAt", System.currentTimeMillis())
        )
    }

    private fun inspectScreen(): JSONObject {
        // The combined inspection endpoint never blocks the Android main thread waiting for a new capture.
        val screenResult = readScreenImage(waitForFresh = false)
        if (!screenResult.optBoolean("ok")) return screenResult
        val screenData = screenResult.optJSONObject("data")
            ?: return failure("SCREEN_FRAME_UNAVAILABLE")
        val uiTree = readUiTree()
        return success(
            JSONObject()
                .put("screen", screenData)
                .put("ui", uiTree)
                .put("observedAt", System.currentTimeMillis())
        )
    }

    private fun scheduleStableScreenResponse(
        timeoutMs: Long,
        quietMs: Long,
        pollMs: Long,
        action: () -> Unit
    ) {
        val deadline = System.currentTimeMillis() + timeoutMs
        val check = object : Runnable {
            override fun run() {
                val now = System.currentTimeMillis()
                val quietFor = now - lastScreenActivityAt
                if (quietFor >= quietMs || now >= deadline) {
                    action()
                } else {
                    val remaining = (deadline - now).coerceAtLeast(1L)
                    mainHandler.postDelayed(this, minOf(pollMs, remaining))
                }
            }
        }
        mainHandler.postDelayed(check, minOf(100L, pollMs))
    }

    /**
     * Wait for a usable captured frame without sleeping on Android's main thread.
     * The looper remains free to process touches and Accessibility events while
     * the capture worker produces the next frame.
     */
    private fun scheduleScreenReadResponse(timeoutMs: Long, action: () -> Unit) {
        val deadline = System.currentTimeMillis() + timeoutMs
        val check = object : Runnable {
            override fun run() {
                val now = System.currentTimeMillis()
                val frame = ScreenCaptureService.latestFrame()
                val frameAge = frame?.let { now - it.second } ?: Long.MAX_VALUE
                val fresh = frame != null &&
                    frameAge in 0..2_500L &&
                    lastScreenActivityAt <= frame.second
                if (fresh || now >= deadline) {
                    action()
                } else {
                    val remaining = (deadline - now).coerceAtLeast(1L)
                    mainHandler.postDelayed(this, minOf(SCREEN_READ_POLL_MS, remaining))
                }
            }
        }
        mainHandler.post(check)
    }

    private fun readUiTree(): JSONObject {
        nodeCache.clear()
        val root = rootInActiveWindow ?: return JSONObject()
            .put("package", JSONObject.NULL)
            .put("nodes", JSONArray())
            .put("message", "No accessible active window.")

        lastSnapshotPackage = root.packageName?.toString()
        lastSnapshotAt = System.currentTimeMillis()
        val nodes = JSONArray()
        appendNode(root, "0", nodes, 0, redactSubtree = false)
        return JSONObject()
            .put("package", lastSnapshotPackage ?: "unknown")
            .put("captured_at", lastSnapshotAt)
            .put("node_count", nodes.length())
            .put("nodes", nodes)
    }

    private fun appendNode(
        node: AccessibilityNodeInfo,
        path: String,
        output: JSONArray,
        depth: Int,
        redactSubtree: Boolean
    ) {
        if (output.length() >= MAX_NODES || depth > MAX_DEPTH) return

        val id = "node:$path"
        nodeCache[id] = node
        val bounds = Rect()
        node.getBoundsInScreen(bounds)
        val protected = redactSubtree || node.isPassword || node.isEditable

        val item = JSONObject()
            .put("id", id)
            .put("role", node.className?.toString() ?: "unknown")
            .put("text", if (protected) "" else node.text?.toString()?.take(MAX_TEXT_LENGTH) ?: "")
            .put("description", if (protected) "" else node.contentDescription?.toString()?.take(MAX_TEXT_LENGTH) ?: "")
            .put("clickable", node.isClickable)
            .put("scrollable", node.isScrollable)
            .put("enabled", node.isEnabled)
            .put("editable", node.isEditable)
            .put("password", node.isPassword)
            .put("visible", node.isVisibleToUser)
            .put("bounds", JSONObject()
                .put("left", bounds.left)
                .put("top", bounds.top)
                .put("right", bounds.right)
                .put("bottom", bounds.bottom))
        output.put(item)

        for (index in 0 until node.childCount) {
            if (output.length() >= MAX_NODES) break
            val child = node.getChild(index) ?: continue
            appendNode(child, "$path.$index", output, depth + 1, protected)
        }
    }


    private fun tapAt(args: JSONObject): JSONObject {
        val approvedFrame = ScreenCaptureService.latestFrame()
            ?: return failure("FRESH_SCREEN_CAPTURE_REQUIRED: call screen_read after the user starts screen sharing before using visual coordinates.")
        val frameAge = System.currentTimeMillis() - lastScreenReadAt
        if (frameAge !in 0..2_500L) {
            return failure("SCREEN_FRAME_STALE: call screen_read again immediately before tap_at.")
        }
        val currentPackage = rootInActiveWindow?.packageName?.toString()
        if (currentPackage.isNullOrBlank() || currentPackage != lastScreenReadPackage || lastScreenActivityAt > lastScreenReadActivityAt) {
            return failure("SCREEN_STATE_CHANGED: refresh screen_read and get_ui_tree before tapping.")
        }

        val normalizedX = args.optDouble("x", Double.NaN)
        val normalizedY = args.optDouble("y", Double.NaN)
        if (!normalizedX.isFinite() || !normalizedY.isFinite() ||
            normalizedX !in 0.0..1.0 || normalizedY !in 0.0..1.0
        ) {
            return failure("INVALID_COORDINATES: x and y must be between 0 and 1.")
        }

        val root = rootInActiveWindow ?: return failure("NO_ACTIVE_WINDOW")
        val rootBounds = Rect()
        root.getBoundsInScreen(rootBounds)
        if (rootBounds.width() <= 0 || rootBounds.height() <= 0) {
            return failure("ACTIVE_WINDOW_BOUNDS_UNAVAILABLE")
        }
        val pixelX = rootBounds.left + (normalizedX * (rootBounds.width() - 1)).toInt()
        val pixelY = rootBounds.top + (normalizedY * (rootBounds.height() - 1)).toInt()

        val target = findClickableNodeAt(root, pixelX, pixelY, 0)
        if (target != null) {
            if (!target.refresh()) return failure("STALE_TARGET: request get_ui_tree and screen_read again.")
            if (!target.isVisibleToUser || !target.isEnabled || !target.isClickable) {
                return failure("TARGET_NOT_CLICKABLE_OR_VISIBLE")
            }
            if (isHighImpactControl(target) || hasHighImpactLabelInAncestors(target)) {
                val label = nodeActionLabel(target)
                val key = highImpactKey(root.packageName?.toString(), label, target)
                if (requestHighImpactApproval(key, label)) {
                    return failure("USER_CONFIRMATION_REQUIRED: approve this one action on the phone, then refresh the UI tree and retry.")
                }
            }
            val performed = target.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            if (!performed) return failure("ACTION_NOT_PERFORMED: Android returned false for accessibility click.")
            return success(JSONObject().put("method", "accessibility_click").put("performed", true))
        }
        if (hasHighImpactLabelAtPoint(root, pixelX, pixelY, 0)) {
            val label = "Koordinattaki yüksek etkili kontrol"
            val key = root.packageName.toString() + "|coordinate:" + pixelX + ":" + pixelY
            if (requestHighImpactApproval(key, label)) {
                return failure("USER_CONFIRMATION_REQUIRED: approve this one action on the phone, then retry with a fresh screen_read.")
            }
        }

        // Some canvas and custom-rendered controls do not expose accessibility
        // nodes. A short gesture is allowed only against a fresh approved frame.
        val path = Path().apply {
            moveTo(pixelX.toFloat(), pixelY.toFloat())
        }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0L, 80L))
            .build()
        if (!dispatchGestureAndWait(gesture, 2200L)) {
            return failure("GESTURE_NOT_COMPLETED: Android did not confirm the coordinate tap.")
        }
        return success(
            JSONObject()
                .put("method", "coordinate_gesture")
                .put("accepted", true)
                .put("performed", true)
                .put("verification_required", true)
        )
    }


    private fun hasHighImpactLabelAtPoint(
        node: AccessibilityNodeInfo,
        x: Int,
        y: Int,
        depth: Int
    ): Boolean {
        if (depth > MAX_DEPTH || !node.isVisibleToUser) return false
        val bounds = Rect()
        node.getBoundsInScreen(bounds)
        if (!bounds.contains(x, y)) return false

        val label = listOfNotNull(
            node.text?.toString(),
            node.contentDescription?.toString()
        ).joinToString(" ").lowercase()
        if (HIGH_IMPACT_LABEL.containsMatchIn(label)) return true

        for (index in 0 until node.childCount) {
            val child = node.getChild(index) ?: continue
            if (hasHighImpactLabelAtPoint(child, x, y, depth + 1)) return true
        }
        return false
    }

    private fun findClickableNodeAt(
        node: AccessibilityNodeInfo,
        x: Int,
        y: Int,
        depth: Int
    ): AccessibilityNodeInfo? {
        if (depth > MAX_DEPTH || !node.isVisibleToUser) return null
        val bounds = Rect()
        node.getBoundsInScreen(bounds)
        if (!bounds.contains(x, y)) return null

        for (index in 0 until node.childCount) {
            val child = node.getChild(index) ?: continue
            val childTarget = findClickableNodeAt(child, x, y, depth + 1)
            if (childTarget != null) return childTarget
        }
        return if (node.isClickable && node.isEnabled) node else null
    }

    private fun tapNode(id: String): JSONObject {
        val currentRoot = rootInActiveWindow ?: return failure("NO_ACTIVE_WINDOW")
        if (
            System.currentTimeMillis() - lastSnapshotAt > NODE_TTL_MS ||
            currentRoot.packageName?.toString() != lastSnapshotPackage ||
            lastScreenActivityAt > lastSnapshotAt
        ) {
            nodeCache.clear()
            return failure("STALE_NODE_ID: the screen changed or the UI tree expired; request get_ui_tree again.")
        }
        val node = nodeCache[id] ?: return failure("STALE_NODE_ID: request get_ui_tree again.")
        if (!node.refresh()) {
            nodeCache.clear()
            return failure("STALE_NODE_ID: request get_ui_tree again.")
        }
        if (!node.isVisibleToUser || !node.isEnabled || !node.isClickable) {
            return failure("NODE_NOT_CLICKABLE_OR_VISIBLE")
        }
        val bounds = Rect()
        node.getBoundsInScreen(bounds)
        if (bounds.isEmpty) return failure("NODE_BOUNDS_UNAVAILABLE")
        if (isHighImpactControl(node) || hasHighImpactLabelInAncestors(node)) {
            val label = nodeActionLabel(node)
            val key = highImpactKey(lastSnapshotPackage, label, node)
            if (requestHighImpactApproval(key, label)) {
                return failure("USER_CONFIRMATION_REQUIRED: approve this one action on the phone, then request a fresh get_ui_tree and retry.")
            }
        }
        val performed = node.performAction(AccessibilityNodeInfo.ACTION_CLICK)
        if (!performed) return failure("ACTION_NOT_PERFORMED: Android returned false for accessibility click.")
        return success(JSONObject().put("performed", true).put("verifiedNode", id))
    }

    private fun tapByLabel(args: JSONObject): JSONObject {
        val query = args.optString("label").trim().take(120)
        if (query.isBlank()) return failure("INVALID_LABEL")
        val matchMode = args.optString("match", "exact")
        if (matchMode !in setOf("exact", "contains")) return failure("INVALID_MATCH_MODE")

        val snapshot = readUiTree()
        val matches = findUiNodes(snapshot, query, matchMode, clickableOnly = true)
        if (matches.length() == 0) return failure("CONTROL_NOT_FOUND: no visible enabled clickable control matches the requested label.")
        if (matches.length() > 1) {
            return failure("AMBIGUOUS_CONTROL: multiple controls match. Use get_ui_tree and tap a specific fresh node ID.")
        }
        return tapNode(matches.optJSONObject(0)?.optString("id").orEmpty())
    }

    private fun waitForText(args: JSONObject): JSONObject {
        val query = args.optString("text").trim().take(120)
        if (query.isBlank()) return failure("INVALID_TEXT_QUERY")
        val matchMode = args.optString("match", "contains")
        if (matchMode !in setOf("exact", "contains")) return failure("INVALID_MATCH_MODE")
        val snapshot = readUiTree()
        val matches = findUiNodes(snapshot, query, matchMode, clickableOnly = false)
        return success(
            JSONObject()
                .put("found", matches.length() > 0)
                .put("query", query)
                .put("match", matchMode)
                .put("matches", matches)
                .put("ui", snapshot)
                .put("observedAt", System.currentTimeMillis())
        )
    }

    private fun findUiNodes(
        snapshot: JSONObject,
        query: String,
        matchMode: String,
        clickableOnly: Boolean
    ): JSONArray {
        val output = JSONArray()
        val nodes = snapshot.optJSONArray("nodes") ?: return output
        for (index in 0 until nodes.length()) {
            val node = nodes.optJSONObject(index) ?: continue
            if (!node.optBoolean("visible", true)) continue
            if (clickableOnly && (!node.optBoolean("clickable") || !node.optBoolean("enabled"))) continue
            val candidates = listOf(node.optString("text"), node.optString("description"))
                .filter { it.isNotBlank() }
            val matched = candidates.any { value ->
                if (matchMode == "exact") value.trim().equals(query, ignoreCase = true)
                else value.contains(query, ignoreCase = true)
            }
            if (matched) output.put(node)
        }
        return output
    }

    private data class AdScan(
        val adDetected: Boolean,
        val signals: List<String>,
        val skipNodeId: String?,
        val skipLabel: String?,
        val closeNodeId: String?,
        val closeLabel: String?,
        val countdown: String?
    )

    private fun scanAdState(): AdScan {
        val snapshot = readUiTree()
        val nodes = snapshot.optJSONArray("nodes") ?: JSONArray()
        val visibleLabels = mutableListOf<String>()
        val contextSignals = linkedSetOf<String>()
        var skipNodeId: String? = null
        var skipLabel: String? = null
        var closeNodeId: String? = null
        var closeLabel: String? = null
        var countdown: String? = null

        for (index in 0 until nodes.length()) {
            val node = nodes.optJSONObject(index) ?: continue
            if (!node.optBoolean("visible", true)) continue
            val candidates = listOf(node.optString("text").trim(), node.optString("description").trim())
                .filter { it.isNotBlank() }
            if (candidates.isEmpty()) continue
            visibleLabels.addAll(candidates)

            candidates.forEach { label ->
                AD_CONTEXT_LABEL.findAll(label).forEach { contextSignals.add(it.value.lowercase()) }
                if (countdown == null && AD_COUNTDOWN_LABEL.containsMatchIn(label)) countdown = label.take(80)
            }

            if (!node.optBoolean("clickable") || !node.optBoolean("enabled")) continue
            val skipMatch = candidates.firstOrNull { AD_SKIP_LABEL.matches(it) }
            if (skipNodeId == null && skipMatch != null) {
                skipNodeId = node.optString("id")
                skipLabel = skipMatch.take(80)
            }
            val closeMatch = candidates.firstOrNull { AD_CLOSE_LABEL.matches(it) }
            if (closeNodeId == null && closeMatch != null) {
                closeNodeId = node.optString("id")
                closeLabel = closeMatch.take(80)
            }
        }

        val adDetected = visibleLabels.any { AD_CONTEXT_LABEL.containsMatchIn(it) }
        return AdScan(
            adDetected = adDetected,
            signals = contextSignals.take(4),
            skipNodeId = if (adDetected) skipNodeId else null,
            skipLabel = if (adDetected) skipLabel else null,
            closeNodeId = if (adDetected) closeNodeId else null,
            closeLabel = if (adDetected) closeLabel else null,
            countdown = countdown
        )
    }

    private fun assistAd(args: JSONObject): JSONObject {
        val scan = scanAdState()
        val autoSkip = args.optBoolean("auto_skip", false)
        val timedOut = args.optBoolean("_wait_timed_out", false)
        val summary = JSONObject()
            .put("adDetected", scan.adDetected)
            .put("signals", JSONArray(scan.signals))
            .put("skipAvailable", scan.skipNodeId != null)
            .put("closeAvailable", scan.closeNodeId != null)
            .put("countdown", scan.countdown ?: JSONObject.NULL)
            .put("autoSkip", autoSkip)

        if (!scan.adDetected) {
            return success(summary.put("status", "no_ad_detected"))
        }

        if (autoSkip && scan.skipNodeId != null) {
            val result = tapNode(scan.skipNodeId)
            if (!result.optBoolean("ok")) return result
            return success(
                summary
                    .put("status", "skip_clicked")
                    .put("matchedControl", scan.skipLabel ?: "Skip ad")
                    .put("message", "An explicit, enabled ad-skip control was clicked. Inspect the screen to verify the result.")
            )
        }

        if (autoSkip && scan.closeNodeId != null) {
            val result = tapNode(scan.closeNodeId)
            if (!result.optBoolean("ok")) return result
            return success(
                summary
                    .put("status", "ad_dismissed")
                    .put("matchedControl", scan.closeLabel ?: "Close ad")
                    .put("message", "An explicitly labeled close-ad control was clicked. Inspect the screen to verify the result.")
            )
        }

        val status = when {
            timedOut -> "wait_timed_out"
            scan.skipNodeId != null -> "skip_available"
            scan.closeNodeId != null -> "close_available"
            autoSkip -> "waiting_for_skip_or_close"
            else -> "ad_detected_no_skip_control"
        }
        return success(
            summary
                .put("status", status)
                .put("message", "ZUNO will not tap sponsor links or ad content. It only recognizes explicit skip-ad or close-ad controls.")
        )
    }

    private fun isForegroundAutomationSessionApproved(): Boolean {
        val foregroundPackage = rootInActiveWindow?.packageName?.toString()
        if (!foregroundPackage.isNullOrBlank() && isSystemConfirmationUi(foregroundPackage)) return false
        if (isAllowAllAppsAccessEnabled() || foregroundPackage.isNullOrBlank() || foregroundPackage == this.packageName) {
            return true
        }
        val expiresAt = approvedAppSessions[foregroundPackage]
        if (expiresAt != null && expiresAt > System.currentTimeMillis()) return true
        approvedAppSessions.remove(foregroundPackage)
        requestAppSessionApproval(foregroundPackage)
        return false
    }

    private fun scheduleTextWaitResponse(
        args: JSONObject,
        timeoutMs: Long,
        pollMs: Long,
        action: () -> Unit
    ) {
        val deadline = System.currentTimeMillis() + timeoutMs
        val check = object : Runnable {
            override fun run() {
                if (!isForegroundAutomationSessionApproved()) {
                    action()
                    return
                }
                val query = args.optString("text").trim().take(120)
                val mode = args.optString("match", "contains")
                val snapshot = readUiTree()
                val found = query.isNotBlank() &&
                    findUiNodes(snapshot, query, mode, clickableOnly = false).length() > 0
                val now = System.currentTimeMillis()
                if (found || now >= deadline) {
                    action()
                } else {
                    mainHandler.postDelayed(this, minOf(pollMs, (deadline - now).coerceAtLeast(1L)))
                }
            }
        }
        mainHandler.post(check)
    }

    private fun scheduleAdAssistResponse(args: JSONObject, action: () -> Unit) {
        val autoSkip = args.optBoolean("auto_skip", false)
        val timeoutMs = args.optLong("wait_timeout_ms", 30_000L).coerceIn(0L, 60_000L)
        if (!autoSkip || timeoutMs == 0L) {
            action()
            return
        }
        val pollMs = args.optLong("poll_ms", 500L).coerceIn(250L, 1500L)
        val deadline = System.currentTimeMillis() + timeoutMs
        val check = object : Runnable {
            override fun run() {
                if (!isForegroundAutomationSessionApproved()) {
                    action()
                    return
                }
                val scan = scanAdState()
                val now = System.currentTimeMillis()
                if (!scan.adDetected || scan.skipNodeId != null || scan.closeNodeId != null || now >= deadline) {
                    if (now >= deadline && scan.adDetected && scan.skipNodeId == null && scan.closeNodeId == null) {
                        args.put("_wait_timed_out", true)
                    }
                    action()
                } else {
                    mainHandler.postDelayed(this, minOf(pollMs, (deadline - now).coerceAtLeast(1L)))
                }
            }
        }
        mainHandler.post(check)
    }

    private fun nodeOwnLabel(node: AccessibilityNodeInfo): String =
        listOfNotNull(node.text?.toString(), node.contentDescription?.toString())
            .joinToString(" ").trim().take(120)

    private fun nodeActionLabel(node: AccessibilityNodeInfo): String {
        val own = nodeOwnLabel(node)
        if (own.isNotBlank()) return own
        val bounds = Rect()
        node.getBoundsInScreen(bounds)
        for (index in 0 until node.childCount) {
            val child = node.getChild(index) ?: continue
            val childBounds = Rect()
            child.getBoundsInScreen(childBounds)
            val label = nodeOwnLabel(child)
            if (label.isNotBlank() && (bounds.contains(childBounds) || Rect.intersects(bounds, childBounds))) return label
        }
        return "Bu kontrol"
    }

    private fun isHighImpactControl(node: AccessibilityNodeInfo): Boolean {
        if (HIGH_IMPACT_LABEL.containsMatchIn(nodeOwnLabel(node))) return true
        val bounds = Rect()
        node.getBoundsInScreen(bounds)
        for (index in 0 until node.childCount) {
            val child = node.getChild(index) ?: continue
            val childBounds = Rect()
            child.getBoundsInScreen(childBounds)
            if ((bounds.contains(childBounds) || Rect.intersects(bounds, childBounds)) &&
                HIGH_IMPACT_LABEL.containsMatchIn(nodeOwnLabel(child))
            ) return true
        }
        return false
    }

    private fun highImpactKey(packageName: String?, label: String, node: AccessibilityNodeInfo): String {
        val bounds = Rect()
        node.getBoundsInScreen(bounds)
        return (packageName.orEmpty() + "|" + label.lowercase() + "|" +
            bounds.left + ":" + bounds.top + ":" + bounds.right + ":" + bounds.bottom)
    }

    /** Android-owned permission/install dialogs must remain a direct user decision. */
    private fun isSystemConfirmationUi(packageName: String): Boolean =
        packageName == "com.android.systemui" ||
            packageName.contains("permissioncontroller", ignoreCase = true) ||
            packageName == "com.android.packageinstaller" ||
            packageName == "com.google.android.packageinstaller"

    /**
     * Ask once when a different installed app becomes foreground. Approval is
     * scoped to that package and expires after ten minutes; it never grants an
     * Android permission or bypasses the separate high-impact action prompts.
     */
    private fun requestAppSessionApproval(packageName: String) {
        if (packageName.isBlank() || packageName == this.packageName) return
        if (isSystemConfirmationUi(packageName) || isAllowAllAppsAccessEnabled()) return
        val now = System.currentTimeMillis()
        if ((approvedAppSessions[packageName] ?: 0L) > now) return
        if ((deniedAppAccessUntil[packageName] ?: 0L) > now) return
        if (!pendingAppAccessApprovals.add(packageName)) return

        mainHandler.post {
            val bot = floatingBot
            if (bot == null) {
                pendingAppAccessApprovals.remove(packageName)
                BridgeUiState.update("Uygulama izni ekranı hazır değil · erişim engellendi")
                return@post
            }
            val appInfo = runCatching { packageManager.getApplicationInfo(packageName, 0) }.getOrNull()
            if (appInfo == null) {
                pendingAppAccessApprovals.remove(packageName)
                return@post
            }
            val appLabel = runCatching { appInfo.loadLabel(packageManager).toString() }
                .getOrDefault(packageName)
            bot.showApproval("ZUNO'nun $appLabel uygulamasını 10 dakika boyunca görmesine ve kontrol etmesine izin veriyor musun?") { allowed ->
                pendingAppAccessApprovals.remove(packageName)
                if (allowed) {
                    approvedAppSessions[packageName] = System.currentTimeMillis() + APP_ACCESS_SESSION_MS
                    deniedAppAccessUntil.remove(packageName)
                    BridgeUiState.update("$appLabel için 10 dakikalık ZUNO oturum izni verildi")
                } else {
                    approvedAppSessions.remove(packageName)
                    deniedAppAccessUntil[packageName] = System.currentTimeMillis() + APP_ACCESS_DENIAL_COOLDOWN_MS
                    BridgeUiState.update("$appLabel erişimi reddedildi · ZUNO işlemi durdurdu")
                }
            }
        }
    }

    /** Returns true while confirmation is still required. Approval is one-shot and expires quickly. */
    private fun requestHighImpactApproval(key: String, label: String): Boolean {
        val now = System.currentTimeMillis()
        val approvedUntil = approvedHighImpactActions.remove(key)
        if (approvedUntil != null && approvedUntil >= now) return false
        if (pendingHighImpactApprovals.add(key)) {
            mainHandler.post {
                val bot = floatingBot
                if (bot == null) {
                    pendingHighImpactApprovals.remove(key)
                    BridgeUiState.update("Onay merkezi hazır değil · işlem engellendi")
                } else {
                    bot.showApproval(label) { allowed ->
                        pendingHighImpactApprovals.remove(key)
                        if (allowed) {
                            approvedHighImpactActions[key] = System.currentTimeMillis() + 15_000L
                            BridgeUiState.update("Tek seferlik izin verildi · işlemi yeniden dene")
                        } else {
                            approvedHighImpactActions.remove(key)
                            BridgeUiState.update("İşlem reddedildi · ZUNO devam etmeyecek")
                        }
                    }
                }
            }
        }
        return true
    }

    private fun hasHighImpactLabelInAncestors(node: AccessibilityNodeInfo): Boolean {
        var current: AccessibilityNodeInfo? = node.parent
        var depth = 0
        while (current != null && depth <= 5) {
            if (HIGH_IMPACT_LABEL.containsMatchIn(nodeOwnLabel(current))) return true
            current = current.parent
            depth += 1
        }
        return false
    }

    private fun dispatchGestureAndWait(gesture: GestureDescription, timeoutMs: Long = 2500L): Boolean {
        val latch = CountDownLatch(1)
        val completed = AtomicBoolean(false)
        val accepted = dispatchGesture(
            gesture,
            object : GestureResultCallback() {
                override fun onCompleted(gestureDescription: GestureDescription) {
                    completed.set(true)
                    latch.countDown()
                }

                override fun onCancelled(gestureDescription: GestureDescription) {
                    latch.countDown()
                }
            },
            gestureCallbackHandler
        )
        if (!accepted) return false
        return try {
            latch.await(timeoutMs, TimeUnit.MILLISECONDS) && completed.get()
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        }
    }

    private fun longPress(args: JSONObject): JSONObject {
        val x = args.optDouble("x", Double.NaN)
        val y = args.optDouble("y", Double.NaN)
        if (!x.isFinite() || !y.isFinite() || x !in 0.0..1.0 || y !in 0.0..1.0) {
            return failure("INVALID_COORDINATES")
        }
        val root = rootInActiveWindow ?: return failure("NO_ACTIVE_WINDOW")
        val bounds = Rect()
        root.getBoundsInScreen(bounds)
        if (bounds.width() <= 0 || bounds.height() <= 0) return failure("ACTIVE_WINDOW_BOUNDS_UNAVAILABLE")
        val px = bounds.left + (x * (bounds.width() - 1)).toInt()
        val py = bounds.top + (y * (bounds.height() - 1)).toInt()
        val target = findClickableNodeAt(root, px, py, 0)
        if (target != null && (isHighImpactControl(target) || hasHighImpactLabelInAncestors(target))) {
            val label = nodeActionLabel(target)
            val key = highImpactKey(root.packageName?.toString(), label, target)
            if (requestHighImpactApproval(key, label)) {
                return failure("USER_CONFIRMATION_REQUIRED: approve this one long-press action on the phone, then retry.")
            }
        } else if (hasHighImpactLabelAtPoint(root, px, py, 0)) {
            val label = "Uzun basılan yüksek etkili kontrol"
            val key = root.packageName.toString() + "|long-press:" + px + ":" + py
            if (requestHighImpactApproval(key, label)) {
                return failure("USER_CONFIRMATION_REQUIRED: approve this one long-press action on the phone, then retry.")
            }
        }
        val duration = args.optLong("duration_ms", 700L).coerceIn(500L, 1800L)
        val path = Path().apply { moveTo(px.toFloat(), py.toFloat()) }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0L, duration))
            .build()
        if (!dispatchGestureAndWait(gesture, duration + 1200L)) {
            return failure("GESTURE_NOT_COMPLETED: Android did not confirm the long press.")
        }
        return success(JSONObject().put("performed", true).put("method", "long_press"))
    }

    private fun swipe(args: JSONObject): JSONObject {
        val normalized = listOf(
            args.optDouble("start_x", Double.NaN),
            args.optDouble("start_y", Double.NaN),
            args.optDouble("end_x", Double.NaN),
            args.optDouble("end_y", Double.NaN)
        )
        if (normalized.any { !it.isFinite() || it !in 0.0..1.0 }) {
            return failure("INVALID_COORDINATES: swipe values must be between 0 and 1.")
        }

        val root = rootInActiveWindow ?: return failure("NO_ACTIVE_WINDOW")
        val bounds = Rect()
        root.getBoundsInScreen(bounds)
        if (bounds.width() <= 0 || bounds.height() <= 0) {
            return failure("ACTIVE_WINDOW_BOUNDS_UNAVAILABLE")
        }

        val startX = (bounds.left + normalized[0] * (bounds.width() - 1)).toFloat()
        val startY = (bounds.top + normalized[1] * (bounds.height() - 1)).toFloat()
        val endX = (bounds.left + normalized[2] * (bounds.width() - 1)).toFloat()
        val endY = (bounds.top + normalized[3] * (bounds.height() - 1)).toFloat()
        val duration = args.optLong("duration_ms", 350L).coerceIn(100L, 2000L)

        val targetAtEnd = findClickableNodeAt(root, endX.toInt(), endY.toInt(), 0)
        if (targetAtEnd != null && (isHighImpactControl(targetAtEnd) || hasHighImpactLabelInAncestors(targetAtEnd))) {
            val label = nodeActionLabel(targetAtEnd)
            val key = highImpactKey(root.packageName?.toString(), label, targetAtEnd)
            if (requestHighImpactApproval(key, label)) {
                return failure("USER_CONFIRMATION_REQUIRED: approve this one swipe action on the phone, then retry.")
            }
        }
        val path = Path().apply {
            moveTo(startX, startY)
            lineTo(endX, endY)
        }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0L, duration))
            .build()
        if (!dispatchGestureAndWait(gesture, duration + 1200L)) {
            return failure("GESTURE_NOT_COMPLETED: Android did not confirm the swipe.")
        }
        return success(JSONObject().put("accepted", true).put("performed", true).put("verification_required", true))
    }

    private fun setGameMode(enabled: Boolean): JSONObject {
        gameModeEnabled = enabled
        ScreenCaptureService.setGameMode(enabled)
        BridgeUiState.update(
            if (enabled) "Oyun modu açık · hızlı ekran yakalama" else "Oyun modu kapalı · normal ekran yakalama"
        )
        return success(
            JSONObject()
                .put("enabled", enabled)
                .put("capture_interval_ms", if (enabled) 140 else 250)
                .put("max_image_side", if (enabled) 960 else 1440)
        )
    }

    /**
     * Sends one or two simultaneous game touches in a single Android gesture.
     * This is deliberately limited to foreground apps categorized as games.
     */
    private fun gameTouch(args: JSONObject): JSONObject {
        if (!gameModeEnabled) return failure("GAME_MODE_REQUIRED: call set_game_mode(enabled=true) first.")
        val root = rootInActiveWindow ?: return failure("NO_ACTIVE_WINDOW")
        val activePackage = root.packageName?.toString() ?: return failure("NO_ACTIVE_PACKAGE")
        val appInfo = try {
            packageManager.getApplicationInfo(activePackage, 0)
        } catch (_: Exception) {
            return failure("ACTIVE_APP_NOT_FOUND")
        }
        if (activePackage != "com.supercell.brawlstars" &&
            appInfo.category != ApplicationInfo.CATEGORY_GAME
        ) {
            return failure("GAME_APP_REQUIRED: game_touch is only available while a game is in the foreground.")
        }

        val pointers = args.optJSONArray("pointers") ?: return failure("INVALID_POINTERS")
        if (pointers.length() !in 1..2) return failure("INVALID_POINTER_COUNT: use one or two simultaneous pointers.")

        val bounds = Rect()
        root.getBoundsInScreen(bounds)
        if (bounds.width() <= 0 || bounds.height() <= 0) return failure("ACTIVE_WINDOW_BOUNDS_UNAVAILABLE")

        val duration = args.optLong("duration_ms", 160L).coerceIn(100L, 700L)
        val builder = GestureDescription.Builder()
        for (index in 0 until pointers.length()) {
            val pointer = pointers.optJSONObject(index) ?: return failure("INVALID_POINTER")
            val coords = listOf(
                pointer.optDouble("start_x", Double.NaN),
                pointer.optDouble("start_y", Double.NaN),
                pointer.optDouble("end_x", Double.NaN),
                pointer.optDouble("end_y", Double.NaN)
            )
            if (coords.any { !it.isFinite() || it !in 0.0..1.0 }) {
                return failure("INVALID_COORDINATES: game touch coordinates must be between 0 and 1.")
            }

            val startX = bounds.left + (coords[0] * (bounds.width() - 1)).toFloat()
            val startY = bounds.top + (coords[1] * (bounds.height() - 1)).toFloat()
            val endX = bounds.left + (coords[2] * (bounds.width() - 1)).toFloat()
            val endY = bounds.top + (coords[3] * (bounds.height() - 1)).toFloat()

            val target = findClickableNodeAt(root, endX.toInt(), endY.toInt(), 0)
            if (target != null && (isHighImpactControl(target) || hasHighImpactLabelInAncestors(target))) {
                val label = nodeActionLabel(target)
                val key = highImpactKey(activePackage, label, target)
                if (requestHighImpactApproval(key, label)) {
                    return failure("USER_CONFIRMATION_REQUIRED: approve this one action on the phone, then retry game_touch.")
                }
            }

            val path = Path().apply {
                moveTo(startX, startY)
                lineTo(endX, endY)
            }
            builder.addStroke(GestureDescription.StrokeDescription(path, 0L, duration))
        }

        val completed = dispatchGestureAndWait(builder.build(), duration + 900L)
        if (!completed) return failure("GAME_GESTURE_NOT_COMPLETED: Android did not confirm the touch.")
        return success(
            JSONObject()
                .put("performed", true)
                .put("pointer_count", pointers.length())
                .put("duration_ms", duration)
                .put("verification_required", false)
        )
    }

    private fun typeText(text: String): JSONObject {
        if (text.isBlank() || text.length > 2000) return failure("INVALID_TEXT")
        val root = rootInActiveWindow ?: return failure("NO_ACTIVE_WINDOW")
        val focused = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
            ?: return failure("NO_FOCUSED_INPUT")
        if (focused.isPassword) return failure("PASSWORD_FIELD_BLOCKED")
        if (!focused.isEditable || !focused.isEnabled) return failure("FOCUSED_NODE_NOT_EDITABLE")

        val bundle = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        }
        val performed = focused.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, bundle)
        if (!performed) return failure("ACTION_NOT_PERFORMED: Android rejected the text input.")
        return success(JSONObject().put("performed", true))
    }

    private fun listApps(): JSONObject {
        // QUERY_ALL_PACKAGES allows this user-facing device-control tool to include
        // installed apps that do not publish a launcher icon (where Android permits it).
        val apps = packageManager.getInstalledApplications(0)
            .asSequence()
            .filter { it.enabled }
            .map { info ->
                val label = runCatching { info.loadLabel(packageManager)?.toString().orEmpty() }
                    .getOrDefault(info.packageName)
                JSONObject()
                    .put("label", label.ifBlank { info.packageName })
                    .put("package_name", info.packageName)
                    .put("system_app", (info.flags and ApplicationInfo.FLAG_SYSTEM) != 0)
                    .put("launchable", packageManager.getLaunchIntentForPackage(info.packageName) != null)
            }
            .distinctBy { it.optString("package_name") }
            .sortedWith(compareBy<JSONObject>({ it.optBoolean("system_app") }, { it.optString("label").lowercase() }))
            .toList()
        val result = JSONArray()
        apps.forEach { result.put(it) }
        return success(JSONObject().put("count", result.length()).put("apps", result))
    }

    private fun googleSearch(query: String): JSONObject {
        val cleaned = query.trim().take(200)
        if (cleaned.length < 2) return failure("INVALID_SEARCH_QUERY")
        val searchUri = Uri.parse("https://www.google.com/search")
            .buildUpon()
            .appendQueryParameter("q", cleaned)
            .build()
        return openUrl(searchUri.toString())
    }

    private fun openUrl(rawUrl: String): JSONObject {
        val uri = runCatching { Uri.parse(rawUrl) }.getOrNull()
            ?: return failure("INVALID_URL")
        if (uri.scheme != "https" || uri.host.isNullOrBlank() || !uri.userInfo.isNullOrBlank()) {
            return failure("UNSAFE_URL: only credential-free HTTPS URLs are allowed.")
        }
        val intent = Intent(Intent.ACTION_VIEW, uri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (intent.resolveActivity(packageManager) == null) return failure("NO_BROWSER_AVAILABLE")
        startActivity(intent)
        return success(JSONObject().put("opened", uri.toString()))
    }

    private fun downloadFile(args: JSONObject): JSONObject {
        val rawUrl = args.optString("url")
        val uri = runCatching { Uri.parse(rawUrl) }.getOrNull()
            ?: return failure("INVALID_DOWNLOAD_URL")
        if (uri.scheme != "https" || uri.host.isNullOrBlank() || !uri.userInfo.isNullOrBlank()) {
            return failure("UNSAFE_DOWNLOAD_URL: only credential-free HTTPS downloads are allowed.")
        }
        val requestedName = args.optString("filename").ifBlank {
            URLUtil.guessFileName(rawUrl, null, null)
        }
        val safeName = requestedName
            .substringAfterLast('/')
            .replace(Regex("[^A-Za-z0-9._-]"), "_")
            .take(160)
            .ifBlank { "zuno_download" }
        val request = DownloadManager.Request(uri)
            .setTitle(safeName)
            .setDescription("ZUNO Control AI · Downloads")
            .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
            .setAllowedOverMetered(true)
            .setAllowedOverRoaming(false)
            .setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, safeName)
        val manager = getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
        val id = manager.enqueue(request)
        return success(
            JSONObject()
                .put("download_id", id)
                .put("filename", safeName)
                .put("destination", "Downloads/$safeName")
                .put("status", "queued")
                .put("message", "Android DownloadManager accepted the download. Check download_status before opening or installing.")
        )
    }

    private fun downloadStatus(downloadId: Long): JSONObject {
        if (downloadId <= 0L) return failure("INVALID_DOWNLOAD_ID")
        val manager = getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
        val cursor = manager.query(DownloadManager.Query().setFilterById(downloadId))
            ?: return failure("DOWNLOAD_NOT_FOUND")
        cursor.use {
            if (!it.moveToFirst()) return failure("DOWNLOAD_NOT_FOUND")
            val status = it.getInt(it.getColumnIndexOrThrow(DownloadManager.COLUMN_STATUS))
            val reason = it.getInt(it.getColumnIndexOrThrow(DownloadManager.COLUMN_REASON))
            val downloaded = it.getLong(it.getColumnIndexOrThrow(DownloadManager.COLUMN_BYTES_DOWNLOADED_SO_FAR))
            val total = it.getLong(it.getColumnIndexOrThrow(DownloadManager.COLUMN_TOTAL_SIZE_BYTES))
            val title = it.getString(it.getColumnIndexOrThrow(DownloadManager.COLUMN_TITLE)).orEmpty()
            val statusName = when (status) {
                DownloadManager.STATUS_PENDING -> "pending"
                DownloadManager.STATUS_RUNNING -> "running"
                DownloadManager.STATUS_PAUSED -> "paused"
                DownloadManager.STATUS_SUCCESSFUL -> "completed"
                DownloadManager.STATUS_FAILED -> "failed"
                else -> "unknown"
            }
            return success(
                JSONObject()
                    .put("download_id", downloadId)
                    .put("filename", title)
                    .put("status", statusName)
                    .put("reason", reason)
                    .put("bytes_downloaded", downloaded)
                    .put("total_bytes", total)
                    .put("progress_percent", if (total > 0L) (downloaded * 100L / total).coerceIn(0L, 100L) else JSONObject.NULL)
                    .put("complete", status == DownloadManager.STATUS_SUCCESSFUL)
            )
        }
    }

    private fun openDownload(downloadId: Long): JSONObject {
        if (downloadId <= 0L) return failure("INVALID_DOWNLOAD_ID")
        val manager = getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
        val cursor = manager.query(DownloadManager.Query().setFilterById(downloadId))
            ?: return failure("DOWNLOAD_NOT_FOUND")
        cursor.use {
            if (!it.moveToFirst()) return failure("DOWNLOAD_NOT_FOUND")
            val status = it.getInt(it.getColumnIndexOrThrow(DownloadManager.COLUMN_STATUS))
            if (status != DownloadManager.STATUS_SUCCESSFUL) {
                return failure("DOWNLOAD_NOT_COMPLETE: check download_status before opening.")
            }
            val uri = manager.getUriForDownloadedFile(downloadId) ?: return failure("DOWNLOAD_URI_UNAVAILABLE")
            val mime = manager.getMimeTypeForDownloadedFile(downloadId) ?: "*/*"
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, mime)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            if (intent.resolveActivity(packageManager) == null) return failure("NO_COMPATIBLE_APP")
            startActivity(intent)
            return success(JSONObject().put("opened", true).put("mime_type", mime))
        }
    }

    private fun installApk(downloadId: Long): JSONObject {
        if (downloadId <= 0L) return failure("INVALID_DOWNLOAD_ID")
        val manager = getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
        val cursor = manager.query(DownloadManager.Query().setFilterById(downloadId))
            ?: return failure("DOWNLOAD_NOT_FOUND")
        var title = ""
        cursor.use {
            if (!it.moveToFirst()) return failure("DOWNLOAD_NOT_FOUND")
            if (it.getInt(it.getColumnIndexOrThrow(DownloadManager.COLUMN_STATUS)) != DownloadManager.STATUS_SUCCESSFUL) {
                return failure("APK_DOWNLOAD_NOT_COMPLETE")
            }
            title = it.getString(it.getColumnIndexOrThrow(DownloadManager.COLUMN_TITLE)).orEmpty()
        }
        val mime = manager.getMimeTypeForDownloadedFile(downloadId).orEmpty()
        if (!title.endsWith(".apk", ignoreCase = true) && mime != "application/vnd.android.package-archive") {
            return failure("NOT_AN_APK: only a completed APK download can be sent to the system installer.")
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !packageManager.canRequestPackageInstalls()) {
            val approvedUntil = approvedUnknownAppsSettingsUntil
            if (approvedUntil < System.currentTimeMillis()) {
                mainHandler.post {
                    floatingBot?.showApproval("APK kurulumu için ZUNO'ya bilinmeyen uygulamaları yükleme ayarını açma izni veriyor musun?") { allowed ->
                        if (allowed) {
                            approvedUnknownAppsSettingsUntil = System.currentTimeMillis() + 15_000L
                            BridgeUiState.update("Tek seferlik izin verildi · APK ayarını açmak için işlemi yeniden dene")
                        } else {
                            approvedUnknownAppsSettingsUntil = 0L
                            BridgeUiState.update("APK yükleme izni reddedildi")
                        }
                    }
                }
                return failure("USER_CONFIRMATION_REQUIRED: approve the ZUNO floating card, then retry install_apk to open Android's install-source settings.")
            }
            approvedUnknownAppsSettingsUntil = 0L
            val settingsIntent = Intent(
                Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                Uri.parse("package:$packageName")
            ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            startActivity(settingsIntent)
            return success(
                JSONObject()
                    .put("user_action_required", true)
                    .put("permission", "Install unknown apps")
                    .put("message", "Android settings opened after ZUNO approval. Enable Allow from this source, return to ZUNO, then call install_apk again.")
            )
        }
        val apkUri = manager.getUriForDownloadedFile(downloadId) ?: return failure("APK_URI_UNAVAILABLE")
        val installIntent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(apkUri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        if (installIntent.resolveActivity(packageManager) == null) return failure("SYSTEM_PACKAGE_INSTALLER_UNAVAILABLE")
        startActivity(installIntent)
        return success(
            JSONObject()
                .put("installer_opened", true)
                .put("user_confirmation_required", true)
                .put("message", "Android system installer is open. Review the app details and confirm installation on the phone.")
        )
    }

    private fun openAppSettings(packageName: String): JSONObject {
        if (!PACKAGE_NAME.matches(packageName)) return failure("INVALID_PACKAGE_NAME")
        try {
            packageManager.getApplicationInfo(packageName, 0)
        } catch (_: Exception) {
            return failure("APP_NOT_INSTALLED: no installed application matches this exact package name.")
        }
        val settingsIntent = Intent(
            Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
            Uri.fromParts("package", packageName, null)
        ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (settingsIntent.resolveActivity(packageManager) == null) return failure("APP_SETTINGS_UNAVAILABLE")
        startActivity(settingsIntent)
        return success(
            JSONObject()
                .put("opened", true)
                .put("package_name", packageName)
                .put("message", "Android app settings opened. The device owner must review and change permissions manually.")
        )
    }

    private fun openApp(packageName: String): JSONObject {
        if (!PACKAGE_NAME.matches(packageName)) return failure("INVALID_PACKAGE_NAME")
        try {
            packageManager.getApplicationInfo(packageName, 0)
        } catch (_: Exception) {
            return failure("APP_NOT_INSTALLED: no installed application matches this exact package name.")
        }
        val launchIntent: Intent = packageManager.getLaunchIntentForPackage(packageName)
            ?: return failure("APP_HAS_NO_LAUNCHER_ACTIVITY: verify the package name and installation.")
        launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        startActivity(launchIntent)
        return success(JSONObject().put("launched", packageName))
    }

    private fun success(data: Any): JSONObject = JSONObject()
        .put("ok", true)
        .put("data", data)

    private fun failure(error: String): JSONObject = JSONObject()
        .put("ok", false)
        .put("error", error)

    companion object {
        private const val HEARTBEAT_INTERVAL_MS = 15_000L
        private const val APP_ACCESS_SESSION_MS = 10 * 60 * 1000L
        private const val APP_ACCESS_DENIAL_COOLDOWN_MS = 30 * 1000L
        private const val MAX_NODES = 300
        private const val MAX_DEPTH = 18
        private const val MAX_TEXT_LENGTH = 240
        private const val NODE_TTL_MS = 3_000L
        private const val BATCH_TIMEOUT_MS = 20_000L
        private const val BATCH_STEP_YIELD_MS = 110L
        private val AD_CONTEXT_LABEL = Regex(
            """(?i)(\badvertisement\b|\bsponsored\b|\bads?\b|reklam|реклам|объявлен)"""
        )
        private val AD_SKIP_LABEL = Regex(
            """(?i)^(skip(\s+(ad|ads|video))?|skip this ad|reklamı atla|reklami atla|reklamı geç|reklami gec|reklamı keç|рекламу пропустить|пропустить рекламу|пропустить объявление)(\s*[:(].*)?$"""
        )
        private val AD_CLOSE_LABEL = Regex(
            """(?i)^(close ad|dismiss ad|close advertisement|reklamı kapat|reklami kapat|рекламу закрыть|закрыть рекламу)$"""
        )
        private val AD_COUNTDOWN_LABEL = Regex(
            """(?i)(skip|atla|geç|keç|пропустить).{0,24}\b\d{1,2}\s*(s|sec|seconds|sn|saniye|секунд)"""
        )
        private const val SCREEN_READ_WAIT_MS = 400L
        private const val GAME_SCREEN_READ_WAIT_MS = 250L
        private const val SCREEN_READ_POLL_MS = 35L
        private val HIGH_IMPACT_LABEL = Regex(
            "\\b(send|publish|purchase|buy|pay|payment|transfer|delete|remove|erase|wipe|factory reset|reset device|submit|place order|cancel subscription|log out|sign out|revoke access|disable account|gönder|göndər|paylaş|paylas|satın al|satın al|öde|ödə|ödeme|ödəniş|köçür|sil|kaldır|qaldır|temizle|təmizlə|sıfırla|sifirla|sıfırla|fabrika ayarları|zavod ayarları|yayınla|dərc et|sifariş et|sipariş ver|aboneliği iptal et|abunəliyi ləğv et|çıkış yap|çıxış|erişimi iptal et|girişi ləğv et|hesabı devre dışı bırak|hesabı bağla|отправить|опубликовать|купить|оплатить|перевод|удалить|стереть|сброс|заводские настройки|отменить подписку|выйти|отключить аккаунт)\\b",
            RegexOption.IGNORE_CASE
        )
        private val PACKAGE_NAME = Regex("^[a-zA-Z0-9_]+(\\.[a-zA-Z0-9_]+)+$")
        @Volatile private var activeInstance: ZunoAccessibilityService? = null

        fun connectFromActivity(context: Context, url: String, token: String) {
            val service = activeInstance
            if (service == null) {
                BridgeUiState.update("Önce erişilebilirlik iznini etkinleştir")
                return
            }
            service.connect(url, token)
        }

        fun disconnectFromActivity() {
            activeInstance?.disconnect()
        }

        fun setAllowAllAppsAccess(enabled: Boolean): Boolean {
            val service = activeInstance ?: return false
            service.setAllowAllAppsAccessEnabled(enabled)
            return true
        }

        fun isAllowAllAppsAccessEnabled(): Boolean =
            activeInstance?.isAllowAllAppsAccessEnabled() ?: false

        fun sendVoiceCommand(transcript: String): Boolean = sendUserCommand(transcript)

        fun sendTextCommand(text: String): Boolean = sendUserCommand(text)

        private fun sendUserCommand(text: String): Boolean {
            val safeText = text.trim().take(500)
            if (safeText.isBlank()) return false
            val socket = activeInstance?.deviceSocket ?: return false
            return socket.send(
                JSONObject()
                    .put("type", "voice_command")
                    .put("text", safeText)
                    .put("captured_at", System.currentTimeMillis())
                    .toString()
            )
        }
    }
}
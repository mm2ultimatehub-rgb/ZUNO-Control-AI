package ai.zuno.control.control

import android.app.AlertDialog
import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Context
import android.content.Intent
import android.graphics.Path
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
    private val pendingHighImpactApprovals = mutableSetOf<String>()
    private val approvedHighImpactActions = mutableMapOf<String, Long>()
    private var lastSnapshotPackage: String? = null
    private var lastSnapshotAt: Long = 0L
    private var lastScreenReadPackage: String? = null
    private var lastScreenReadAt: Long = 0L
    private var lastScreenReadActivityAt: Long = 0L
    private var lastScreenActivityAt: Long = 0L
    private var lastScreenActivitySignature: String? = null
    private var lastScreenActivitySignatureAt: Long = 0L
    private var floatingBot: FloatingBotController? = null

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
        val delayMs = (2_000L shl exponent).coerceAtMost(60_000L)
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
            scheduleStableScreenResponse(timeout, actionTask)
        } else {
            mainHandler.post { actionTask() }
        }
    }

    private fun executeAction(action: String, args: JSONObject): JSONObject {
        return when (action) {
            "get_ui_tree" -> success(readUiTree())
            "tap" -> tapNode(args.optString("node_id"))
            "tap_at" -> tapAt(args)
            "swipe" -> swipe(args)
            "type_text" -> typeText(args.optString("text"))
            "press_back" -> if (performGlobalAction(GLOBAL_ACTION_BACK)) {
                success(JSONObject().put("performed", true))
            } else {
                failure("ACTION_NOT_PERFORMED: Android rejected the Back action.")
            }
            "open_app" -> openApp(args.optString("package_name"))
            "wait_for_screen" -> success(readUiTree())
            "screen_read" -> readScreenImage()
            else -> failure("UNKNOWN_ACTION")
        }
    }


    private fun readScreenImage(): JSONObject {
        var frame = ScreenCaptureService.latestFrame()
        for (attempt in 0 until 3) {
            val age = frame?.let { System.currentTimeMillis() - it.second } ?: Long.MAX_VALUE
            if (frame != null && age in 0..2_500L) break
            if (attempt < 2) {
                try { Thread.sleep(100L) } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    return failure("SCREEN_READ_INTERRUPTED")
                }
                frame = ScreenCaptureService.latestFrame()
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

    private fun scheduleStableScreenResponse(timeoutMs: Long, action: () -> Unit) {
        val deadline = System.currentTimeMillis() + timeoutMs
        val check = object : Runnable {
            override fun run() {
                val now = System.currentTimeMillis()
                val quietFor = now - lastScreenActivityAt
                if (quietFor >= 350L || now >= deadline) {
                    action()
                } else {
                    mainHandler.postDelayed(this, 120L)
                }
            }
        }
        mainHandler.postDelayed(check, 250L)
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
        val accepted = dispatchGesture(gesture, null, null)
        if (!accepted) return failure("GESTURE_NOT_ACCEPTED: Android rejected the coordinate gesture.")
        return success(
            JSONObject()
                .put("method", "coordinate_gesture")
                .put("accepted", true)
                .put("performed", false)
                .put("verification_required", true)
                .put("message", "Gesture queued by Android; completion is not confirmed. Call wait_for_screen and inspect the result before deciding whether to retry.")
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

    private fun hasHighImpactLabelInAncestors(node: AccessibilityNodeInfo): Boolean {
        var current: AccessibilityNodeInfo? = node
        var depth = 0
        while (current != null && depth <= 5) {
            if (containsHighImpactActionLabel(current, 0)) return true
            current = current.parent
            depth += 1
        }
        return false
    }

    private fun tapNode(id: String): JSONObject {
        val currentRoot = rootInActiveWindow ?: return failure("NO_ACTIVE_WINDOW")
        if (
            System.currentTimeMillis() - lastSnapshotAt > NODE_TTL_MS ||
            currentRoot.packageName?.toString() != lastSnapshotPackage
        ) {
            nodeCache.clear()
            return failure("STALE_NODE_ID: request get_ui_tree again.")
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

    /** Returns true while confirmation is still required. Approval is one-shot and expires quickly. */
    private fun requestHighImpactApproval(key: String, label: String): Boolean {
        val now = System.currentTimeMillis()
        val approvedUntil = approvedHighImpactActions.remove(key)
        if (approvedUntil != null && approvedUntil >= now) return false
        if (pendingHighImpactApprovals.add(key)) {
            val dialog = AlertDialog.Builder(this)
                .setTitle("ZUNO · İşlem onayı")
                .setMessage("\"" + label.take(100) + "\" işlemi yüksek etkili olabilir. Bu işlemi bir kez gerçekleştirmeye izin veriyor musun?")
                .setNegativeButton("İptal") { _, _ -> pendingHighImpactApprovals.remove(key) }
                .setPositiveButton("Bir kez izin ver") { _, _ ->
                    pendingHighImpactApprovals.remove(key)
                    approvedHighImpactActions[key] = System.currentTimeMillis() + 15_000L
                    BridgeUiState.update("Tek seferlik işlem onayı verildi · işlemi yeniden dene")
                }
                .setOnCancelListener { pendingHighImpactApprovals.remove(key) }
                .create()
            dialog.window?.setType(WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY)
            dialog.show()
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
        val accepted = dispatchGesture(gesture, null, null)
        if (!accepted) return failure("GESTURE_NOT_ACCEPTED: Android rejected the swipe.")
        return success(JSONObject().put("accepted", true).put("performed", false).put("verification_required", true))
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
        private const val MAX_NODES = 300
        private const val MAX_DEPTH = 18
        private const val MAX_TEXT_LENGTH = 240
        private const val NODE_TTL_MS = 3_000L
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
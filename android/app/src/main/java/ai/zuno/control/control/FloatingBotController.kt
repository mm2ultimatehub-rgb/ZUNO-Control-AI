package ai.zuno.control.control

import android.Manifest
import android.accessibilityservice.AccessibilityService
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.drawable.GradientDrawable
import android.animation.ValueAnimator
import android.view.animation.AccelerateDecelerateInterpolator
import androidx.dynamicanimation.animation.DynamicAnimation
import androidx.dynamicanimation.animation.SpringAnimation
import androidx.dynamicanimation.animation.SpringForce
import android.graphics.PixelFormat
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.view.Gravity
import android.view.MotionEvent
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import ai.zuno.control.BridgeUiState
import ai.zuno.control.MainActivity
import ai.zuno.control.capture.ScreenCaptureService
import java.util.Locale
import kotlin.math.abs

/** Small user-controlled bot overlay hosted by the enabled Accessibility service. */
class FloatingBotController(private val service: AccessibilityService) {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val windowManager = service.getSystemService(WindowManager::class.java)
    private val botFace = BotFaceView(service)
    private val panel = LinearLayout(service)
    private val botSize = dp(54)
    private val params = WindowManager.LayoutParams(
        botSize, botSize,
        WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
        PixelFormat.TRANSLUCENT
    ).apply {
        gravity = Gravity.TOP or Gravity.START
        // Keep the floating control away from page headings and form fields by default.
        x = (service.resources.displayMetrics.widthPixels - botSize - dp(16)).coerceAtLeast(dp(8))
        y = (service.resources.displayMetrics.heightPixels - botSize - dp(112)).coerceAtLeast(dp(72))
    }
    private var panelParams: WindowManager.LayoutParams? = null
    private var appAccessButton: Button? = null
    private var expanded = false
    private var speechRecognizer: SpeechRecognizer? = null
    private var listening = false
    private var lastX = 0f
    private var lastY = 0f
    private var startX = 0
    private var startY = 0
    private var dragged = false

    init {
        botFace.contentDescription = "ZUNO botunu aç"
        botFace.setOnTouchListener { _, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    lastX = event.rawX
                    lastY = event.rawY
                    startX = params.x
                    startY = params.y
                    dragged = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (event.rawX - lastX).toInt()
                    val dy = (event.rawY - lastY).toInt()
                    if (abs(dx) + abs(dy) > dp(5)) dragged = true
                    val display = service.resources.displayMetrics
                    val maxX = (display.widthPixels - botSize).coerceAtLeast(0)
                    val maxY = (display.heightPixels - botSize).coerceAtLeast(dp(24))
                    params.x = (startX + dx).coerceIn(0, maxX)
                    params.y = (startY + dy).coerceIn(dp(24), maxY)
                    runCatching { windowManager.updateViewLayout(botFace, params) }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (!dragged) togglePanel()
                    true
                }
                else -> true
            }
        }
        runCatching { windowManager.addView(botFace, params) }
            .onFailure { BridgeUiState.update("Yüzen bot açılamadı: " + (it.message ?: "pencere hatası")) }
        buildPanel()
    }

    private fun buildPanel() {
        panel.orientation = LinearLayout.VERTICAL
        panel.setPadding(dp(18), dp(17), dp(18), dp(16))
        panel.background = GradientDrawable().apply {
            setColor(0xF0122023.toInt())
            cornerRadius = dp(24).toFloat()
            setStroke(dp(1), 0xFF315456.toInt())
        }
        val header = LinearLayout(service).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, dp(9))
        }
        val panelBotFace = BotFaceView(service)
        header.addView(panelBotFace, LinearLayout.LayoutParams(dp(48), dp(48)).apply {
            rightMargin = dp(12)
        })
        val headingColumn = LinearLayout(service).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val title = TextView(service).apply {
            text = "ZUNO CONTROL"
            setTextColor(0xFFA3F0F0.toInt())
            textSize = 14f
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            letterSpacing = 0.08f
        }
        val subtitle = TextView(service).apply {
            text = "Kişisel AI asistanın"
            setTextColor(0xFF84A0A0.toInt())
            textSize = 11f
            setPadding(0, dp(3), 0, 0)
        }
        headingColumn.addView(title)
        headingColumn.addView(subtitle)
        header.addView(headingColumn, LinearLayout.LayoutParams(0, -2, 1f))
        val state = TextView(service).apply {
            text = "Hazır · Mikrofon kapalı"
            setTextColor(0xFFE6F2F2.toInt())
            textSize = 14f
            setPadding(0, dp(8), 0, dp(10))
        }
        val connection = TextView(service).apply {
            tag = "zuno_connection"
            text = "MCP · " + BridgeUiState.status.value
            setTextColor(0xFF84A0A0.toInt())
            textSize = 11f
            setPadding(0, dp(2), 0, dp(2))
        }
        val capture = TextView(service).apply {
            tag = "zuno_capture"
            text = "Ekran · " + BridgeUiState.captureStatus.value
            setTextColor(0xFF84A0A0.toInt())
            textSize = 11f
            setPadding(0, dp(2), 0, dp(8))
        }
        val consoleHeader = TextView(service).apply {
            text = "CANLI KONSOL"
            setTextColor(0xFFA3F0F0.toInt())
            textSize = 9f
            letterSpacing = 0.1f
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            setPadding(0, dp(4), 0, dp(4))
        }
        val console = TextView(service).apply {
            tag = "zuno_console"
            text = BridgeUiState.console.value.takeLast(3).joinToString("\n")
            setTextColor(0xFFB8CCCC.toInt())
            textSize = 9.5f
            maxLines = 3
            setPadding(dp(9), dp(8), dp(9), dp(8))
            background = GradientDrawable().apply {
                setColor(0xFF091315.toInt())
                cornerRadius = dp(10).toFloat()
                setStroke(dp(1), 0xFF243B3D.toInt())
            }
        }
        val statusCard = LinearLayout(service).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(9), dp(12), dp(9))
            background = GradientDrawable().apply {
                setColor(0xFF0B1719.toInt())
                cornerRadius = dp(15).toFloat()
                setStroke(dp(1), 0xFF294547.toInt())
            }
        }
        state.setPadding(0, dp(2), 0, dp(7))
        statusCard.addView(state)
        statusCard.addView(connection)
        statusCard.addView(capture)
        panel.addView(header)
        panel.addView(statusCard)
        panel.addView(consoleHeader)
        panel.addView(console, LinearLayout.LayoutParams(-1, dp(56)).apply { bottomMargin = dp(5) })
        panel.isFocusableInTouchMode = true
        val commandInput = EditText(service).apply {
            hint = "ZUNO'ya mesaj yaz…"
            setHintTextColor(0xFF84A0A0.toInt())
            setTextColor(0xFFE6F2F2.toInt())
            textSize = 13f
            setSingleLine(true)
            imeOptions = EditorInfo.IME_ACTION_SEND
            setPadding(dp(12), 0, dp(10), 0)
            background = GradientDrawable().apply {
                setColor(0xFF152629.toInt())
                cornerRadius = dp(13).toFloat()
                setStroke(dp(1), 0xFF385457.toInt())
            }
            setOnEditorActionListener { _, actionId, _ ->
                if (actionId == EditorInfo.IME_ACTION_SEND || actionId == EditorInfo.IME_ACTION_DONE) {
                    submitTextCommand(this)
                    true
                } else false
            }
        }
        val sendButton = actionButton("Gönder", 0xFFA3F0F0.toInt()) {
            submitTextCommand(commandInput)
        }.apply {
            layoutParams = LinearLayout.LayoutParams(dp(78), dp(44)).apply {
                leftMargin = dp(7)
                topMargin = dp(6)
            }
        }
        val commandRow = LinearLayout(service).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(commandInput, LinearLayout.LayoutParams(0, dp(44), 1f).apply { topMargin = dp(6) })
            addView(sendButton)
        }
        panel.addView(commandRow)
        appAccessButton = actionButton(
            if (ZunoAccessibilityService.isAllowAllAppsAccessEnabled()) "✓ Her şeye izin ver · AÇIK"
            else "Her şeye izin ver · KAPALI",
            if (ZunoAccessibilityService.isAllowAllAppsAccessEnabled()) 0xFFA3F0F0.toInt() else 0xFF294447.toInt()
        ) {
            val enabled = !ZunoAccessibilityService.isAllowAllAppsAccessEnabled()
            if (ZunoAccessibilityService.setAllowAllAppsAccess(enabled)) {
                appAccessButton?.text = if (enabled) "✓ Her şeye izin ver · AÇIK" else "Her şeye izin ver · KAPALI"
                appAccessButton?.setBackground(GradientDrawable().apply {
                    setColor(if (enabled) 0xFFA3F0F0.toInt() else 0xFF294447.toInt())
                    cornerRadius = dp(14).toFloat()
                    setStroke(dp(1), if (enabled) 0xFFB8FFFF.toInt() else 0xFF385457.toInt())
                })
                updatePanelState(
                    if (enabled) "Otomatik uygulama erişimi açık · hassas işlemler ve Android izinleri yine sorulur"
                    else "Otomatik erişim kapalı · uygulama bazlı izinler yeniden sorulur"
                )
            } else {
                updatePanelState("Önce ZUNO erişilebilirlik servisini etkinleştir")
            }
        }
        panel.addView(appAccessButton)
        panel.addView(actionButton("Mikrofona dokun · konuş", 0xFFA3F0F0.toInt()) {
            if (listening) stopListening() else startListening()
        })
        panel.addView(actionButton("Ekran paylaşımını başlat", 0xFF294447.toInt()) {
            showApproval("Ekranını ZUNO ile paylaşmak istiyor musun?") { allowed ->
                if (allowed) {
                    openMainActivity(MainActivity.ACTION_START_SCREEN_SHARE)
                    updatePanelState("Android ekran paylaşımı onayı açılıyor…")
                } else {
                    updatePanelState("Ekran paylaşımı reddedildi")
                }
            }
            updatePanelState("Ekran paylaşımı için onayın bekleniyor")
        })
        panel.addView(actionButton("Ekran paylaşımını durdur", 0xFF294447.toInt()) {
            service.stopService(Intent(service, ScreenCaptureService::class.java))
            updatePanelState("Ekran paylaşımı durduruldu")
        })
        panel.addView(actionButton("Acil durdurma", 0xFF633535.toInt()) {
            stopListening()
            ZunoAccessibilityService.disconnectFromActivity()
            updatePanelState("Bağlantı ve ekran paylaşımı durduruldu")
        })
        panel.addView(actionButton("Küçült", 0xFF1B2C2E.toInt()) { hidePanel() })
        panelParams = WindowManager.LayoutParams(
            dp(264), WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = dp(16)
            y = dp(260)
        }
        panel.tag = state
    }

    private fun actionButton(label: String, background: Int, action: () -> Unit): Button =
        Button(service).apply {
            text = label
            setTextColor(if (background == 0xFFA3F0F0.toInt()) 0xFF0B1214.toInt() else 0xFFE6F2F2.toInt())
            setBackground(GradientDrawable().apply {
                setColor(background)
                cornerRadius = dp(14).toFloat()
                setStroke(dp(1), if (background == 0xFFA3F0F0.toInt()) 0xFFB8FFFF.toInt() else 0xFF385457.toInt())
            })
            textSize = 12f
            isAllCaps = false
            letterSpacing = 0.01f
            elevation = 0f
            stateListAnimator = null
            minimumHeight = dp(44)
            minimumWidth = 0
            setPadding(dp(12), 0, dp(12), 0)
            gravity = Gravity.CENTER
            setOnClickListener {
                performHapticFeedback(android.view.HapticFeedbackConstants.VIRTUAL_KEY)
                action()
            }
            val margin = LinearLayout.LayoutParams(-1, dp(44))
            margin.topMargin = dp(6)
            layoutParams = margin
        }

    private var approvalView: LinearLayout? = null
    private var approvalTimeout: Runnable? = null
    private var approvalCountdown: ValueAnimator? = null
    private val approvalSprings = mutableListOf<SpringAnimation>()
    private var approvalCallback: ((Boolean) -> Unit)? = null
    private var approvalResolved = false

    /** Animated, one-action approval card anchored near the floating ZUNO bot. */
    fun showApproval(label: String, onDecision: (Boolean) -> Unit) {
        runCatching {
            clearApprovalImmediately(notifyPending = true)
            approvalCallback = onDecision
            approvalResolved = false

            val card = LinearLayout(service).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(18), dp(16), dp(18), dp(16))
                background = GradientDrawable().apply {
                    setColor(0xF0132225.toInt())
                    cornerRadius = dp(24).toFloat()
                    setStroke(dp(1), 0xFF426B6D.toInt())
                }
                alpha = 0f
                translationY = dp(34).toFloat()
                scaleX = 0.94f
                scaleY = 0.94f
                elevation = dp(12).toFloat()
                contentDescription = "ZUNO işlem onayı"
            }

            val header = LinearLayout(service).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            val orb = ApprovalOrbView(service)
            header.addView(orb, LinearLayout.LayoutParams(dp(44), dp(44)).apply {
                rightMargin = dp(12)
            })

            val headingColumn = LinearLayout(service).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_VERTICAL
            }
            val heading = TextView(service).apply {
                text = "ZUNO SANA SORUYOR"
                setTextColor(0xFFA3F0F0.toInt())
                textSize = 12f
                setTypeface(typeface, android.graphics.Typeface.BOLD)
                letterSpacing = 0.075f
            }
            val headingSub = TextView(service).apply {
                text = "Bir işlem için onayın gerekiyor"
                setTextColor(0xFF9CB7B8.toInt())
                textSize = 11f
                setPadding(0, dp(3), 0, 0)
            }
            headingColumn.addView(heading)
            headingColumn.addView(headingSub)
            header.addView(headingColumn, LinearLayout.LayoutParams(0, -2, 1f))
            card.addView(header)

            val message = TextView(service).apply {
                text = label.take(150)
                setTextColor(0xFFEAF7F7.toInt())
                textSize = 15f
                setTypeface(typeface, android.graphics.Typeface.BOLD)
                maxLines = 3
                ellipsize = android.text.TextUtils.TruncateAt.END
                setPadding(0, dp(15), 0, dp(5))
            }
            card.addView(message)

            val detail = TextView(service).apply {
                text = "Yalnızca bu işlem için geçerlidir."
                setTextColor(0xFF91AAAA.toInt())
                textSize = 11f
                setPadding(0, 0, 0, dp(12))
            }
            card.addView(detail)

            val countdownLabel = TextView(service).apply {
                text = "Yanıt bekleniyor · 20 sn"
                setTextColor(0xFFA3F0F0.toInt())
                textSize = 11f
                setTypeface(android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL))
                setPadding(0, 0, 0, dp(6))
            }
            card.addView(countdownLabel)

            val progressTrack = android.widget.FrameLayout(service).apply {
                background = GradientDrawable().apply {
                    setColor(0xFF263B3D.toInt())
                    cornerRadius = dp(4).toFloat()
                }
            }
            val progressFill = View(service).apply {
                background = GradientDrawable().apply {
                    setColor(0xFFA3F0F0.toInt())
                    cornerRadius = dp(4).toFloat()
                }
                pivotX = 0f
            }
            progressTrack.addView(progressFill, android.widget.FrameLayout.LayoutParams(-1, -1, Gravity.START))
            card.addView(progressTrack, LinearLayout.LayoutParams(-1, dp(4)).apply {
                bottomMargin = dp(14)
            })

            val actions = LinearLayout(service).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER
            }
            val deny = actionButton("Reddet", 0xFF633B3F.toInt()) {
                resolveApproval(false, "İşlem reddedildi")
            }.apply {
                textSize = 13f
                layoutParams = LinearLayout.LayoutParams(0, dp(48), 1f).apply {
                    rightMargin = dp(6)
                }
            }
            val allow = actionButton("İzin ver", 0xFFA3F0F0.toInt()) {
                resolveApproval(true, "İzin verildi")
            }.apply {
                textSize = 13f
                layoutParams = LinearLayout.LayoutParams(0, dp(48), 1f).apply {
                    leftMargin = dp(6)
                }
            }
            actions.addView(deny)
            actions.addView(allow)
            card.addView(actions)

            val display = service.resources.displayMetrics
            val p = WindowManager.LayoutParams(
                (display.widthPixels - dp(28)).coerceAtMost(dp(348)),
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
                y = if (params.y < dp(230)) {
                    (params.y + dp(72)).coerceAtMost(display.heightPixels - dp(210))
                } else {
                    (params.y - dp(205)).coerceAtLeast(dp(42))
                }
            }

            windowManager.addView(card, p)
            approvalView = card

            // Spring-driven entrance: quick lift, gentle overshoot, then settle.
            card.animate()
                .alpha(1f)
                .setDuration(170L)
                .setInterpolator(android.view.animation.PathInterpolator(0.2f, 0f, 0f, 1f))
                .start()
            approvalSprings.clear()
            approvalSprings += SpringAnimation(card, DynamicAnimation.TRANSLATION_Y).apply {
                spring = SpringForce(0f).apply {
                    stiffness = 620f
                    dampingRatio = 0.78f
                }
            }
            approvalSprings += SpringAnimation(card, DynamicAnimation.SCALE_X).apply {
                spring = SpringForce(1f).apply {
                    stiffness = 620f
                    dampingRatio = 0.82f
                }
            }
            approvalSprings += SpringAnimation(card, DynamicAnimation.SCALE_Y).apply {
                spring = SpringForce(1f).apply {
                    stiffness = 620f
                    dampingRatio = 0.82f
                }
            }
            approvalSprings.forEach { it.start() }

            botFace.mode = BotFaceView.Mode.THINKING
            botFace.invalidate()

            val duration = 20_000L
            var lastSecond = 20
            approvalCountdown = ValueAnimator.ofFloat(1f, 0f).apply {
                this.duration = duration
                addUpdateListener { animation ->
                    val fraction = animation.animatedValue as Float
                    progressFill.scaleX = fraction
                    val remaining = ((duration * fraction) / 1000f).toInt().coerceAtLeast(0)
                    if (remaining != lastSecond) {
                        lastSecond = remaining
                        countdownLabel.text = "Yanıt bekleniyor · " + remaining + " sn"
                    }
                }
                start()
            }
            approvalTimeout = Runnable {
                resolveApproval(false, "Süre doldu · işlem reddedildi")
            }.also { mainHandler.postDelayed(it, duration) }
        }.onFailure {
            clearApprovalImmediately(notifyPending = false)
            BridgeUiState.update("Onay bildirimi açılamadı: " + (it.message ?: "pencere hatası"))
            onDecision(false)
        }
    }

    private fun resolveApproval(allowed: Boolean, resultText: String) {
        if (approvalResolved) return
        approvalResolved = true
        approvalTimeout?.let(mainHandler::removeCallbacks)
        approvalTimeout = null
        approvalCountdown?.cancel()
        approvalCountdown = null

        val callback = approvalCallback
        approvalCallback = null
        callback?.invoke(allowed)

        val card = approvalView
        if (card == null) {
            botFace.mode = BotFaceView.Mode.IDLE
            return
        }

        val message = card.getChildAt(1) as? TextView
        message?.text = when {
            allowed -> "Tamamdır! Onayını aldım."
            resultText.startsWith("Süre doldu") -> "Yanıt gelmediği için bu işlem durduruldu."
            else -> "Bu işlemi gerçekleştirmeyeceğim."
        }
        (card.getChildAt(3) as? TextView)?.apply {
            text = resultText
            setTextColor(if (allowed) 0xFF9DE7BC.toInt() else 0xFFFFA4A4.toInt())
        }
        val progressTrack = card.getChildAt(4) as? android.widget.FrameLayout
        (progressTrack?.getChildAt(0))?.apply {
            scaleX = if (allowed) 1f else 0f
            background = GradientDrawable().apply {
                setColor(if (allowed) 0xFF9DE7BC.toInt() else 0xFFFFA4A4.toInt())
                cornerRadius = dp(4).toFloat()
            }
        }
        val header = card.getChildAt(0) as? LinearLayout
        (header?.getChildAt(1) as? LinearLayout)?.let { column ->
            (column.getChildAt(0) as? TextView)?.apply {
                text = if (allowed) "ONAY VERİLDİ" else "İŞLEM DURDURULDU"
                setTextColor(if (allowed) 0xFF9DE7BC.toInt() else 0xFFFFA4A4.toInt())
            }
            (column.getChildAt(1) as? TextView)?.text = resultText
        }
        (header?.getChildAt(0) as? ApprovalOrbView)?.setDecision(allowed)

        for (index in 3 until card.childCount) {
            (card.getChildAt(index) as? LinearLayout)?.let { row ->
                for (childIndex in 0 until row.childCount) {
                    row.getChildAt(childIndex).isEnabled = false
                    row.getChildAt(childIndex).alpha = 0.55f
                }
            }
        }

        card.postDelayed({
            if (approvalView === card) {
                card.animate()
                    .alpha(0f)
                    .translationY(-dp(12).toFloat())
                    .setDuration(180L)
                    .setInterpolator(android.view.animation.PathInterpolator(0.4f, 0f, 1f, 1f))
                    .withEndAction {
                        if (approvalView === card) {
                            runCatching { windowManager.removeView(card) }
                            approvalView = null
                            approvalSprings.forEach { it.cancel() }
                            approvalSprings.clear()
                        }
                    }
                    .start()
                botFace.mode = BotFaceView.Mode.IDLE
            }
        }, 420L)
    }

    private fun clearApprovalImmediately(notifyPending: Boolean) {
        approvalTimeout?.let(mainHandler::removeCallbacks)
        approvalTimeout = null
        approvalCountdown?.cancel()
        approvalCountdown = null
        approvalSprings.forEach { it.cancel() }
        approvalSprings.clear()
        approvalView?.let { view ->
            view.animate().cancel()
            runCatching { windowManager.removeView(view) }
        }
        approvalView = null
        val callback = approvalCallback
        approvalCallback = null
        if (notifyPending && !approvalResolved) callback?.invoke(false)
        approvalResolved = true
        botFace.mode = BotFaceView.Mode.IDLE
    }

    private fun dismissApproval() {
        clearApprovalImmediately(notifyPending = true)
    }

    private class ApprovalOrbView(context: android.content.Context) : View(context) {
        private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val corePaint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val featurePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 2.2f * resources.displayMetrics.density
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }
        private var phase = 0f
        private var decision: Boolean? = null
        private val pulse = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 1500L
            repeatCount = ValueAnimator.INFINITE
            addUpdateListener {
                phase = it.animatedValue as Float
                invalidate()
            }
        }

        fun setDecision(allowed: Boolean) {
            decision = allowed
            pulse.cancel()
            invalidate()
        }

        override fun onAttachedToWindow() {
            super.onAttachedToWindow()
            if (decision == null && !pulse.isStarted) pulse.start()
        }

        override fun onDetachedFromWindow() {
            pulse.cancel()
            super.onDetachedFromWindow()
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val density = resources.displayMetrics.density
            val cx = width / 2f
            val cy = height / 2f
            val base = minOf(width, height) * 0.24f

            if (decision == null) {
                for (ring in 0..1) {
                    val wave = (phase + ring * 0.5f) % 1f
                    ringPaint.color = 0xFFA3F0F0.toInt()
                    ringPaint.alpha = ((1f - wave) * 82f).toInt()
                    ringPaint.style = Paint.Style.STROKE
                    ringPaint.strokeWidth = 1.3f * density
                    canvas.drawCircle(cx, cy, base + wave * 9f * density, ringPaint)
                }
            }

            corePaint.color = when (decision) {
                true -> 0xFF9DE7BC.toInt()
                false -> 0xFFFFA4A4.toInt()
                null -> 0xFFA3F0F0.toInt()
            }
            canvas.drawCircle(cx, cy, base, corePaint)

            featurePaint.color = 0xFF0B1214.toInt()
            featurePaint.alpha = 255
            if (decision == true) {
                val path = android.graphics.Path().apply {
                    moveTo(cx - base * 0.42f, cy)
                    lineTo(cx - base * 0.08f, cy + base * 0.32f)
                    lineTo(cx + base * 0.48f, cy - base * 0.34f)
                }
                canvas.drawPath(path, featurePaint)
            } else if (decision == false) {
                canvas.drawLine(cx - base * 0.35f, cy - base * 0.35f, cx + base * 0.35f, cy + base * 0.35f, featurePaint)
                canvas.drawLine(cx + base * 0.35f, cy - base * 0.35f, cx - base * 0.35f, cy + base * 0.35f, featurePaint)
            } else {
                featurePaint.style = Paint.Style.FILL
                canvas.drawCircle(cx - base * 0.32f, cy - base * 0.08f, base * 0.10f, featurePaint)
                canvas.drawCircle(cx + base * 0.32f, cy - base * 0.08f, base * 0.10f, featurePaint)
                featurePaint.style = Paint.Style.STROKE
                canvas.drawArc(
                    android.graphics.RectF(cx - base * 0.32f, cy - base * 0.02f, cx + base * 0.32f, cy + base * 0.42f),
                    20f, 140f, false, featurePaint
                )
            }
        }
    }

    private fun togglePanel() {
        if (expanded) hidePanel() else {
            val p = panelParams ?: return
            refreshPanelInfo()
            val display = service.resources.displayMetrics
            p.x = params.x.coerceIn(dp(8), (display.widthPixels - dp(280)).coerceAtLeast(dp(8)))
            p.y = (params.y + dp(70)).coerceIn(dp(24), (display.heightPixels - dp(440)).coerceAtLeast(dp(24)))
            p.softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE or
                WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN
            expanded = runCatching {
                panel.alpha = 0f
                panel.scaleX = 0.96f
                panel.scaleY = 0.96f
                windowManager.addView(panel, p)
                panel.animate()
                    .alpha(1f)
                    .scaleX(1f)
                    .scaleY(1f)
                    .setDuration(220L)
                    .setInterpolator(AccelerateDecelerateInterpolator())
                    .start()
                true
            }.getOrDefault(false)
        }
    }

    private fun refreshPanelInfo() {
        val connection = panel.findViewWithTag<TextView>("zuno_connection")
        connection?.text = "MCP · " + BridgeUiState.status.value
        val capture = panel.findViewWithTag<TextView>("zuno_capture")
        capture?.text = "Ekran · " + BridgeUiState.captureStatus.value
        val console = panel.findViewWithTag<TextView>("zuno_console")
        console?.text = BridgeUiState.console.value.takeLast(3).joinToString("\n")
    }

    private fun hidePanel() {
        if (!expanded) return
        runCatching { windowManager.removeView(panel) }
        expanded = false
    }

    private fun submitTextCommand(input: EditText) {
        val command = input.text?.toString()?.trim().orEmpty()
        if (command.isBlank()) {
            updatePanelState("Önce bir mesaj yaz")
            return
        }
        val delivered = ZunoAccessibilityService.sendTextCommand(command)
        if (delivered) {
            input.text?.clear()
            val keyboard = service.getSystemService(InputMethodManager::class.java)
            keyboard?.hideSoftInputFromWindow(input.windowToken, 0)
            input.clearFocus()
            updatePanelState("Mesaj gönderildi: " + command.take(54))
        } else {
            updatePanelState("MCP bağlantısı yok · mesaj gönderilemedi")
        }
    }

    private fun startListening() {
        if (service.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            showApproval("Sesli komutlarını dinleyebilmem için mikrofon erişimi gerekiyor.") { allowed ->
                if (allowed) {
                    openMainActivity(MainActivity.ACTION_REQUEST_MICROPHONE)
                    updatePanelState("Android mikrofon izni açılıyor…")
                } else {
                    updatePanelState("Mikrofon erişimi reddedildi")
                }
            }
            updatePanelState("Mikrofon erişimi için onayın bekleniyor")
            return
        }
        if (!SpeechRecognizer.isRecognitionAvailable(service)) {
            updatePanelState("Bu cihazda konuşma tanıma kullanılamıyor")
            return
        }
        stopListening()
        val recognizer = SpeechRecognizer.createSpeechRecognizer(service)
        speechRecognizer = recognizer
        recognizer.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) { listening = true; botFace.mode = BotFaceView.Mode.LISTENING; updatePanelState("Dinliyorum…") }
            override fun onBeginningOfSpeech() { updatePanelState("Seni dinliyorum") }
            override fun onRmsChanged(rmsdB: Float) {}
            override fun onBufferReceived(buffer: ByteArray?) {}
            override fun onEndOfSpeech() {
                botFace.mode = BotFaceView.Mode.THINKING
                updatePanelState("Konuşma işleniyor…")
            }
            override fun onError(error: Int) {
                listening = false
                botFace.mode = BotFaceView.Mode.IDLE
                updatePanelState("Dinleme tamamlanamadı · tekrar dokun")
                releaseRecognizer()
            }
            override fun onResults(results: Bundle?) {
                val transcript = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull().orEmpty()
                listening = false
                botFace.mode = BotFaceView.Mode.IDLE
                if (transcript.isNotBlank()) {
                    BridgeUiState.updateVoice(transcript)
                    val delivered = ZunoAccessibilityService.sendVoiceCommand(transcript)
                    handleLocalCommand(transcript)
                    updatePanelState(
                        if (delivered) "Komut gönderildi: " + transcript.take(60)
                        else "Komut alındı · MCP bağlantısı yok: " + transcript.take(44)
                    )
                } else updatePanelState("Ses anlaşılamadı · tekrar dene")
                releaseRecognizer()
            }
            override fun onPartialResults(partialResults: Bundle?) {
                val partial = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()
                if (!partial.isNullOrBlank()) updatePanelState("Duyuyorum: " + partial.take(52))
            }
            override fun onEvent(eventType: Int, params: Bundle?) {}
        })
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, "tr-TR")
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, "tr-TR")
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
            putExtra(RecognizerIntent.EXTRA_PROMPT, "ZUNO'ya komutunu söyle")
        }
        runCatching { recognizer.startListening(intent) }.onFailure {
            updatePanelState("Mikrofon başlatılamadı")
            releaseRecognizer()
        }
    }

    private fun handleLocalCommand(text: String) {
        val normalized = text.lowercase(Locale("tr", "TR"))
        when {
            listOf("paylaşıma başla", "paylasima basla", "ekranı paylaş", "ekrani paylas").any { normalized.contains(it) } ->
                openMainActivity(MainActivity.ACTION_START_SCREEN_SHARE)
            listOf("paylaşımı durdur", "paylasimi durdur", "ekran paylaşımını kapat").any { normalized.contains(it) } ->
                service.stopService(Intent(service, ScreenCaptureService::class.java))
            else -> Unit // Forwarded to the connected MCP host for the AI client to consume.
        }
    }

    private fun openMainActivity(action: String) {
        val intent = Intent(service, MainActivity::class.java).apply {
            this.action = action
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        }
        service.startActivity(intent)
    }

    private fun updatePanelState(message: String) {
        (panel.tag as? TextView)?.text = message
        BridgeUiState.log("BOT", message)
        panel.findViewWithTag<TextView>("zuno_console")?.text =
            BridgeUiState.console.value.takeLast(3).joinToString("\n")
        botFace.invalidate()
    }

    private fun stopListening() {
        listening = false
        runCatching { speechRecognizer?.stopListening() }
        releaseRecognizer()
        botFace.mode = BotFaceView.Mode.IDLE
        updatePanelState("Hazır · Mikrofon kapalı")
    }

    private fun releaseRecognizer() {
        runCatching { speechRecognizer?.cancel() }
        runCatching { speechRecognizer?.destroy() }
        speechRecognizer = null
    }

    fun destroy() {
        stopListening()
        hidePanel()
        dismissApproval()
        runCatching { windowManager.removeView(botFace) }
    }

    private fun dp(value: Int): Int = (value * service.resources.displayMetrics.density).toInt()

    private class BotFaceView(context: android.content.Context) : View(context) {
        enum class Mode { IDLE, LISTENING, THINKING }
        var mode = Mode.IDLE
            set(value) { field = value; invalidate() }
        private var phase = 0f
        private var animator: ValueAnimator? = null
        private val aura = Paint(3).apply { color = 0x338EF5F5; style = Paint.Style.FILL }
        private val fill = Paint(3).apply { color = 0xFFA3F0F0.toInt() }
        private val eye = Paint(3).apply { color = 0xFF0B1214.toInt() }
        private val ring = Paint(3).apply { style = Paint.Style.STROKE; strokeWidth = 2.5f; color = 0xFF6CE5E5.toInt() }
        private val orbit = Paint(3).apply { color = 0xFFE6FFFF.toInt(); style = Paint.Style.FILL }
        private val mouth = Paint(3).apply {
            style = Paint.Style.STROKE
            strokeWidth = 2.4f
            strokeCap = Paint.Cap.ROUND
            color = 0xFF0B1214.toInt()
        }

        override fun onAttachedToWindow() {
            super.onAttachedToWindow()
            startAnimation()
        }

        override fun onDetachedFromWindow() {
            animator?.cancel()
            animator = null
            super.onDetachedFromWindow()
        }

        private fun startAnimation() {
            if (animator?.isRunning == true) return
            animator = ValueAnimator.ofFloat(0f, 1f).apply {
                duration = 3200L
                repeatCount = ValueAnimator.INFINITE
                repeatMode = ValueAnimator.RESTART
                interpolator = AccelerateDecelerateInterpolator()
                addUpdateListener {
                    phase = it.animatedValue as Float
                    invalidate()
                }
                start()
            }
        }

        override fun onDraw(canvas: Canvas) {
            val cx = width / 2f
            val wave = (kotlin.math.sin(phase * Math.PI * 2.0).toFloat() + 1f) / 2f
            val bob = when (mode) {
                Mode.IDLE -> kotlin.math.sin(phase * Math.PI * 2.0).toFloat() * 1.35f
                Mode.LISTENING -> kotlin.math.sin(phase * Math.PI * 2.0).toFloat() * 2f
                Mode.THINKING -> kotlin.math.sin(phase * Math.PI * 2.0).toFloat() * 0.7f
            }
            val cy = height / 2f + bob
            val baseRadius = width * 0.39f
            val breathe = when (mode) {
                Mode.IDLE -> 1f + wave * 0.025f
                Mode.LISTENING -> 1.045f + wave * 0.04f
                Mode.THINKING -> 1.015f + wave * 0.015f
            }
            val radius = baseRadius * breathe
            val glowRadius = radius * (1.16f + wave * 0.08f)
            aura.alpha = when (mode) {
                Mode.LISTENING -> 88 + (wave * 72).toInt()
                Mode.THINKING -> 68 + (wave * 42).toInt()
                Mode.IDLE -> 42 + (wave * 30).toInt()
            }
            canvas.drawCircle(cx, cy, glowRadius, aura)
            canvas.drawCircle(cx, cy, radius, fill)
            ring.alpha = 145 + (wave * 105).toInt()
            canvas.drawCircle(cx, cy, radius, ring)
            val orbitAngle = phase * Math.PI * 2.0
            val orbitX = cx + kotlin.math.cos(orbitAngle).toFloat() * radius * 1.12f
            val orbitY = cy + kotlin.math.sin(orbitAngle).toFloat() * radius * 1.12f
            canvas.drawCircle(orbitX, orbitY, width * 0.035f, orbit)
            val eyeR = if (mode == Mode.LISTENING) radius * 0.17f else radius * 0.13f
            val leftEyeY = when (mode) {
                Mode.THINKING -> cy - radius * 0.20f
                else -> cy - radius * 0.08f
            }
            val rightEyeY = when (mode) {
                Mode.THINKING -> cy - radius * 0.02f
                else -> cy - radius * 0.08f
            }
            // A quick natural blink during idle keeps the tiny mascot expressive, not noisy.
            val blink = if (mode == Mode.IDLE && phase in 0.22f..0.26f) {
                1f - abs(phase - 0.24f) / 0.02f
            } else 0f
            val eyeHeight = eyeR * (1f - blink * 0.88f).coerceAtLeast(0.12f)
            canvas.drawOval(
                RectF(cx - radius * 0.34f - eyeR, leftEyeY - eyeHeight, cx - radius * 0.34f + eyeR, leftEyeY + eyeHeight),
                eye
            )
            canvas.drawOval(
                RectF(cx + radius * 0.34f - eyeR, rightEyeY - eyeHeight, cx + radius * 0.34f + eyeR, rightEyeY + eyeHeight),
                eye
            )
            if (mode == Mode.LISTENING) {
                val mouthRadius = radius * (0.07f + phase * 0.055f)
                canvas.drawCircle(cx, cy + radius * 0.28f, mouthRadius, eye)
            } else if (mode == Mode.THINKING) {
                val thinkingMouth = RectF(
                    cx - radius * 0.17f, cy + radius * 0.24f,
                    cx + radius * 0.17f, cy + radius * 0.43f
                )
                canvas.drawArc(thinkingMouth, 190f, 160f, false, mouth)
            } else {
                val mouthBounds = android.graphics.RectF(
                    cx - radius * 0.22f, cy + radius * 0.12f,
                    cx + radius * 0.22f, cy + radius * 0.48f
                )
                canvas.drawArc(mouthBounds, 18f, 144f, false, mouth)
            }
        }
    }
}

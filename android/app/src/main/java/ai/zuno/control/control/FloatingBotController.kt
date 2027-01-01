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
import android.graphics.PixelFormat
import android.os.Bundle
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
        val title = TextView(service).apply {
            text = "ZUNO CONTROL"
            setTextColor(0xFFA3F0F0.toInt())
            textSize = 14f
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            letterSpacing = 0.08f
        }
        val subtitle = TextView(service).apply {
            text = "Akıllı telefon asistanın"
            setTextColor(0xFF84A0A0.toInt())
            textSize = 11f
            setPadding(0, dp(3), 0, dp(8))
        }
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
        panel.addView(title)
        panel.addView(subtitle)
        panel.addView(state)
        panel.addView(connection)
        panel.addView(capture)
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
        panel.addView(actionButton("Mikrofona dokun · konuş", 0xFFA3F0F0.toInt()) {
            if (listening) stopListening() else startListening()
        })
        panel.addView(actionButton("Ekran paylaşımını başlat", 0xFF294447.toInt()) {
            openMainActivity(MainActivity.ACTION_START_SCREEN_SHARE)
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
            elevation = dp(1).toFloat()
            setOnClickListener {
                performHapticFeedback(android.view.HapticFeedbackConstants.VIRTUAL_KEY)
                action()
            }
            val margin = LinearLayout.LayoutParams(-1, dp(44))
            margin.topMargin = dp(6)
            layoutParams = margin
        }

    private var approvalView: LinearLayout? = null
    private var approvalParams: WindowManager.LayoutParams? = null

    /** Show an explicit one-action approval card beside the animated ZUNO bot. */
    fun showApproval(label: String, onDecision: (Boolean) -> Unit) {
        runCatching {
            approvalView?.let { runCatching { windowManager.removeView(it) } }
            val card = LinearLayout(service).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(16), dp(14), dp(16), dp(14))
                background = GradientDrawable().apply {
                    setColor(0xF0122023.toInt())
                    cornerRadius = dp(20).toFloat()
                    setStroke(dp(1), 0xFFA3F0F0.toInt())
                }
                alpha = 0f
                scaleX = 0.96f
                scaleY = 0.96f
            }
            val heading = TextView(service).apply {
                text = "ZUNO · ONAY GEREKİYOR"
                setTextColor(0xFFA3F0F0.toInt())
                textSize = 12f
                setTypeface(typeface, android.graphics.Typeface.BOLD)
                letterSpacing = 0.06f
            }
            val message = TextView(service).apply {
                text = label.take(150) + "\n\nBu işlemi yapmama izin veriyor musun?"
                setTextColor(0xFFE6F2F2.toInt())
                textSize = 14f
                setPadding(0, dp(9), 0, dp(12))
            }
            val actions = LinearLayout(service).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER
            }
            val deny = actionButton("Reddet", 0xFF633535.toInt()) {
                dismissApproval()
                onDecision(false)
            }.apply {
                layoutParams = LinearLayout.LayoutParams(0, dp(44), 1f).apply { rightMargin = dp(6) }
            }
            val allow = actionButton("İzin ver", 0xFFA3F0F0.toInt()) {
                dismissApproval()
                onDecision(true)
            }.apply {
                layoutParams = LinearLayout.LayoutParams(0, dp(44), 1f).apply { leftMargin = dp(6) }
            }
            actions.addView(deny)
            actions.addView(allow)
            card.addView(heading)
            card.addView(message)
            card.addView(actions)
            val display = service.resources.displayMetrics
            val p = WindowManager.LayoutParams(
                (display.widthPixels - dp(28)).coerceAtMost(dp(340)),
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
                y = dp(92)
            }
            windowManager.addView(card, p)
            approvalView = card
            approvalParams = p
            card.animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(180L).start()
            botFace.mode = BotFaceView.Mode.THINKING
            botFace.invalidate()
        }.onFailure {
            BridgeUiState.update("Onay bildirimi açılamadı: " + (it.message ?: "overlay hatası"))
            onDecision(false)
        }
    }

    private fun dismissApproval() {
        approvalView?.let { view ->
            runCatching { view.animate().alpha(0f).setDuration(120L).withEndAction {
                runCatching { windowManager.removeView(view) }
            }.start() }
        }
        approvalView = null
        approvalParams = null
        botFace.mode = BotFaceView.Mode.IDLE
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
            openMainActivity(MainActivity.ACTION_REQUEST_MICROPHONE)
            updatePanelState("Mikrofon izni gerekli")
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

package ai.zuno.control.control

import android.Manifest
import android.accessibilityservice.AccessibilityService
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RectF
import android.os.Build
import android.os.Bundle
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import ai.zuno.control.BridgeUiState
import ai.zuno.control.MainActivity
import ai.zuno.control.capture.ScreenCaptureService
import org.json.JSONObject
import java.util.Locale
import kotlin.math.abs

/** Small user-controlled bot overlay hosted by the enabled Accessibility service. */
class FloatingBotController(private val service: AccessibilityService) {
    private val windowManager = service.getSystemService(WindowManager::class.java)
    private val botFace = BotFaceView(service)
    private val panel = LinearLayout(service)
    private val params = WindowManager.LayoutParams(
        dp(62), dp(62),
        WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
        PixelFormat.TRANSLUCENT
    ).apply {
        gravity = Gravity.TOP or Gravity.START
        x = dp(18)
        y = dp(190)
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
        botFace.setOnClickListener { togglePanel() }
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
                    params.x = (startX + dx).coerceAtLeast(0)
                    params.y = (startY + dy).coerceAtLeast(dp(24))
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
        windowManager.addView(botFace, params)
        buildPanel()
    }

    private fun buildPanel() {
        panel.orientation = LinearLayout.VERTICAL
        panel.setPadding(dp(16), dp(14), dp(16), dp(14))
        panel.setBackgroundColor(0xFF142124.toInt())
        val title = TextView(service).apply {
            text = "ZUNO CONTROL"
            setTextColor(0xFFA3F0F0.toInt())
            textSize = 13f
        }
        val state = TextView(service).apply {
            text = "Hazır · Mikrofon kapalı"
            setTextColor(0xFFE6F2F2.toInt())
            textSize = 14f
            setPadding(0, dp(8), 0, dp(10))
        }
        panel.addView(title)
        panel.addView(state)
        panel.addView(actionButton("Mikrofona dokun · konuş", 0xFFA3F0F0.toInt()) {
            if (listening) stopListening() else startListening()
        })
        panel.addView(actionButton("Ekran paylaşımını başlat", 0xFF294447.toInt()) {
            openMainActivity(MainActivity.ACTION_START_SCREEN_SHARE)
        })
        panel.addView(actionButton("Ekran paylaşımını durdur", 0xFF294447.toInt()) {
            service.stopService(Intent(service, ScreenCaptureService::class.java))
        })
        panel.addView(actionButton("Acil durdurma", 0xFF633535.toInt()) {
            stopListening()
            service.stopService(Intent(service, ScreenCaptureService::class.java))
            ZunoAccessibilityService.disconnectFromActivity()
            state.text = "Her şey durduruldu"
        })
        panel.addView(actionButton("Küçült", 0xFF1B2C2E.toInt()) { hidePanel() })
        panelParams = WindowManager.LayoutParams(
            dp(264), WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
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
            setBackgroundColor(background)
            textSize = 12f
            isAllCaps = false
            setOnClickListener { action() }
            val margin = LinearLayout.LayoutParams(-1, dp(44))
            margin.topMargin = dp(6)
            layoutParams = margin
        }

    private fun togglePanel() {
        if (expanded) hidePanel() else {
            val p = panelParams ?: return
            p.x = params.x.coerceAtMost(dp(100))
            p.y = (params.y + dp(70)).coerceAtMost(dp(600))
            runCatching { windowManager.addView(panel, p) }
            expanded = true
        }
    }

    private fun hidePanel() {
        if (!expanded) return
        runCatching { windowManager.removeView(panel) }
        expanded = false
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
            override fun onEndOfSpeech() { updatePanelState("Konuşma işlendi") }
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
                    ZunoAccessibilityService.sendVoiceCommand(transcript)
                    handleLocalCommand(transcript)
                    updatePanelState("Komut: " + transcript.take(72))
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
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, Locale("tr", "TR"))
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
        runCatching { windowManager.removeView(botFace) }
    }

    private fun dp(value: Int): Int = (value * service.resources.displayMetrics.density).toInt()

    private class BotFaceView(context: android.content.Context) : View(context) {
        enum class Mode { IDLE, LISTENING }
        var mode = Mode.IDLE
            set(value) { field = value; invalidate() }
        private val fill = Paint(3).apply { color = 0xFFA3F0F0.toInt() }
        private val eye = Paint(3).apply { color = 0xFF0B1214.toInt() }
        private val ring = Paint(3).apply { style = Paint.Style.STROKE; strokeWidth = 3f; color = 0xFF315456.toInt() }
        override fun onDraw(canvas: Canvas) {
            val cx = width / 2f
            val cy = height / 2f
            val radius = width * 0.43f
            canvas.drawCircle(cx, cy, radius, fill)
            canvas.drawCircle(cx, cy, radius, ring)
            val eyeY = cy - radius * 0.08f
            val eyeR = if (mode == Mode.LISTENING) radius * 0.17f else radius * 0.13f
            canvas.drawCircle(cx - radius * 0.34f, eyeY, eyeR, eye)
            canvas.drawCircle(cx + radius * 0.34f, eyeY, eyeR, eye)
        }
    }
}

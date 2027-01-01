package ai.zuno.control

import android.Manifest
import android.app.Activity
import android.content.ComponentName
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.TextUtils
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.background
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import java.net.HttpURLConnection
import java.net.URL
import ai.zuno.control.capture.ScreenCaptureService
import ai.zuno.control.control.ZunoAccessibilityService

private val ZunoBackground = Color(0xFF0B1214)
private val ZunoSurface = Color(0xFF142124)
private val ZunoLine = Color(0xFF1B2C2E)
private val ZunoText = Color(0xFFE6F2F2)
private val ZunoMuted = Color(0xFF84A0A0)
private val ZunoAccent = Color(0xFFA3F0F0)

private const val DEFAULT_SERVER_BASE_URL = "https://zuno-control-ai-mcp-4txl.onrender.com"

class MainActivity : ComponentActivity() {
    private val microphonePermission = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        BridgeUiState.updateVoice(if (granted) "Mikrofon izni verildi · bota dokunup konuş" else "Mikrofon izni verilmedi")
    }

    private val screenCapturePermission = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val data = result.data
        if (result.resultCode == Activity.RESULT_OK && data != null) {
            val serviceIntent = Intent(this, ScreenCaptureService::class.java).apply {
                putExtra(ScreenCaptureService.EXTRA_RESULT_CODE, result.resultCode)
                putExtra(ScreenCaptureService.EXTRA_RESULT_DATA, data)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                startForegroundService(serviceIntent)
            } else {
                startService(serviceIntent)
            }
        } else {
            BridgeUiState.updateCapture("Ekran paylaşımı izni verilmedi")
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent { ZunoControlScreen() }
        handleBotIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleBotIntent(intent)
    }

    private fun handleBotIntent(intent: Intent?) {
        when (intent?.action) {
            ACTION_START_SCREEN_SHARE -> launchScreenCapturePrompt()
            ACTION_REQUEST_MICROPHONE -> microphonePermission.launch(Manifest.permission.RECORD_AUDIO)
        }
    }

    fun requestScreenCapture() {
        // MediaProjection consent is the required prompt. Notification permission is optional.
        launchScreenCapturePrompt()
    }

    fun requestMicrophonePermission() {
        microphonePermission.launch(Manifest.permission.RECORD_AUDIO)
    }

    fun openNotificationSettings() {
        val intent = Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).apply {
            putExtra(Settings.EXTRA_APP_PACKAGE, packageName)
        }
        startActivity(intent)
    }

    private fun launchScreenCapturePrompt() {
        val manager = getSystemService(MediaProjectionManager::class.java)
        screenCapturePermission.launch(manager.createScreenCaptureIntent())
    }

    fun stopScreenCapture() {
        stopService(Intent(this, ScreenCaptureService::class.java))
    }

    companion object {
        const val ACTION_START_SCREEN_SHARE = "ai.zuno.control.action.START_SCREEN_SHARE"
        const val ACTION_REQUEST_MICROPHONE = "ai.zuno.control.action.REQUEST_MICROPHONE"
    }
}

@Composable
private fun ZunoControlScreen() {
    val context = LocalContext.current
    val activity = context as? MainActivity
    val lifecycleOwner = LocalLifecycleOwner.current
    val connectionStatus by BridgeUiState.status.collectAsState()
    val captureStatus by BridgeUiState.captureStatus.collectAsState()
    val consoleLines by BridgeUiState.console.collectAsState()
    val captureActive = captureStatus.startsWith("Ekran paylaşımı açık") ||
        captureStatus == "Paylaşılan uygulama görünmüyor"

    var serverBaseUrl by remember { mutableStateOf(loadSecureSetting(context, "server_url").ifBlank { DEFAULT_SERVER_BASE_URL }) }
    var serverHealthStatus by remember { mutableStateOf("Sunucu henüz kontrol edilmedi") }
    var checkingServer by remember { mutableStateOf(false) }
    val deviceUrl = buildDeviceEndpoint(serverBaseUrl)
    val mcpUrl = buildMcpEndpoint(serverBaseUrl)
    var deviceToken by remember { mutableStateOf(loadSecureSetting(context, "device_token")) }
    var claudeToken by remember { mutableStateOf(loadSecureSetting(context, "claude_token")) }
    var accessEnabled by remember { mutableStateOf(isAccessibilityEnabled(context)) }
    var notificationEnabled by remember { mutableStateOf(isNotificationPermissionGranted(context)) }
    var feedback by remember { mutableStateOf("") }

    LaunchedEffect(serverBaseUrl) {
        checkingServer = true
        checkZunoServer(serverBaseUrl) { result ->
            serverHealthStatus = result
            checkingServer = false
        }
    }

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                accessEnabled = isAccessibilityEnabled(context)
                notificationEnabled = isNotificationPermissionGranted(context)
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    MaterialTheme(
        colorScheme = darkColorScheme(
            primary = ZunoAccent,
            onPrimary = ZunoBackground,
            background = ZunoBackground,
            onBackground = ZunoText,
            surface = ZunoSurface,
            onSurface = ZunoText,
            secondary = ZunoMuted,
            outline = ZunoLine
        )
    ) {
        Surface(Modifier.fillMaxSize(), color = ZunoBackground) {
            Column(
                Modifier
                    .fillMaxSize()
                    .safeDrawingPadding()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 18.dp, vertical = 16.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(14.dp)
            ) {
                Column(
                    Modifier.widthIn(max = 560.dp).fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(14.dp)
                ) {
                    Row(
                        Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(11.dp)) {
                            Surface(
                                color = Color(0xFF173638),
                                shape = RoundedCornerShape(17.dp),
                                border = BorderStroke(1.dp, Color(0xFF315456)),
                                modifier = Modifier.size(48.dp)
                            ) {
                                Box(contentAlignment = Alignment.Center) {
                                    ZunoBotOrb(Modifier.size(39.dp))
                                }
                            }
                            Column(verticalArrangement = Arrangement.spacedBy(1.dp)) {
                                Text("ZUNO", color = ZunoAccent, style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.Bold, letterSpacing = 2.sp)
                                Text("CONTROL AI", color = ZunoText, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                            }
                        }
                        Surface(
                            color = if (connectionStatus.contains("bağlı", ignoreCase = true)) Color(0xFF173B37) else Color(0xFF172326),
                            shape = RoundedCornerShape(50),
                            border = BorderStroke(1.dp, if (connectionStatus.contains("bağlı", ignoreCase = true)) Color(0xFF356D61) else ZunoLine)
                        ) {
                            Row(
                                Modifier.padding(horizontal = 11.dp, vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                Box(Modifier.size(7.dp).background(
                                    if (connectionStatus.contains("bağlı", ignoreCase = true)) Color(0xFF9DE7BC) else Color(0xFF789191),
                                    RoundedCornerShape(50)
                                ))
                                Text(
                                    if (connectionStatus.contains("bağlı", ignoreCase = true)) "Çevrimiçi" else "Beklemede",
                                    color = if (connectionStatus.contains("bağlı", ignoreCase = true)) Color(0xFF9DE7BC) else ZunoMuted,
                                    style = MaterialTheme.typography.labelSmall,
                                    fontWeight = FontWeight.SemiBold
                                )
                            }
                        }
                    }

                    Surface(
                        color = Color(0xFF112023),
                        shape = RoundedCornerShape(27.dp),
                        border = BorderStroke(1.dp, Color(0xFF294547))
                    ) {
                        Column(
                            Modifier.fillMaxWidth().padding(18.dp),
                            verticalArrangement = Arrangement.spacedBy(15.dp)
                        ) {
                            Row(
                                Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(14.dp)
                            ) {
                                ZunoBotOrb(Modifier.size(88.dp))
                                Column(
                                    Modifier.weight(1f),
                                    verticalArrangement = Arrangement.spacedBy(5.dp)
                                ) {
                                    Text("KİŞİSEL AI ASİSTANIN", color = ZunoAccent, style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.Bold, letterSpacing = 1.25.sp)
                                    Text("Merhaba, ben ZUNO.", color = ZunoText, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
                                    Text(
                                        if (connectionStatus.contains("bağlı", ignoreCase = true)) "Telefonunla bağlantım hazır. Ne yapmamı istersin?"
                                        else "Telefonunla bağlantı kurmaya hazırım.",
                                        color = ZunoMuted,
                                        style = MaterialTheme.typography.bodySmall
                                    )
                                }
                            }
                            HorizontalDivider(color = Color(0xFF294547))
                            Row(
                                Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(9.dp)
                            ) {
                                StatusMetric(
                                    title = "MCP BAĞLANTISI",
                                    value = if (connectionStatus.contains("bağlı", ignoreCase = true)) "Bağlı" else "Bekleniyor",
                                    active = connectionStatus.contains("bağlı", ignoreCase = true),
                                    modifier = Modifier.weight(1f)
                                )
                                StatusMetric(
                                    title = "CANLI EKRAN",
                                    value = if (captureActive) "Paylaşılıyor" else "Kapalı",
                                    active = captureActive,
                                    modifier = Modifier.weight(1f)
                                )
                            }
                        }
                    }

                    Surface(
                        color = Color(0xFF101B1E),
                        shape = RoundedCornerShape(23.dp),
                        border = BorderStroke(1.dp, ZunoLine)
                    ) {
                        Column(
                            Modifier.fillMaxWidth().padding(15.dp),
                            verticalArrangement = Arrangement.spacedBy(11.dp)
                        ) {
                            Row(
                                Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                                    Text("İŞLEM AKIŞI", color = ZunoAccent, style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.Bold, letterSpacing = 1.sp)
                                    Text("ZUNO'nun canlı sistem günlüğü", color = ZunoMuted, style = MaterialTheme.typography.labelSmall)
                                }
                                Surface(color = Color(0xFF183B35), shape = RoundedCornerShape(50)) {
                                    Row(
                                        Modifier.padding(horizontal = 9.dp, vertical = 6.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(5.dp)
                                    ) {
                                        Box(Modifier.size(6.dp).background(Color(0xFF9DE7BC), RoundedCornerShape(50)))
                                        Text("CANLI", color = Color(0xFF9DE7BC), style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.Bold)
                                    }
                                }
                            }
                            Column(
                                Modifier.fillMaxWidth()
                                    .heightIn(min = 76.dp, max = 148.dp)
                                    .background(Color(0xFF081113), RoundedCornerShape(15.dp))
                                    .padding(12.dp),
                                verticalArrangement = Arrangement.spacedBy(7.dp)
                            ) {
                                if (consoleLines.isEmpty()) {
                                    Text("> Sistem günlüğü hazır.", color = ZunoMuted, style = MaterialTheme.typography.labelSmall)
                                } else {
                                    consoleLines.takeLast(5).forEach { line ->
                                        Text(
                                            line,
                                            color = when {
                                                line.contains("HATA", true) || line.contains("ERROR", true) -> Color(0xFFFFA0A0)
                                                line.contains("BAŞARILI", true) || line.contains("SUCCESS", true) -> Color(0xFF9DE7BC)
                                                else -> Color(0xFFBED1D1)
                                            },
                                            style = MaterialTheme.typography.labelSmall,
                                            maxLines = 2
                                        )
                                    }
                                }
                            }
                        }
                    }

                    SectionHeading("Cihaz bağlantısı", "Telefonu MCP sunucusuna eşleştir.")
                    Surface(
                        color = ZunoSurface,
                        shape = RoundedCornerShape(22.dp),
                        border = BorderStroke(1.dp, ZunoLine)
                    ) {
                        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text("01", color = ZunoAccent, fontWeight = FontWeight.Bold)
                                Spacer(Modifier.width(10.dp))
                                Column(Modifier.weight(1f)) {
                                    Text("Erişilebilirlik izni", color = ZunoText, fontWeight = FontWeight.SemiBold)
                                    Text(
                                        if (accessEnabled) "Etkin · ZUNO ekrandaki öğelere erişebilir" else "Gerekli · Android ayarlarından etkinleştir",
                                        color = if (accessEnabled) ZunoAccent else ZunoMuted,
                                        style = MaterialTheme.typography.bodySmall
                                    )
                                }
                                OutlinedButton(
                                    onClick = { context.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) },
                                    border = BorderStroke(1.dp, ZunoLine),
                                    shape = RoundedCornerShape(12.dp)
                                ) { Text(if (accessEnabled) "Ayarlar" else "Aç") }
                            }
                            if (!accessEnabled) {
                                Text(
                                    "Bu izin ekranı okuma ve dokunma özellikleri için gereklidir. Servisi yalnızca Android'in kendi ayar ekranından sen etkinleştirirsin.",
                                    color = ZunoMuted,
                                    style = MaterialTheme.typography.bodySmall
                                )
                                TextButton(
                                    onClick = {
                                        val appInfo = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                                            data = Uri.parse("package:${context.packageName}")
                                        }
                                        context.startActivity(appInfo)
                                    }
                                ) { Text("Uygulama bilgisi / kısıtlanmış ayarlar") }
                            }

                            HorizontalDivider(color = ZunoLine)

                            Text("02 · Sunucu adresi", color = ZunoText, fontWeight = FontWeight.SemiBold)
                            OutlinedTextField(
                                value = serverBaseUrl,
                                onValueChange = { serverBaseUrl = it; saveSecureSetting(context, "server_url", it) },
                                modifier = Modifier.fillMaxWidth(),
                                singleLine = true,
                                label = { Text("Tek sunucu adresi") },
                                placeholder = { Text("https://sunucu-adin.onrender.com") }
                            )
                            Text("Sunucu adresi hazır. Normal kullanımda bu alanı değiştirmen gerekmez.", color = ZunoMuted, style = MaterialTheme.typography.bodySmall)
                            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                                Text(serverHealthStatus, color = if (serverHealthStatus.startsWith("Sunucu çalışıyor")) ZunoAccent else ZunoMuted, style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
                                TextButton(
                                    enabled = !checkingServer,
                                    onClick = {
                                        checkingServer = true
                                        checkZunoServer(serverBaseUrl) { result ->
                                            serverHealthStatus = result
                                            checkingServer = false
                                        }
                                    }
                                ) { Text(if (checkingServer) "Kontrol…" else "Sunucuyu kontrol et") }
                            }
                            OutlinedTextField(
                                value = deviceUrl,
                                onValueChange = {},
                                readOnly = true,
                                modifier = Modifier.fillMaxWidth(),
                                singleLine = true,
                                label = { Text("Telefon · WebSocket") },
                                trailingIcon = {
                                    TextButton(
                                        enabled = deviceUrl.isNotBlank(),
                                        onClick = { copyToClipboard(context, "ZUNO device URL", deviceUrl) }
                                    ) { Text("Kopyala") }
                                }
                            )
                            Text(
                                "Cihaz anahtarı yalnızca ilk eşleştirmede gerekir. Anahtarı Render panelindeki Environment bölümünde MCP_BRIDGE_TOKEN satırından kopyala.",
                                color = ZunoMuted,
                                style = MaterialTheme.typography.bodySmall
                            )
                            TextButton(
                                onClick = {
                                    context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://dashboard.render.com/web/srv-dcqvkm6c6qcc73ftrvig/env")))
                                }
                            ) { Text("Cihaz anahtarını aç · Render") }
                            OutlinedTextField(
                                value = deviceToken,
                                onValueChange = { deviceToken = it; saveSecureSetting(context, "device_token", it) },
                                modifier = Modifier.fillMaxWidth(),
                                singleLine = true,
                                visualTransformation = PasswordVisualTransformation(),
                                label = { Text("MCP_BRIDGE_TOKEN") },
                                trailingIcon = {
                                    TextButton(
                                        enabled = deviceToken.isNotBlank(),
                                        onClick = { copyToClipboard(context, "ZUNO device token", deviceToken) }
                                    ) { Text("Kopyala") }
                                }
                            )
                            Button(
                                onClick = {
                                    feedback = when {
                                        !accessEnabled -> "Önce Android erişilebilirlik iznini etkinleştir."
                                        !isSafeBridgeUrl(deviceUrl.trim()) ->
                                            "Geçerli WSS adresi veya özel ağdaki WS /device adresi gir."
                                        deviceToken.length < 32 -> "Cihaz anahtarı en az 32 karakter olmalı."
                                        else -> {
                                            ZunoAccessibilityService.connectFromActivity(context, deviceUrl.trim(), deviceToken)
                                            "Bağlantı isteği gönderildi."
                                        }
                                    }
                                },
                                modifier = Modifier.fillMaxWidth(),
                                colors = ButtonDefaults.buttonColors(containerColor = ZunoAccent, contentColor = ZunoBackground),
                                shape = RoundedCornerShape(14.dp)
                            ) { Text("Cihazı bağla", fontWeight = FontWeight.SemiBold) }
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text("Durum", color = ZunoMuted, style = MaterialTheme.typography.bodySmall)
                                Spacer(Modifier.width(8.dp))
                                Text(connectionStatus, color = ZunoText, style = MaterialTheme.typography.bodySmall)
                            }
                            if (feedback.isNotBlank()) {
                                Text(feedback, color = ZunoAccent, style = MaterialTheme.typography.bodySmall)
                            }
                            OutlinedButton(
                                onClick = {
                                    ZunoAccessibilityService.disconnectFromActivity()
                                    feedback = "Cihaz bağlantısı kapatıldı."
                                },
                                modifier = Modifier.fillMaxWidth(),
                                border = BorderStroke(1.dp, ZunoLine),
                                shape = RoundedCornerShape(14.dp)
                            ) { Text("Bağlantıyı kes") }
                        }
                    }

                    SectionHeading("AI bağlantıları", "Her istemci için kendi kurulum bilgileri.")
                    Surface(
                        color = ZunoSurface,
                        shape = RoundedCornerShape(22.dp),
                        border = BorderStroke(1.dp, ZunoLine)
                    ) {
                        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            Text("MCP Server", color = ZunoText, fontWeight = FontWeight.SemiBold)
                            Text(
                                when {
                                    mcpUrl.isBlank() -> "Önce yukarıya sunucu adresini gir. MCP linki burada otomatik oluşur."
                                    mcpUrl.startsWith("https://") -> "Genel HTTPS adresi: Claude remote connector için kullanılabilir. ChatGPT için ayrıca OAuth desteği gerekir."
                                    else -> "Yerel HTTP adresi yalnızca aynı bilgisayardaki veya LAN'daki istemciler içindir. Buluttaki Claude ve ChatGPT bu adrese erişemez."
                                },
                                color = ZunoMuted,
                                style = MaterialTheme.typography.bodySmall
                            )
                            OutlinedTextField(
                                value = mcpUrl,
                                onValueChange = {},
                                readOnly = true,
                                modifier = Modifier.fillMaxWidth(),
                                singleLine = true,
                                label = { Text("AI istemcisi · MCP") },
                                trailingIcon = {
                                    TextButton(
                                        enabled = mcpUrl.isNotBlank(),
                                        onClick = { copyToClipboard(context, "ZUNO MCP URL", mcpUrl) }
                                    ) { Text("Kopyala") }
                                }
                            )
                            ClientConnectionGuide(
                                mcpUrl = mcpUrl,
                                claudeToken = claudeToken,
                                onClaudeTokenChange = { claudeToken = it; saveSecureSetting(context, "claude_token", it) }
                            )
                        }
                    }

                    SectionHeading("Ekran paylaşımı", "Görüntü okuma için Android onayı gerekir.")
                    Surface(
                        color = ZunoSurface,
                        shape = RoundedCornerShape(22.dp),
                        border = BorderStroke(1.dp, ZunoLine)
                    ) {
                        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            Text(
                                captureStatus,
                                color = if (captureActive) ZunoAccent else ZunoMuted,
                                style = MaterialTheme.typography.bodyMedium
                            )
                            Button(
                                onClick = { activity?.requestScreenCapture() },
                                enabled = !captureActive,
                                modifier = Modifier.fillMaxWidth(),
                                colors = ButtonDefaults.buttonColors(containerColor = ZunoAccent, contentColor = ZunoBackground),
                                shape = RoundedCornerShape(14.dp)
                            ) { Text(if (captureActive) "Ekran paylaşımı açık" else "Ekran paylaşımını başlat") }
                            OutlinedButton(
                                onClick = { activity?.stopScreenCapture() },
                                enabled = captureActive,
                                modifier = Modifier.fillMaxWidth(),
                                border = BorderStroke(1.dp, ZunoLine),
                                shape = RoundedCornerShape(14.dp)
                            ) { Text("Ekran paylaşımını durdur") }
                            if (Build.VERSION.SDK_INT >= 33 && !notificationEnabled) {
                                TextButton(onClick = { activity?.openNotificationSettings() }) {
                                    Text("Bildirim iznini aç (isteğe bağlı)")
                                }
                            }
                        }
                    }

                    OutlinedButton(
                        onClick = {
                            ZunoAccessibilityService.disconnectFromActivity()
                            activity?.stopScreenCapture()
                            feedback = "Acil durdurma: bağlantı ve ekran paylaşımı kapatıldı."
                        },
                        modifier = Modifier.fillMaxWidth(),
                        border = BorderStroke(1.dp, Color(0xFF754545)),
                        shape = RoundedCornerShape(14.dp),
                        colors = ButtonDefaults.outlinedButtonColors(contentColor = Color(0xFFFFA0A0))
                    ) { Text("Acil durdurma") }

                    Text(
                        "Mikrofon yalnızca yüzen bottaki mikrofon düğmesine dokunduğunda açılır. Ekran paylaşımı da her oturumda Android onayı ister.",
                        color = ZunoMuted,
                        style = MaterialTheme.typography.labelSmall
                    )
                }
            }
        }
    }
}

@Composable
private fun ZunoBotOrb(modifier: Modifier = Modifier) {
    val motion = rememberInfiniteTransition(label = "zuno-orb")
    val pulse by motion.animateFloat(
        initialValue = 0.96f,
        targetValue = 1.035f,
        animationSpec = infiniteRepeatable(
            animation = tween(1850, easing = FastOutSlowInEasing),
            repeatMode = RepeatMode.Reverse
        ),
        label = "zuno-orb-pulse"
    )

    Canvas(modifier) {
        val cx = size.width / 2f
        val cy = size.height / 2f
        val radius = minOf(size.width, size.height) * 0.36f
        drawCircle(Color(0xFF1B4143), radius = radius * 1.38f)
        drawCircle(Color(0xFF2B6666), radius = radius * pulse * 1.12f)
        drawCircle(Color(0xFFA3F0F0), radius = radius * pulse)
        drawCircle(
            Color(0xFF0B1214),
            radius = radius * 0.105f,
            center = Offset(cx - radius * 0.31f, cy - radius * 0.08f)
        )
        drawCircle(
            Color(0xFF0B1214),
            radius = radius * 0.105f,
            center = Offset(cx + radius * 0.31f, cy - radius * 0.08f)
        )
        drawArc(
            color = Color(0xFF0B1214),
            startAngle = 18f,
            sweepAngle = 144f,
            useCenter = false,
            topLeft = Offset(cx - radius * 0.22f, cy + radius * 0.02f),
            size = Size(radius * 0.44f, radius * 0.35f),
            style = Stroke(width = radius * 0.055f, cap = StrokeCap.Round)
        )
        drawCircle(
            Color(0xFFE6FFFF),
            radius = radius * 0.055f,
            center = Offset(cx + radius * 0.96f, cy - radius * 0.72f)
        )
    }
}

@Composable
private fun StatusMetric(
    title: String,
    value: String,
    active: Boolean,
    modifier: Modifier = Modifier
) {
    Surface(
        modifier = modifier,
        color = Color(0xFF0C1719),
        shape = RoundedCornerShape(15.dp),
        border = BorderStroke(1.dp, Color(0xFF263F41))
    ) {
        Column(
            Modifier.padding(horizontal = 11.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            Text(title, color = ZunoMuted, style = MaterialTheme.typography.labelSmall, maxLines = 1)
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Box(
                    Modifier.size(7.dp).background(
                        if (active) Color(0xFF9DE7BC) else Color(0xFF708989),
                        RoundedCornerShape(50)
                    )
                )
                Text(
                    value,
                    color = if (active) Color(0xFF9DE7BC) else ZunoText,
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1
                )
            }
        }
    }
}

@Composable
private fun SectionHeading(title: String, subtitle: String) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(11.dp)
    ) {
        Box(
            Modifier
                .width(3.dp)
                .height(34.dp)
                .background(ZunoAccent, RoundedCornerShape(50))
        )
        Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Text(
                title,
                color = ZunoText,
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold
            )
            Text(subtitle, color = ZunoMuted, style = MaterialTheme.typography.bodySmall)
        }
    }
}

private fun copyToClipboard(context: Context, label: String, value: String) {
    if (value.isBlank()) return
    val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
    clipboard.setPrimaryClip(ClipData.newPlainText(label, value))
    Toast.makeText(context, "Kopyalandı", Toast.LENGTH_SHORT).show()
}

private fun isAccessibilityEnabled(context: Context): Boolean {
    val expected = ComponentName(context, ZunoAccessibilityService::class.java).flattenToString()
    val enabled = Settings.Secure.getString(
        context.contentResolver,
        Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
    ) ?: return false

    return TextUtils.SimpleStringSplitter(':').run {
        setString(enabled)
        any { it.equals(expected, ignoreCase = true) }
    }
}

private fun isNotificationPermissionGranted(context: Context): Boolean {
    return Build.VERSION.SDK_INT < 33 ||
        context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
}



private fun secureSettings(context: Context) = runCatching {
    val masterKey = MasterKey.Builder(context)
        .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
        .build()
    EncryptedSharedPreferences.create(
        context,
        "zuno_secure_settings",
        masterKey,
        EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
        EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
    )
}.getOrNull()

private fun loadSecureSetting(context: Context, key: String): String {
    return secureSettings(context)?.getString(key, "").orEmpty()
}

private fun saveSecureSetting(context: Context, key: String, value: String) {
    secureSettings(context)?.edit()?.putString(key, value)?.apply()
}

private fun checkZunoServer(baseUrl: String, onResult: (String) -> Unit) {
    Thread {
        val result = runCatching {
            val base = parseServerBaseUrl(baseUrl) ?: error("Sunucu adresi geçersiz")
            val url = URL(base.buildUpon().appendPath("health").build().toString())
            val connection = (url.openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 8000
                readTimeout = 8000
                setRequestProperty("Accept", "application/json")
            }
            try {
                if (connection.responseCode == 200) "Sunucu çalışıyor · bağlantı hazır"
                else "Sunucu yanıtı: HTTP ${connection.responseCode}"
            } finally {
                connection.disconnect()
            }
        }.getOrElse { "Sunucuya ulaşılamadı · interneti ve adresi kontrol et" }
        Handler(Looper.getMainLooper()).post { onResult(result) }
    }.start()
}

private fun buildDeviceEndpoint(value: String): String {
    val base = parseServerBaseUrl(value) ?: return ""
    return base.buildUpon()
        .scheme(if (base.scheme.equals("https", ignoreCase = true)) "wss" else "ws")
        .path("/device")
        .build()
        .toString()
}

private fun buildMcpEndpoint(value: String): String {
    val base = parseServerBaseUrl(value) ?: return ""
    return base.buildUpon()
        .path("/mcp")
        .build()
        .toString()
}

private fun parseServerBaseUrl(value: String): Uri? {
    val uri = runCatching { Uri.parse(value.trim()) }.getOrNull() ?: return null
    val scheme = uri.scheme?.lowercase() ?: return null
    val host = uri.host?.lowercase()?.trim('[', ']') ?: return null
    if (scheme !in setOf("http", "https")) return null
    if (uri.userInfo != null || uri.query != null || uri.fragment != null) return null
    if (!uri.encodedPath.isNullOrEmpty() && uri.encodedPath != "/") return null

    if (scheme == "http") {
        val candidate = uri.buildUpon().scheme("ws").path("/device").build().toString()
        if (!isSafeBridgeUrl(candidate)) return null
    }
    if (host == "localhost" && scheme != "http") return null
    return uri
}

private fun isSafeBridgeUrl(value: String): Boolean {
    val uri = try {
        Uri.parse(value)
    } catch (_: Exception) {
        return false
    }
    val scheme = uri.scheme?.lowercase() ?: return false
    val host = uri.host?.lowercase()?.trim('[', ']') ?: return false
    if (uri.encodedPath != "/device" || uri.userInfo != null || uri.query != null) return false

    if (scheme == "wss") return true
    if (scheme != "ws") return false

    if (host == "localhost" || host.endsWith(".local")) return true

    val octets = host.split(".")
    if (octets.size != 4) return false
    val ip = octets.mapNotNull { it.toIntOrNull() }
    if (ip.size != 4 || ip.any { it !in 0..255 }) return false

    return ip[0] == 10 ||
        ip[0] == 127 ||
        (ip[0] == 172 && ip[1] in 16..31) ||
        (ip[0] == 192 && ip[1] == 168
    )
}


@Composable
private fun ClientConnectionGuide(
    mcpUrl: String,
    claudeToken: String,
    onClaudeTokenChange: (String) -> Unit
) {
    val context = LocalContext.current
    var selected by remember { mutableStateOf("claude") }

    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        FilterChip(
            selected = selected == "claude",
            onClick = { selected = "claude" },
            label = { Text("Claude") }
        )
        FilterChip(
            selected = selected == "chatgpt",
            onClick = { selected = "chatgpt" },
            label = { Text("ChatGPT") }
        )
    }

    if (selected == "claude") {
        Text("Claude · uzak MCP bağlantısı", color = ZunoAccent, fontWeight = FontWeight.SemiBold)
        Text(
            "Kolay kurulum: önce MCP adresini kopyala. Claude'da Settings → Connectors → Add custom connector bölümüne yapıştır. Kimlik doğrulamada API key / Bearer seç.",
            color = ZunoMuted,
            style = MaterialTheme.typography.bodySmall
        )
        OutlinedTextField(
            value = mcpUrl,
            onValueChange = {},
            readOnly = true,
            modifier = Modifier.fillMaxWidth(),
            singleLine = true,
            label = { Text("Claude MCP adresi") },
            trailingIcon = {
                TextButton(onClick = {
                    copyToClipboard(context, "ZUNO Claude MCP URL", mcpUrl)
                }) { Text("Kopyala") }
            }
        )
        TextButton(onClick = {
            context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://dashboard.render.com/web/srv-dcqvkm6c6qcc73ftrvig/env")))
        }) { Text("Claude anahtarını aç · Render") }
        OutlinedTextField(
            value = claudeToken,
            onValueChange = onClaudeTokenChange,
            modifier = Modifier.fillMaxWidth(),
            singleLine = true,
            visualTransformation = PasswordVisualTransformation(),
            label = { Text("Claude API anahtarı") },
            placeholder = { Text("MCP_CLAUDE_TOKEN") },
            trailingIcon = {
                TextButton(
                    enabled = claudeToken.isNotBlank(),
                    onClick = { copyToClipboard(context, "ZUNO Claude MCP token", claudeToken) }
                ) { Text("Kopyala") }
            }
        )
        Text(
            "Render'daki MCP_CLAUDE_TOKEN değerini Claude'un API key alanına Bearer olarak gir. Bu anahtar telefon eşleştirme anahtarı değildir. Sunucu adresi ve anahtar birbirinden ayrıdır.",
            color = ZunoMuted,
            style = MaterialTheme.typography.bodySmall
        )
        Text(
            "Claude Desktop, web ve mobilde uzak connector kullanabilir. Sunucunun genel internetten HTTPS üzerinden erişilebilir olması gerekir.",
            color = ZunoMuted,
            style = MaterialTheme.typography.bodySmall
        )
        TextButton(onClick = {
            context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://claude.ai/settings/connectors")))
        }) { Text("Claude bağlantı ayarlarını aç") }
    } else {
        Text("ChatGPT · bağlantı gereksinimleri", color = ZunoAccent, fontWeight = FontWeight.SemiBold)
        Text(
            "ChatGPT'nin özel MCP bağlantıları şu an Business ve Enterprise/Edu çalışma alanlarında web üzerinden kullanılabiliyor. Kişisel Free hesapta bu bağlantı menüsü bulunmayabilir.",
            color = ZunoMuted,
            style = MaterialTheme.typography.bodySmall
        )
        Text(
            "ChatGPT özel MCP bağlantısında sunucu için desteklenen bir kimlik doğrulama yöntemi seçilmelidir; OAuth seçeneklerden biridir, her bağlantıda zorunlu değildir. ZUNO bu sürümde ChatGPT için ayrı bir kimlik doğrulama akışı sunmuyor. Bu nedenle Claude anahtarını ChatGPT'ye vermeni veya burada çalışmayan bir bağlantı alanı kullanmanı önermiyorum.",
            color = ZunoMuted,
            style = MaterialTheme.typography.bodySmall
        )
        TextButton(onClick = {
            context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://chatgpt.com")))
        }) { Text("ChatGPT web'i aç") }
        Text(
            "MCP adresin hazır olduğunda aynı HTTPS /mcp adresi kullanılacak; ChatGPT OAuth desteği tamamlanmadan bağlantıyı etkin olarak işaretlemeyeceğiz.",
            color = ZunoMuted,
            style = MaterialTheme.typography.bodySmall
        )
    }

    Surface(color = ZunoBackground, shape = RoundedCornerShape(14.dp)) {
        Text(
            "Güvenlik: MCP anahtarını cihaz anahtarından ayrı tut. Ekran okuma ve dokunma araçlarını yalnızca güvendiğin AI istemcilerine aç.",
            Modifier.padding(12.dp),
            color = ZunoMuted,
            style = MaterialTheme.typography.bodySmall
        )
    }
}

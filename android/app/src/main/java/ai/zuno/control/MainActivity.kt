package ai.zuno.control

import android.Manifest
import android.app.Activity
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.text.TextUtils
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import ai.zuno.control.capture.ScreenCaptureService
import ai.zuno.control.control.ZunoAccessibilityService

private val ZunoBackground = Color(0xFF0B1214)
private val ZunoSurface = Color(0xFF142124)
private val ZunoLine = Color(0xFF1B2C2E)
private val ZunoText = Color(0xFFE6F2F2)
private val ZunoMuted = Color(0xFF84A0A0)
private val ZunoAccent = Color(0xFFA3F0F0)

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
    val captureActive = captureStatus.startsWith("Ekran paylaşımı açık") ||
        captureStatus == "Paylaşılan uygulama görünmüyor"
    var serverUrl by remember { mutableStateOf("ws://192.168.1.10:8787/device") }
    var sharedToken by remember { mutableStateOf("") }
    var accessEnabled by remember { mutableStateOf(isAccessibilityEnabled(context)) }
    var notificationEnabled by remember { mutableStateOf(isNotificationPermissionGranted(context)) }
    var feedback by remember { mutableStateOf("") }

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
                Modifier.fillMaxSize().safeDrawingPadding().verticalScroll(rememberScrollState()).padding(20.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Column(
                    Modifier.widthIn(max = 620.dp).fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(16.dp)
                ) {
                    Text("ZUNO", color = ZunoAccent, style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.Bold)
                    Text("Control AI", color = ZunoText, style = MaterialTheme.typography.headlineLarge, fontWeight = FontWeight.SemiBold)
                    Text("Yüzen bot hazır olduğunda ekranın üzerinde görünür. Mikrofon yalnızca botun mikrofon düğmesine dokununca açılır.", color = ZunoMuted, style = MaterialTheme.typography.bodySmall)
                    OutlinedButton(onClick = { activity?.requestMicrophonePermission() }, modifier = Modifier.fillMaxWidth(), border = BorderStroke(1.dp, ZunoLine), shape = RoundedCornerShape(16.dp)) { Text("Mikrofon iznini etkinleştir") }
                    Surface(
                        color = ZunoSurface,
                        shape = RoundedCornerShape(24.dp),
                        border = BorderStroke(1.dp, ZunoLine)
                    ) {
                        Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            Text("AI bağlantı merkezi", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
                            Text("Claude ve ChatGPT için ayrı kurulum yolları. Önce bilgisayardaki MCP sunucusunu çalıştır; ardından aşağıdan kullandığın istemciyi seç.", color = ZunoMuted, style = MaterialTheme.typography.bodySmall)
                            ClientConnectionGuide()
                        }
                    }

                    Text(
                        "Telefon ve tablet için kullanıcı onaylı AI kontrol merkezi.",
                        color = ZunoMuted,
                        style = MaterialTheme.typography.bodyLarge
                    )

                    Surface(
                        color = ZunoSurface,
                        shape = RoundedCornerShape(24.dp),
                        border = BorderStroke(1.dp, ZunoLine)
                    ) {
                        Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                            Text("1 · Cihaz erişimi", style = MaterialTheme.typography.titleMedium)
                            Row(
                                Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    if (accessEnabled) "Erişilebilirlik açık" else "Erişilebilirlik kapalı",
                                    color = if (accessEnabled) ZunoAccent else ZunoMuted
                                )
                                OutlinedButton(
                                    onClick = { context.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) },
                                    border = BorderStroke(1.dp, ZunoLine)
                                ) { Text("Android ayarları") }
                            }
                            Text(
                                "Bu özel Android izni, ekrandaki erişilebilir arayüz öğelerini okumak ve dokunma/kaydırma eylemlerini gerçekleştirmek içindir. Android ayarlarında ZUNO servisini sen etkinleştirirsin.",
                                color = ZunoMuted,
                                style = MaterialTheme.typography.bodySmall
                            )
                            Text(
                                "Android 13+ sürümünde APK elle kurulduğu için erişilebilirlik kilitliyse, uygulama bilgisindeki Kısıtlanmış ayarlara yalnızca bu APK'nın kaynağına güveniyorsan izin ver.",
                                color = ZunoMuted,
                                style = MaterialTheme.typography.bodySmall
                            )
                            OutlinedButton(
                                onClick = {
                                    val appInfo = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                                        data = Uri.parse("package:${context.packageName}")
                                    }
                                    context.startActivity(appInfo)
                                },
                                border = BorderStroke(1.dp, ZunoLine)
                            ) { Text("Uygulama bilgisi") }
                        }
                    }

                    Surface(
                        color = ZunoSurface,
                        shape = RoundedCornerShape(24.dp),
                        border = BorderStroke(1.dp, ZunoLine)
                    ) {
                        Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                            Text("2 · Ekran paylaşımı", style = MaterialTheme.typography.titleMedium)
                            Text(
                                captureStatus,
                                color = if (captureStatus.startsWith("Ekran paylaşımı açık")) ZunoAccent else ZunoMuted
                            )
                            Text(
                                "Görsel okuma için Android'in kendi ekran paylaşım penceresi açılır. Paylaşımı başlatmadan önce hangi ekranın paylaşılacağını Android'de sen seçersin. Üstteki kalıcı bildirimden veya buradan durdurabilirsin.",
                                color = ZunoMuted,
                                style = MaterialTheme.typography.bodySmall
                            )
                            Text(
                                if (notificationEnabled) "Bildirim izni: açık" else "Bildirim izni: kapalı (isteğe bağlı)",
                                color = ZunoMuted,
                                style = MaterialTheme.typography.bodySmall
                            )
                            if (Build.VERSION.SDK_INT >= 33 && !notificationEnabled) {
                                OutlinedButton(
                                    onClick = { activity?.openNotificationSettings() },
                                    modifier = Modifier.fillMaxWidth(),
                                    border = BorderStroke(1.dp, ZunoLine),
                                    shape = RoundedCornerShape(16.dp)
                                ) { Text("Bildirimleri etkinleştir · isteğe bağlı") }
                            }
                            Button(
                                onClick = { activity?.requestScreenCapture() },
                                enabled = !captureActive,
                                modifier = Modifier.fillMaxWidth(),
                                colors = ButtonDefaults.buttonColors(
                                    containerColor = ZunoAccent,
                                    contentColor = ZunoBackground,
                                    disabledContainerColor = ZunoLine,
                                    disabledContentColor = ZunoMuted
                                ),
                                shape = RoundedCornerShape(16.dp)
                            ) {
                                Text(if (captureActive) "Ekran paylaşımı zaten açık" else "Ekran paylaşımını başlat")
                            }
                            OutlinedButton(
                                onClick = { activity?.stopScreenCapture() },
                                modifier = Modifier.fillMaxWidth(),
                                border = BorderStroke(1.dp, ZunoLine),
                                shape = RoundedCornerShape(16.dp)
                            ) { Text("Ekran paylaşımını durdur") }
                        }
                    }

                    Surface(
                        color = ZunoSurface,
                        shape = RoundedCornerShape(24.dp),
                        border = BorderStroke(1.dp, ZunoLine)
                    ) {
                        Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                            Text("3 · MCP bilgisayarı", style = MaterialTheme.typography.titleMedium)
                            OutlinedTextField(
                                value = serverUrl,
                                onValueChange = { serverUrl = it },
                                modifier = Modifier.fillMaxWidth(),
                                singleLine = true,
                                label = { Text("WebSocket adresi") },
                                placeholder = { Text("ws://192.168.1.10:8787/device") }
                            )
                            OutlinedTextField(
                                value = sharedToken,
                                onValueChange = { sharedToken = it },
                                modifier = Modifier.fillMaxWidth(),
                                singleLine = true,
                                visualTransformation = PasswordVisualTransformation(),
                                label = { Text("Paylaşılan gizli anahtar") }
                            )
                            Text(
                                "Anahtarı yalnızca kendi bilgisayarındaki MCP sunucusuyla eşleştir. Bu sürüm anahtarı uygulama kapanınca saklamaz. ws:// şifreli değildir; yalnızca güvendiğin yerel ağda kullan.",
                                color = ZunoMuted,
                                style = MaterialTheme.typography.bodySmall
                            )
                            Button(
                                onClick = {
                                    feedback = when {
                                        !accessEnabled -> "Önce Android ayarlarından erişilebilirlik iznini aç."
                                        !isSafeBridgeUrl(serverUrl.trim()) ->
                                            "wss:// kullan veya ws:// için özel LAN IP'si / .local adresi gir."
                                        sharedToken.length < 32 -> "Gizli anahtar en az 32 karakter olmalı."
                                        else -> {
                                            ZunoAccessibilityService.connectFromActivity(context, serverUrl.trim(), sharedToken)
                                            "Bağlantı isteği gönderildi."
                                        }
                                    }
                                },
                                modifier = Modifier.fillMaxWidth(),
                                colors = ButtonDefaults.buttonColors(containerColor = ZunoAccent, contentColor = ZunoBackground),
                                shape = RoundedCornerShape(16.dp)
                            ) { Text("MCP sunucusuna bağlan") }
                            OutlinedButton(
                                onClick = {
                                    ZunoAccessibilityService.disconnectFromActivity()
                                    feedback = "Bağlantı kapatıldı."
                                },
                                modifier = Modifier.fillMaxWidth(),
                                border = BorderStroke(1.dp, ZunoLine),
                                shape = RoundedCornerShape(16.dp)
                            ) { Text("Bağlantıyı kes") }
                            OutlinedButton(
                                onClick = {
                                    ZunoAccessibilityService.disconnectFromActivity()
                                    activity?.stopScreenCapture()
                                    feedback = "Acil durdurma: MCP bağlantısı ve ekran paylaşımı kapatıldı."
                                },
                                modifier = Modifier.fillMaxWidth(),
                                border = BorderStroke(1.dp, Color(0xFFB65C5C)),
                                shape = RoundedCornerShape(16.dp)
                            ) { Text("Acil durdurma", color = Color(0xFFFFA0A0)) }
                            Text("Durum: $connectionStatus", color = ZunoAccent)
                            if (feedback.isNotBlank()) {
                                Text(feedback, color = ZunoMuted, style = MaterialTheme.typography.bodySmall)
                            }
                        }
                    }

                    Surface(
                        color = ZunoSurface,
                        shape = RoundedCornerShape(24.dp),
                        border = BorderStroke(1.dp, ZunoLine)
                    ) {
                        Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text("İzin özeti", style = MaterialTheme.typography.titleMedium)
                            Text("• İnternet: uygulamanın bağlantı kurması için otomatik izin.", color = ZunoText)
                            Text("• Erişilebilirlik: arayüzü okuma ve dokunma için sen etkinleştirirsin.", color = ZunoText)
                            Text("• Ekran yakalama: her oturumda Android'in sistem onayı gerekir.", color = ZunoText)
                            Text("• Bildirim: Android 13+ sürümlerde isteğe bağlı, oturum bilgisini görünür tutmak için.", color = ZunoText)
                            Text("• Diğer uygulamaların üzerinde gösterme, dosyalar, kişiler, konum ve SMS izinleri istenmez.", color = ZunoText)
                        }
                    }
                }
            }
        }
    }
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
private fun ClientConnectionGuide() {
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
        Text("Claude · iki bağlantı seçeneği", color = ZunoAccent, fontWeight = FontWeight.SemiBold)
        Text("Claude Desktop (aynı bilgisayar)", color = ZunoText, fontWeight = FontWeight.Medium)
        Text("En kolay yol: MCP sunucusunu bilgisayarında yerel stdio olarak çalıştır ve Claude Desktop MCP ayarına sunucuyu ekle. Bu yöntemde telefondaki WebSocket adresi Claude'a yapıştırılmaz; aynı MCP_BRIDGE_TOKEN bilgisayar sunucusu ve ZUNO uygulamasında kullanılır.", color = ZunoMuted, style = MaterialTheme.typography.bodySmall)
        Text("Claude Web / uzak connector", color = ZunoText, fontWeight = FontWeight.Medium)
        Text("Herkese açık HTTPS /mcp adresi ve ayrı MCP_HTTP_TOKEN gerekir. Claude yüzeyinin statik Bearer/API key kabul etmesi gerekir; OAuth isteyen yüzeylerde mevcut sunucu tek başına yeterli değildir.", color = ZunoMuted, style = MaterialTheme.typography.bodySmall)
    } else {
        Text("ChatGPT · uzak MCP bağlantısı", color = ZunoAccent, fontWeight = FontWeight.SemiBold)
        Text("ChatGPT'nin web sürümündeki desteklenen MCP bağlantı ayarından herkese açık HTTPS /mcp adresini ekle. MCP_HTTP_TOKEN yalnızca bağlantı ekranı API key / Bearer kimlik doğrulamasını sunuyorsa kullanılabilir.", color = ZunoMuted, style = MaterialTheme.typography.bodySmall)
        Text("Önemli", color = ZunoText, fontWeight = FontWeight.Medium)
        Text("ws://192.168…:8787/device adresi ChatGPT MCP adresi değildir; yalnızca telefon ile bilgisayar arasındaki özel köprüdür. ChatGPT mobil uygulamasına bu adresi yapıştırarak bağlanamazsın. OAuth istenirse mevcut sürümde OAuth sunucusu henüz yoktur.", color = ZunoMuted, style = MaterialTheme.typography.bodySmall)
    }
    Surface(color = ZunoBackground, shape = RoundedCornerShape(14.dp)) {
        Text(
            "Güvenlik: Telefon köprüsü için MCP_BRIDGE_TOKEN, AI istemcisi için farklı MCP_HTTP_TOKEN kullan. Token'ları herkese açık paylaşma.",
            Modifier.padding(12.dp),
            color = ZunoMuted,
            style = MaterialTheme.typography.bodySmall
        )
    }
}

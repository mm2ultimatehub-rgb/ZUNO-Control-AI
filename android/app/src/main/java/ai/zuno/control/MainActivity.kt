package ai.zuno.control

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.provider.Settings
import android.text.TextUtils
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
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
import ai.zuno.control.control.ZunoAccessibilityService

private val ZunoBackground = Color(0xFF0B1214)
private val ZunoSurface = Color(0xFF142124)
private val ZunoLine = Color(0xFF1B2C2E)
private val ZunoText = Color(0xFFE6F2F2)
private val ZunoMuted = Color(0xFF84A0A0)
private val ZunoAccent = Color(0xFFA3F0F0)

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent { ZunoControlScreen() }
    }
}

@Composable
private fun ZunoControlScreen() {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val connectionStatus by BridgeUiState.status.collectAsState()
    var serverUrl by remember { mutableStateOf("ws://192.168.1.10:8787/device") }
    var sharedToken by remember { mutableStateOf("") }
    var accessEnabled by remember { mutableStateOf(isAccessibilityEnabled(context)) }
    var feedback by remember { mutableStateOf("") }

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                accessEnabled = isAccessibilityEnabled(context)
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
                Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(20.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Column(
                    Modifier.widthIn(max = 620.dp).fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(16.dp)
                ) {
                    Text("ZUNO", color = ZunoAccent, style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.Bold)
                    Text("Control AI", color = ZunoText, style = MaterialTheme.typography.headlineLarge, fontWeight = FontWeight.SemiBold)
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
                            Text("Cihaz erişimi", style = MaterialTheme.typography.titleMedium)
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
                                "Bu izin, erişilebilir arayüz öğelerini okumak ve kullanıcı adına dokunma hareketleri yapmak için kullanılır.",
                                color = ZunoMuted,
                                style = MaterialTheme.typography.bodySmall
                            )
                        }
                    }

                    Surface(
                        color = ZunoSurface,
                        shape = RoundedCornerShape(24.dp),
                        border = BorderStroke(1.dp, ZunoLine)
                    ) {
                        Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                            Text("MCP bilgisayarı", style = MaterialTheme.typography.titleMedium)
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
                                "Anahtarı yalnızca kendi bilgisayarındaki MCP sunucusuyla eşleştir. Bu sürüm anahtarı uygulama kapanınca saklamaz.",
                                color = ZunoMuted,
                                style = MaterialTheme.typography.bodySmall
                            )
                            Button(
                                onClick = {
                                    feedback = when {
                                        !accessEnabled -> "Önce Android ayarlarından erişilebilirlik iznini aç."
                                        !serverUrl.startsWith("ws://") && !serverUrl.startsWith("wss://") ->
                                            "Adres ws:// veya wss:// ile başlamalı."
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
                            Text("Bu sürümde", style = MaterialTheme.typography.titleMedium)
                            Text("• Görünür arayüz öğelerini okuma", color = ZunoText)
                            Text("• Tıklanabilir öğeye dokunma ve kaydırma", color = ZunoText)
                            Text("• Normal metin alanına yazma ve geri gitme", color = ZunoText)
                            Text("• İzin listesinde olan uygulamayı açma", color = ZunoText)
                            Text(
                                "Ekran görüntüsü aktarımı henüz etkin değil. Bunun için ayrıca MediaProjection onayı ve güvenli kare aktarımı geliştirilecek.",
                                color = ZunoMuted,
                                style = MaterialTheme.typography.bodySmall
                            )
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
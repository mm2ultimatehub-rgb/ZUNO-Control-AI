package ai.zuno.control

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

object BridgeUiState {
    private val mutableStatus = MutableStateFlow("Bağlantı kurulmadı")
    private val mutableCaptureStatus = MutableStateFlow("Ekran paylaşımı kapalı")
    private val mutableVoiceCommand = MutableStateFlow("")
    private val mutableConsole = MutableStateFlow<List<String>>(listOf("> ZUNO kontrol çekirdeği başlatıldı"))

    val status = mutableStatus.asStateFlow()
    val captureStatus = mutableCaptureStatus.asStateFlow()
    val latestVoiceCommand = mutableVoiceCommand.asStateFlow()
    val console = mutableConsole.asStateFlow()

    fun update(value: String) {
        mutableStatus.value = value
        log("BAĞLANTI", value)
    }

    fun updateCapture(value: String) {
        mutableCaptureStatus.value = value
        log("EKRAN", value)
    }

    fun updateVoice(value: String) {
        mutableVoiceCommand.value = value
        log("SES", "Sesli komut alındı")
    }

    fun log(category: String, message: String) {
        val clean = message.replace('\n', ' ').take(112)
        val stamp = java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.getDefault())
            .format(java.util.Date())
        mutableConsole.value = (mutableConsole.value + "[$stamp] $category · $clean").takeLast(30)
    }
}

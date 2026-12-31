package ai.zuno.control

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

object BridgeUiState {
    private val mutableStatus = MutableStateFlow("Bağlantı kurulmadı")
    private val mutableCaptureStatus = MutableStateFlow("Ekran paylaşımı kapalı")
    private val mutableVoiceCommand = MutableStateFlow("")

    val status = mutableStatus.asStateFlow()
    val captureStatus = mutableCaptureStatus.asStateFlow()
    val latestVoiceCommand = mutableVoiceCommand.asStateFlow()

    fun update(value: String) {
        mutableStatus.value = value
    }

    fun updateCapture(value: String) {
        mutableCaptureStatus.value = value
    }

    fun updateVoice(value: String) {
        mutableVoiceCommand.value = value
    }
}

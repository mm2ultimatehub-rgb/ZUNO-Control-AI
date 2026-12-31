package ai.zuno.control

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

object BridgeUiState {
    private val mutableStatus = MutableStateFlow("Bağlantı kurulmadı")
    private val mutableCaptureStatus = MutableStateFlow("Ekran paylaşımı kapalı")

    val status = mutableStatus.asStateFlow()
    val captureStatus = mutableCaptureStatus.asStateFlow()

    fun update(value: String) {
        mutableStatus.value = value
    }

    fun updateCapture(value: String) {
        mutableCaptureStatus.value = value
    }
}

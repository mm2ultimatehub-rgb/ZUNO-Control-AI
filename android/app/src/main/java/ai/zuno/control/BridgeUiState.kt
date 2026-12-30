package ai.zuno.control

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

object BridgeUiState {
    private val mutableStatus = MutableStateFlow("Bağlantı kurulmadı")
    val status = mutableStatus.asStateFlow()

    fun update(value: String) {
        mutableStatus.value = value
    }
}

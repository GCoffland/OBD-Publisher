package games.nullpointer.obdtelemetry.service

import games.nullpointer.obdtelemetry.obd.ObdLiveStats
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

enum class DaemonPhase {
    IDLE,
    CONNECTING_OBD,
    STREAMING,
    FLUSHING
}

data class DaemonRuntimeState(
    val phase: DaemonPhase = DaemonPhase.IDLE,
    val activeTrigger: String = "None",
    val statusDetail: String = "Idle — waiting for trigger or manual start",
    val obdStats: ObdLiveStats = ObdLiveStats()
)

object DaemonStateStore {
    private val _state = MutableStateFlow(DaemonRuntimeState())
    val stateFlow: StateFlow<DaemonRuntimeState> = _state.asStateFlow()

    val current: DaemonRuntimeState
        get() = _state.value

    fun update(transform: (DaemonRuntimeState) -> DaemonRuntimeState) {
        _state.value = transform(_state.value)
    }

    fun resetToIdle(detail: String = "Stopped") {
        _state.value = DaemonRuntimeState(
            phase = DaemonPhase.IDLE,
            activeTrigger = "None",
            statusDetail = detail,
            obdStats = ObdLiveStats()
        )
    }
}

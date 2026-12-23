package app.butone.vpn.vpn

import android.os.SystemClock
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

data class ServiceAvailability(
    val name: String,
    val available: Boolean,
    val latencyMs: Long,
)

enum class ConnectionStage {
    PREPARING,
    LOADING_SERVERS,
    STARTING_CORE,
    CHECKING_SERVERS,
    CHECKING_NETWORK,
    CHECKING_SERVICES,
    TRYING_NEXT,
    RECOVERING,
    BACKGROUND_SEARCH,
    WAITING_FOR_SERVERS;

    val isBackground: Boolean
        get() = this == BACKGROUND_SEARCH || this == WAITING_FOR_SERVERS
}

data class ConnectionProgress(
    val stage: ConnectionStage = ConnectionStage.PREPARING,
    val detail: String = "Подготавливаем защищённое соединение",
    val startedAt: Long = SystemClock.elapsedRealtime(),
    val candidateIndex: Int = 0,
    val candidateTotal: Int = 0,
    val alive: Int = 0,
    val total: Int = 0,
    val node: String? = null,
    /** Completed checks; missing services are still pending. */
    val services: List<ServiceAvailability> = emptyList(),
)

sealed interface VpnStatus {
    data object Disconnected : VpnStatus
    data class Connecting(val progress: ConnectionProgress = ConnectionProgress()) : VpnStatus

    /** [node] is present after a successful HTTPS probe through the chosen server. */
    data class Connected(
        val node: String? = null,
        val delayMs: Int? = null,
        val alive: Int = 0,
        val total: Int = 0,
        val serviceOk: Int = 0,
        val serviceTotal: Int = 4,
        val services: List<ServiceAvailability> = emptyList(),
        /** regular, restricted or reserve; shown in diagnostics, not as a protocol detail. */
        val pool: String? = null,
        /** When a working node was first found (System.currentTimeMillis), for the session timer. */
        val since: Long? = null,
        /** Present only while an existing connection is being re-checked or replaced. */
        val progress: ConnectionProgress? = null,
    ) : VpnStatus

    data class Error(val message: String) : VpnStatus
}

data class ServerRegion(
    val code: String,
    val country: String,
    val flag: String,
)

data class VerifiedServer(
    val id: String,
    val region: ServerRegion,
    val city: String?,
    val displayCode: String,
    val delayMs: Int,
)

data class ServerDirectory(
    val servers: List<VerifiedServer> = emptyList(),
    val selectedId: String? = null,
    val manual: Boolean = false,
    val pendingId: String? = null,
    val message: String? = null,
)

/** Process-wide VPN status shared by the service, the activity and the QS tile. */
object VpnState {
    private val _status = MutableStateFlow<VpnStatus>(VpnStatus.Disconnected)
    val status: StateFlow<VpnStatus> = _status
    internal val directoryState = MutableStateFlow(ServerDirectory())
    val directory: StateFlow<ServerDirectory> = directoryState
    internal val choices = Channel<String>(Channel.CONFLATED)
    const val AUTO = ""
    const val NEXT = ":next:"

    fun chooseServer(id: String) {
        if (isActive) choices.trySend(id)
    }

    internal fun resetDirectory() {
        directoryState.value = ServerDirectory()
        while (choices.tryReceive().isSuccess) { /* clear requests from the previous session */ }
    }

    fun set(status: VpnStatus) {
        _status.value = status
    }

    /** Secret for Mihomo's local controller API of the current session (for diagnostics). */
    @Volatile
    var apiSecret: String? = null

    val isActive: Boolean
        get() = status.value is VpnStatus.Connected || status.value is VpnStatus.Connecting
}

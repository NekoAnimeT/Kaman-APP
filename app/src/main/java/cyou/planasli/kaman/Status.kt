package cyou.planasli.kaman

import java.util.concurrent.CopyOnWriteArraySet

enum class TunnelState { DISCONNECTED, CONNECTING, CONNECTED, RECONNECTING, ERROR }

data class TunnelStatus(
    val state: TunnelState = TunnelState.DISCONNECTED,
    val message: String = "",
    val serverName: String = "",
    val endpoint: String = "",
    val tunnelIp: String = "",
    val connectedSince: Long = 0L,
    val rxBytes: Long = 0L,
    val txBytes: Long = 0L
)

/** Single source of truth shared by the service and the UI. */
object Status {
    @Volatile
    var current: TunnelStatus = TunnelStatus()
        private set

    private val listeners = CopyOnWriteArraySet<(TunnelStatus) -> Unit>()

    fun update(transform: (TunnelStatus) -> TunnelStatus) {
        current = transform(current)
        listeners.forEach { it(current) }
    }

    fun addListener(listener: (TunnelStatus) -> Unit) {
        listeners.add(listener)
        listener(current)
    }

    fun removeListener(listener: (TunnelStatus) -> Unit) {
        listeners.remove(listener)
    }
}

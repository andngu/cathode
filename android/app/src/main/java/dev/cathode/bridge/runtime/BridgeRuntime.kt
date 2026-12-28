package dev.cathode.bridge.runtime

import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

sealed interface ServerState {
    data class Stopped(val reason: String) : ServerState
    data class WaitingForInterface(val host: String, val port: Int) : ServerState
    data class Running(val host: String, val port: Int) : ServerState
    data class Error(val message: String) : ServerState
}

data class BridgeRuntimeState(
    val accessibilityConnected: Boolean = false,
    val serverState: ServerState = ServerState.Stopped("Accessibility service not connected"),
    val activeWsClients: Int = 0,
)

/**
 * In-process runtime status coordinator shared between CathodeAccessibilityService,
 * BridgeConfigStore, BridgeHttpServer, and SetupActivity. Holds no Context or Activity
 * references to avoid lifecycle leaks.
 */
object BridgeRuntime {
    private val _state = MutableStateFlow(BridgeRuntimeState())
    val state: StateFlow<BridgeRuntimeState> = _state.asStateFlow()

    private val _configChanges = MutableSharedFlow<Unit>(
        replay = 0,
        extraBufferCapacity = 4,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    val configChanges: SharedFlow<Unit> = _configChanges.asSharedFlow()

    fun setAccessibilityConnected(connected: Boolean) {
        _state.update { current ->
            if (connected) {
                current.copy(accessibilityConnected = true)
            } else {
                current.copy(
                    accessibilityConnected = false,
                    serverState = ServerState.Stopped("Accessibility service disconnected"),
                    activeWsClients = 0,
                )
            }
        }
    }

    fun setServerState(serverState: ServerState) {
        _state.update { current ->
            val clients = if (serverState is ServerState.Running) current.activeWsClients else 0
            current.copy(serverState = serverState, activeWsClients = clients)
        }
    }

    fun setActiveWsClients(count: Int) {
        _state.update { it.copy(activeWsClients = count.coerceAtLeast(0)) }
    }

    fun notifyConfigChanged() {
        _configChanges.tryEmit(Unit)
    }
}

package com.ejemplo.locksuite.provisioning.adb

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/**
 * Estado observable en proceso del aprovisionamiento ADB inalámbrico (emparejamiento y conexión TLS).
 * Lo actualiza `AdbPairingNotificationService` y lo observan el diálogo de instalación fácil y el Dashboard.
 */
object WirelessProvisioningState {

    enum class Mode {
        ACTIVATE_DEVICE_OWNER,
        GRANT_PRIVILEGED_PERMISSIONS
    }

    enum class Phase {
        IDLE,
        SEARCHING_PAIRING,
        WAITING_PAIRING_CODE,
        PAIRING_IN_PROGRESS,
        CONNECTING_TLS,
        ACTIVATING_DEVICE_OWNER,
        GRANTING_PERMISSIONS,
        SUCCEEDED,
        ERROR
    }

    data class Snapshot(
        val mode: Mode = Mode.ACTIVATE_DEVICE_OWNER,
        val phase: Phase = Phase.IDLE,
        val serviceRunning: Boolean = false,
        val pairingHost: String? = null,
        val pairingPort: Int? = null,
        val connectHost: String? = null,
        val connectPort: Int? = null,
        val statusMessage: String = "",
        val errorMessage: String? = null
    )

    private val _snapshot = MutableStateFlow(Snapshot())
    val snapshot: StateFlow<Snapshot> = _snapshot.asStateFlow()

    fun current(): Snapshot = _snapshot.value

    fun update(transform: (Snapshot) -> Snapshot) {
        _snapshot.update(transform)
    }

    fun reset() {
        _snapshot.value = Snapshot()
    }
}

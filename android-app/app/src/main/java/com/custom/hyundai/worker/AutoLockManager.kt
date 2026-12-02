package com.custom.hyundai.worker

import com.custom.hyundai.data.auth.CredentialStore
import com.custom.hyundai.data.remote.CommandPollResult
import com.custom.hyundai.data.remote.TelematicsRepository
import kotlinx.coroutines.delay

interface AutoLockStateStore {
    fun isAutoLockEnabled(): Boolean
    fun getTargetBtAddress(): String?
    fun getTargetBtName(): String?
    fun isCarBluetoothConnected(): Boolean
    fun setCarBluetoothConnected(connected: Boolean)
    fun hasCredentialsAndPin(): Boolean
    fun getPin(): String?
    fun getAutoLockDelaySeconds(): Int
}

class CredentialAutoLockStore(
    private val credentialStore: CredentialStore,
) : AutoLockStateStore {
    override fun isAutoLockEnabled(): Boolean = credentialStore.isAutoLockEnabled()
    override fun getTargetBtAddress(): String? = credentialStore.getAutoLockBtAddress()
    override fun getTargetBtName(): String? = credentialStore.getAutoLockBtName()
    override fun isCarBluetoothConnected(): Boolean = credentialStore.isCarBluetoothConnected()
    override fun setCarBluetoothConnected(connected: Boolean) =
        credentialStore.setCarBluetoothConnected(connected)

    override fun hasCredentialsAndPin(): Boolean =
        credentialStore.hasRefreshToken() && !credentialStore.getPin().isNullOrBlank()

    override fun getPin(): String? = credentialStore.getPin()
    override fun getAutoLockDelaySeconds(): Int = credentialStore.getAutoLockDelaySeconds()
}

enum class AutoLockOutcome {
    LOCKED_AND_NOTIFIED,
    SKIPPED_DISABLED_OR_UNCONFIGURED,
    SKIPPED_BT_DISABLED,
    SKIPPED_RECONNECTED,
    SKIPPED_ENGINE_RUNNING,
    SKIPPED_DOOR_OPEN,
    SKIPPED_ALREADY_LOCKED,
    SKIPPED_STALE_RETRY,
    LOCK_FAILED,
}

/**
 * Pure JVM-testable walk-away Bluetooth AutoLock policy and execution coordinator.
 */
object AutoLockMatcher {
    fun matchesPairedCar(
        store: AutoLockStateStore,
        deviceAddress: String?,
        deviceName: String?,
    ): Boolean {
        val targetAddr = store.getTargetBtAddress()?.trim()?.takeIf { it.isNotEmpty() }
        val targetName = store.getTargetBtName()?.trim()?.takeIf { it.isNotEmpty() }
        if (targetAddr != null) {
            return !deviceAddress.isNullOrBlank() &&
                targetAddr.equals(deviceAddress.trim(), ignoreCase = true)
        }
        return targetName != null &&
            !deviceName.isNullOrBlank() &&
            targetName.equals(deviceName.trim(), ignoreCase = true)
    }
}

class AutoLockExecutor(
    private val store: AutoLockStateStore,
    private val repository: TelematicsRepository,
    private val notifyLocked: (title: String, message: String) -> Unit,
    private val pollIntervalMs: Long = 3_000L,
    private val maxPollAttempts: Int = 25,
    private val nowEpochMs: () -> Long = { System.currentTimeMillis() },
    private val isBluetoothEnabled: () -> Boolean = { true },
    private val notifySkippedOpen: ((title: String, message: String) -> Unit)? = null,
) {
    suspend fun executeIfStillDisconnectedAndUnlocked(
        disconnectedAtEpochMs: Long? = null,
        maxAgeMs: Long = DEFAULT_MAX_AGE_MS,
    ): AutoLockOutcome {
        if (disconnectedAtEpochMs != null &&
            disconnectedAtEpochMs > 0L &&
            (nowEpochMs() - disconnectedAtEpochMs) > maxAgeMs
        ) {
            return AutoLockOutcome.SKIPPED_STALE_RETRY
        }
        if (!store.isAutoLockEnabled() || !store.hasCredentialsAndPin()) {
            return AutoLockOutcome.SKIPPED_DISABLED_OR_UNCONFIGURED
        }
        if (store.getTargetBtAddress().isNullOrBlank() && store.getTargetBtName().isNullOrBlank()) {
            return AutoLockOutcome.SKIPPED_DISABLED_OR_UNCONFIGURED
        }
        if (!isBluetoothEnabled()) {
            return AutoLockOutcome.SKIPPED_BT_DISABLED
        }
        if (store.isCarBluetoothConnected()) {
            return AutoLockOutcome.SKIPPED_RECONNECTED
        }

        // Non-waking cached telemetry check before sending a lock command.
        val snapshot = repository.getCachedStatus()
        if (store.isCarBluetoothConnected()) {
            return AutoLockOutcome.SKIPPED_RECONNECTED
        }
        if (snapshot.powertrain.engineRunning == true) {
            return AutoLockOutcome.SKIPPED_ENGINE_RUNNING
        }
        val doors = snapshot.doors
        if (doors.frontLeftOpen == true || doors.frontRightOpen == true ||
            doors.rearLeftOpen == true || doors.rearRightOpen == true ||
            doors.trunkOpen == true || doors.hoodOpen == true
        ) {
            notifySkippedOpen?.invoke(
                "Tucson Door or Trunk Open",
                "Walk-away Auto-Lock skipped because a door, trunk, or hood is open.",
            )
            return AutoLockOutcome.SKIPPED_DOOR_OPEN
        }
        if (snapshot.doors.locked != false) {
            return AutoLockOutcome.SKIPPED_ALREADY_LOCKED
        }

        val pin = store.getPin() ?: return AutoLockOutcome.SKIPPED_DISABLED_OR_UNCONFIGURED
        val control = repository.verifyPin(pin)
        if (store.isCarBluetoothConnected()) {
            return AutoLockOutcome.SKIPPED_RECONNECTED
        }
        val actionId = repository.lockDoors(control.controlToken)

        for (attempt in 1..maxPollAttempts) {
            if (pollIntervalMs > 0L) {
                delay(pollIntervalMs)
            }
            when (repository.pollCommandStatus(actionId)) {
                CommandPollResult.SUCCESS -> {
                    runCatching { repository.getCachedStatus() }
                    notifyLocked(
                        "Tucson Auto-Locked",
                        "Doors locked automatically after leaving Bluetooth range.",
                    )
                    return AutoLockOutcome.LOCKED_AND_NOTIFIED
                }

                CommandPollResult.FAILED, CommandPollResult.TIMEOUT -> {
                    return AutoLockOutcome.LOCK_FAILED
                }

                CommandPollResult.PENDING -> Unit
            }
        }

        val afterPoll = runCatching { repository.getCachedStatus() }.getOrNull()
        return if (afterPoll?.doors?.locked == true) {
            notifyLocked(
                "Tucson Auto-Locked",
                "Doors locked automatically after leaving Bluetooth range.",
            )
            AutoLockOutcome.LOCKED_AND_NOTIFIED
        } else {
            AutoLockOutcome.LOCK_FAILED
        }
    }

    companion object {
        const val DEFAULT_MAX_AGE_MS = 180_000L
    }
}

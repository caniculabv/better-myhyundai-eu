package com.custom.hyundai.domain

import com.custom.hyundai.data.remote.CommandPollResult
import com.custom.hyundai.data.remote.TelematicsRepository
import com.custom.hyundai.security.ControlTokenAuthorizer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.time.Clock
import java.time.Instant

enum class VehicleCommand(val label: String) {
    LOCK("Lock Doors"),
    UNLOCK("Unlock Doors"),
    DEFROST("Defrost"),
    STOP_CLIMATE("Stop Climate"),
    HAZARD_LIGHTS("Hazard Lights"),
    HORN_LIGHTS("Horn & lights"),
    VENT_WINDOWS("Vent Windows"),
    OPEN_WINDOWS("Open Windows"),
    CLOSE_WINDOWS("Close Windows"),
    WINDOWS_UP("Windows Up"),
    WINDOWS_DOWN("Windows Down"),
    FORCE_REFRESH("Wake & Refresh"),
}

sealed interface CommandUiState {
    data object IDLE : CommandUiState
    data class AWAITING_BIOMETRIC(val command: VehicleCommand) : CommandUiState
    data class VERIFYING_PIN(val command: VehicleCommand) : CommandUiState
    data class DISPATCHING_COMMAND(val command: VehicleCommand) : CommandUiState
    data class POLLING_CONFIRMATION(
        val command: VehicleCommand,
        val attempt: Int,
        val maxAttempts: Int,
    ) : CommandUiState

    data class CONFIRMED_SUCCESS(
        val command: VehicleCommand,
        val message: String,
        val snapshot: VehicleSnapshot? = null,
    ) : CommandUiState

    data class FAILED(
        val command: VehicleCommand,
        val code: String,
        val userMessage: String,
        val retryable: Boolean,
    ) : CommandUiState
}

/**
 * Deterministic asynchronous command orchestrator enforcing single-flight idempotency,
 * biometric/PIN authorization, 3s confirmation polling (up to 60s), and 3s reset to [CommandUiState.IDLE].
 */
class CommandStateMachine(
    private val repository: TelematicsRepository,
    private val rateLimitGuard: RateLimitGuard,
    private val scope: CoroutineScope,
    private val pollIntervalMs: Long = DEFAULT_POLL_INTERVAL_MS,
    private val maxPollAttempts: Int = DEFAULT_MAX_POLL_ATTEMPTS,
    private val successResetDelayMs: Long = DEFAULT_SUCCESS_RESET_DELAY_MS,
    private val failureResetDelayMs: Long = DEFAULT_FAILURE_RESET_DELAY_MS,
    private val clock: Clock = Clock.systemUTC(),
) {
    private val _state = MutableStateFlow<CommandUiState>(CommandUiState.IDLE)
    val state: StateFlow<CommandUiState> = _state.asStateFlow()

    private val dispatchLock = Any()
    private var activeJob: Job? = null

    fun submitCommand(
        command: VehicleCommand,
        authorizer: ControlTokenAuthorizer,
        vehicleId: String? = null,
    ): Boolean {
        synchronized(dispatchLock) {
            if (_state.value !is CommandUiState.IDLE) {
                return false
            }
            // Reserve state synchronously before launching coroutine to guarantee strict idempotency
            _state.value = if (command == VehicleCommand.FORCE_REFRESH) {
                CommandUiState.DISPATCHING_COMMAND(command)
            } else if (authorizer.requiresBiometric(command)) {
                CommandUiState.AWAITING_BIOMETRIC(command)
            } else {
                CommandUiState.VERIFYING_PIN(command)
            }

            activeJob = scope.launch {
                runCommandFlow(command, authorizer, vehicleId)
            }
            return true
        }
    }

    fun resetToIdle() {
        synchronized(dispatchLock) {
            if (_state.value is CommandUiState.FAILED || _state.value is CommandUiState.CONFIRMED_SUCCESS) {
                _state.value = CommandUiState.IDLE
            }
        }
    }

    private suspend fun runCommandFlow(
        command: VehicleCommand,
        authorizer: ControlTokenAuthorizer,
        vehicleId: String?,
    ) {
        try {
            if (command == VehicleCommand.FORCE_REFRESH) {
                if (!rateLimitGuard.canWake()) {
                    val quota = rateLimitGuard.currentQuota()
                    val msg = if (quota.wakeupsUsedToday >= quota.wakeupsDailyLimit) {
                        "Daily wake-up quota reached (${quota.wakeupsUsedToday}/${quota.wakeupsDailyLimit})."
                    } else {
                        "Wake cooldown active until ${quota.nextWakeupAllowedAt ?: "later"}."
                    }
                    emitFailureAndReset(command, "RATE_LIMIT", msg, retryable = false)
                    return
                }
                val liveSnapshot = repository.forceRefresh(vehicleId)
                emitSuccessAndReset(
                    command = command,
                    message = "Live telemetry updated.",
                    snapshot = liveSnapshot,
                )
                return
            }

            // 1. Optional Biometric Confirmation
            if (authorizer.requiresBiometric(command)) {
                _state.value = CommandUiState.AWAITING_BIOMETRIC(command)
                authorizer.confirmBiometricIfRequired(command)
            }

            // 2. PIN -> controlToken (cached until expiresTime - 30s)
            _state.value = CommandUiState.VERIFYING_PIN(command)
            val controlToken = authorizer.getOrFetchControlToken()

            // 3. Dispatch remote control command
            _state.value = CommandUiState.DISPATCHING_COMMAND(command)
            val dispatchedAt = clock.instant()
            val actionId = when (command) {
                VehicleCommand.LOCK -> repository.lockDoors(controlToken, vehicleId)
                VehicleCommand.UNLOCK -> repository.unlockDoors(controlToken, vehicleId)
                VehicleCommand.DEFROST -> repository.startDefrost(controlToken, vehicleId)
                VehicleCommand.STOP_CLIMATE -> repository.stopClimate(controlToken, vehicleId)
                VehicleCommand.HAZARD_LIGHTS -> repository.flashHazardLights(controlToken, vehicleId)
                VehicleCommand.HORN_LIGHTS -> repository.flashHornAndLights(controlToken, vehicleId)
                VehicleCommand.VENT_WINDOWS, VehicleCommand.WINDOWS_DOWN ->
                    repository.controlWindows(controlToken, WindowAction.VENT, vehicleId)
                VehicleCommand.OPEN_WINDOWS ->
                    repository.controlWindows(controlToken, WindowAction.OPEN, vehicleId)
                VehicleCommand.CLOSE_WINDOWS, VehicleCommand.WINDOWS_UP ->
                    repository.controlWindows(controlToken, WindowAction.CLOSE, vehicleId)
                VehicleCommand.FORCE_REFRESH -> error("Unreachable")
            }

            val isImmediateAcceptCommand = command in setOf(
                VehicleCommand.HAZARD_LIGHTS,
                VehicleCommand.HORN_LIGHTS,
                VehicleCommand.VENT_WINDOWS,
                VehicleCommand.OPEN_WINDOWS,
                VehicleCommand.CLOSE_WINDOWS,
                VehicleCommand.WINDOWS_DOWN,
                VehicleCommand.WINDOWS_UP,
            )
            if (actionId.startsWith("accepted:")) {
                val refreshed = runCatching { repository.getCachedStatus(vehicleId) }.getOrNull()
                emitSuccessAndReset(
                    command = command,
                    message = "${command.label} accepted.",
                    snapshot = refreshed,
                )
                return
            }

            // 4. Poll GET /api/v1/spa/notifications/{id}/records every 3s (max 30 attempts / 90s; 3 attempts for lights/horn/windows)
            val attemptsLimit = if (isImmediateAcceptCommand) minOf(maxPollAttempts, 3) else maxPollAttempts
            for (attempt in 1..attemptsLimit) {
                _state.value = CommandUiState.POLLING_CONFIRMATION(command, attempt, attemptsLimit)
                if (pollIntervalMs > 0L) {
                    delay(pollIntervalMs)
                }
                when (repository.pollCommandStatus(actionId, vehicleId)) {
                    CommandPollResult.SUCCESS -> {
                        val refreshed = runCatching { repository.getCachedStatus(vehicleId) }.getOrNull()
                        emitSuccessAndReset(
                            command = command,
                            message = "${command.label} confirmed.",
                            snapshot = refreshed,
                        )
                        return
                    }

                    CommandPollResult.FAILED -> {
                        runCatching { repository.getCachedStatus(vehicleId) }
                        emitFailureAndReset(
                            command = command,
                            code = "COMMAND_FAILED",
                            userMessage = "${command.label} was rejected by the vehicle.",
                            retryable = true,
                        )
                        return
                    }

                    CommandPollResult.TIMEOUT -> {
                        runCatching { repository.getCachedStatus(vehicleId) }
                        emitFailureAndReset(
                            command = command,
                            code = "COMMAND_TIMEOUT",
                            userMessage = "Vehicle did not confirm ${command.label} (timeout).",
                            retryable = true,
                        )
                        return
                    }

                    CommandPollResult.PENDING -> Unit
                }
            }

            // Fallback: check server-cached state (zero car wake-up) in case notification record lagged
            val cachedAfterPoll = runCatching { repository.getCachedStatus(vehicleId) }.getOrNull()
            val freshTimestamp = cachedAfterPoll?.lastUpdatedAt?.let { raw ->
                runCatching { !Instant.parse(raw).isBefore(dispatchedAt.minusSeconds(5)) }.getOrDefault(false)
            } == true
            val targetReached = freshTimestamp && when (command) {
                VehicleCommand.LOCK -> cachedAfterPoll?.doors?.locked == true
                VehicleCommand.UNLOCK -> cachedAfterPoll?.doors?.locked == false
                VehicleCommand.DEFROST -> cachedAfterPoll?.climate?.let { it.airCtrlOn || it.defrostOn } == true
                VehicleCommand.STOP_CLIMATE -> cachedAfterPoll?.climate?.let { !it.airCtrlOn && !it.defrostOn } == true
                VehicleCommand.CLOSE_WINDOWS, VehicleCommand.WINDOWS_UP -> cachedAfterPoll?.windows?.let {
                    it.frontLeftOpen == false && it.frontRightOpen == false &&
                        it.rearLeftOpen == false && it.rearRightOpen == false
                } == true
                VehicleCommand.VENT_WINDOWS, VehicleCommand.OPEN_WINDOWS, VehicleCommand.WINDOWS_DOWN -> cachedAfterPoll?.windows?.let {
                    it.frontLeftOpen == true || it.frontRightOpen == true ||
                        it.rearLeftOpen == true || it.rearRightOpen == true
                } == true
                else -> false
            }
            if (targetReached || isImmediateAcceptCommand) {
                emitSuccessAndReset(
                    command = command,
                    message = if (isImmediateAcceptCommand) "${command.label} sent." else "${command.label} verified via cached telemetry.",
                    snapshot = cachedAfterPoll,
                )
                return
            }

            emitFailureAndReset(
                command = command,
                code = "POLL_TIMEOUT",
                userMessage = "No confirmation received after ${(maxPollAttempts * pollIntervalMs) / 1000}s.",
                retryable = true,
            )
        } catch (cancel: CancellationException) {
            _state.value = CommandUiState.IDLE
            throw cancel
        } catch (rate: RateLimitExceededException) {
            emitFailureAndReset(
                command = command,
                code = rate.resCode ?: "5091",
                userMessage = rate.message ?: "Hyundai daily rate limit exceeded.",
                retryable = false,
            )
        } catch (sleep: VehicleDeepSleepException) {
            emitFailureAndReset(
                command = command,
                code = "4081",
                userMessage = sleep.message ?: "Vehicle in Deep Sleep — start engine to re-enable remote commands.",
                retryable = false,
            )
        } catch (entitlement: SubscriptionEntitlementException) {
            emitFailureAndReset(
                command = command,
                code = entitlement.resCode ?: "ENTITLEMENT",
                userMessage = entitlement.message ?: "Remote command unavailable on current Bluelink plan.",
                retryable = false,
            )
        } catch (pinErr: PinVerificationException) {
            authorizer.invalidateControlToken()
            emitFailureAndReset(
                command = command,
                code = "PIN_ERROR",
                userMessage = pinErr.message ?: "Bluelink PIN verification failed.",
                retryable = false,
            )
        } catch (authErr: AuthenticationException) {
            authorizer.invalidateControlToken()
            emitFailureAndReset(
                command = command,
                code = "AUTH_ERROR",
                userMessage = authErr.message ?: "Authentication failed.",
                retryable = false,
            )
        } catch (err: ApiResponseException) {
            val isDuplicate = err.resCode == "4004"
            emitFailureAndReset(
                command = command,
                code = err.resCode ?: "API_ERROR",
                userMessage = if (isDuplicate) {
                    "Previous command still running on car (4004) — wait 30s and retry."
                } else {
                    err.message ?: "Command failed."
                },
                retryable = !isDuplicate,
            )
        } catch (err: Exception) {
            emitFailureAndReset(
                command = command,
                code = "API_ERROR",
                userMessage = err.message ?: "Command failed.",
                retryable = true,
            )
        }
    }

    private suspend fun emitSuccessAndReset(
        command: VehicleCommand,
        message: String,
        snapshot: VehicleSnapshot?,
    ) {
        _state.value = CommandUiState.CONFIRMED_SUCCESS(
            command = command,
            message = message,
            snapshot = snapshot,
        )
        if (successResetDelayMs > 0L) {
            delay(successResetDelayMs)
        }
        synchronized(dispatchLock) {
            if (_state.value is CommandUiState.CONFIRMED_SUCCESS) {
                _state.value = CommandUiState.IDLE
            }
        }
    }

    private suspend fun emitFailureAndReset(
        command: VehicleCommand,
        code: String,
        userMessage: String,
        retryable: Boolean,
    ) {
        _state.value = CommandUiState.FAILED(
            command = command,
            code = code,
            userMessage = userMessage,
            retryable = retryable,
        )
        if (failureResetDelayMs > 0L) {
            delay(failureResetDelayMs)
            synchronized(dispatchLock) {
                if (_state.value is CommandUiState.FAILED) {
                    _state.value = CommandUiState.IDLE
                }
            }
        }
    }

    companion object {
        const val DEFAULT_POLL_INTERVAL_MS = 3_000L
        const val DEFAULT_MAX_POLL_ATTEMPTS = 40
        const val DEFAULT_SUCCESS_RESET_DELAY_MS = 3_000L
        const val DEFAULT_FAILURE_RESET_DELAY_MS = 4_000L
    }
}

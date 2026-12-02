package com.custom.hyundai.security

import androidx.biometric.BiometricManager
import androidx.biometric.BiometricPrompt
import androidx.core.content.ContextCompat
import androidx.fragment.app.FragmentActivity
import com.custom.hyundai.data.auth.CredentialStore
import com.custom.hyundai.data.remote.TelematicsRepository
import com.custom.hyundai.domain.AuthenticationException
import com.custom.hyundai.domain.PinVerificationException
import com.custom.hyundai.domain.VehicleCommand
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.time.Clock
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Abstraction for biometric confirmation + PIN-to-controlToken acquisition,
 * enabling deterministic JVM testing of [com.custom.hyundai.domain.CommandStateMachine].
 */
interface ControlTokenAuthorizer {
    fun requiresBiometric(command: VehicleCommand): Boolean
    suspend fun confirmBiometricIfRequired(command: VehicleCommand)
    suspend fun getOrFetchControlToken(): String
    fun invalidateControlToken()
}

/**
 * Coordinates Android [BiometricPrompt] (`BIOMETRIC_STRONG or DEVICE_CREDENTIAL`),
 * reads the encrypted 4-digit Bluelink PIN from [CredentialStore], and exchanges it via
 * `PUT /api/v1/user/pin` for a short-lived `controlToken` cached in memory until `expiresTime - 30s`.
 */
class BiometricPinAuthorizer(
    private val credentialStore: CredentialStore,
    private val repository: TelematicsRepository,
    private val activityProvider: () -> FragmentActivity?,
    private val clock: Clock = Clock.systemUTC(),
    private val forceBiometric: Boolean = false,
) : ControlTokenAuthorizer {

    private val tokenLock = Any()
    private var cachedControlToken: String? = null
    private var cachedExpiryEpochMs: Long = 0L

    override fun requiresBiometric(command: VehicleCommand): Boolean = when (command) {
        VehicleCommand.LOCK -> forceBiometric || credentialStore.isBiometricRequiredForLock()
        VehicleCommand.UNLOCK -> forceBiometric || credentialStore.isBiometricRequiredForUnlock()
        VehicleCommand.DEFROST, VehicleCommand.STOP_CLIMATE ->
            forceBiometric || credentialStore.isBiometricRequiredForClimate()
        VehicleCommand.HAZARD_LIGHTS, VehicleCommand.HORN_LIGHTS, VehicleCommand.CLOSE_WINDOWS, VehicleCommand.WINDOWS_UP ->
            forceBiometric || credentialStore.isBiometricRequiredForLock()
        VehicleCommand.VENT_WINDOWS, VehicleCommand.OPEN_WINDOWS, VehicleCommand.WINDOWS_DOWN ->
            forceBiometric || credentialStore.isBiometricRequiredForUnlock()
        VehicleCommand.FORCE_REFRESH -> false
    }

    override suspend fun confirmBiometricIfRequired(command: VehicleCommand) {
        if (!requiresBiometric(command)) return

        val activity = activityProvider()
            ?: throw AuthenticationException("Activity unavailable for biometric confirmation.")

        withContext(Dispatchers.Main) {
            val manager = BiometricManager.from(activity)
            val status = manager.canAuthenticate(ALLOWED_AUTHENTICATORS)
            if (status != BiometricManager.BIOMETRIC_SUCCESS) {
                throw AuthenticationException(
                    "Biometric or device credential authentication is not set up on this device (code=$status)."
                )
            }

            suspendCancellableCoroutine { cont ->
                val executor = ContextCompat.getMainExecutor(activity)
                val prompt = BiometricPrompt(
                    activity,
                    executor,
                    object : BiometricPrompt.AuthenticationCallback() {
                        override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                            if (cont.isActive) cont.resume(Unit)
                        }

                        override fun onAuthenticationError(errorCode: Int, errString: CharSequence) {
                            if (cont.isActive) {
                                cont.resumeWithException(
                                    AuthenticationException("Biometric confirmation cancelled: $errString")
                                )
                            }
                        }
                    },
                )

                val promptInfo = BiometricPrompt.PromptInfo.Builder()
                    .setTitle("Confirm ${command.label}")
                    .setSubtitle("Authenticate to authorize Hyundai Bluelink remote command")
                    .setAllowedAuthenticators(ALLOWED_AUTHENTICATORS)
                    .build()

                prompt.authenticate(promptInfo)
                cont.invokeOnCancellation {
                    runCatching { prompt.cancelAuthentication() }
                }
            }
        }
    }

    override suspend fun getOrFetchControlToken(): String {
        val nowMs = clock.instant().toEpochMilli()
        synchronized(tokenLock) {
            val existing = cachedControlToken
            if (!existing.isNullOrBlank() && nowMs < cachedExpiryEpochMs - EXPIRY_MARGIN_MS) {
                return existing
            }
        }

        val pin = credentialStore.getPin()
        if (pin.isNullOrBlank()) {
            throw PinVerificationException("No 4-digit Bluelink PIN configured in Settings.")
        }

        val result = repository.verifyPin(pin)
        synchronized(tokenLock) {
            cachedControlToken = result.controlToken
            cachedExpiryEpochMs = result.expiresAtEpochMs
        }
        return result.controlToken
    }

    override fun invalidateControlToken() {
        synchronized(tokenLock) {
            cachedControlToken = null
            cachedExpiryEpochMs = 0L
        }
    }

    companion object {
        private const val EXPIRY_MARGIN_MS = 30_000L
        private const val ALLOWED_AUTHENTICATORS =
            BiometricManager.Authenticators.BIOMETRIC_STRONG or
                BiometricManager.Authenticators.DEVICE_CREDENTIAL
    }
}

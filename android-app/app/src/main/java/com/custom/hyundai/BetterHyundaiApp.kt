package com.custom.hyundai

import android.app.Application
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import com.custom.hyundai.data.auth.CredentialStore
import com.custom.hyundai.data.auth.EuOAuthManager
import com.custom.hyundai.data.auth.GspaCipher
import com.custom.hyundai.data.local.SnapshotCache
import com.custom.hyundai.data.remote.DirectEuApiClient
import com.custom.hyundai.data.remote.RedactingLoggingInterceptor
import com.custom.hyundai.data.remote.TelematicsRepository
import com.custom.hyundai.data.remote.TokenAuthenticator
import com.custom.hyundai.data.remote.WeatherService
import com.custom.hyundai.domain.CommandStateMachine
import com.custom.hyundai.domain.CommandUiState
import com.custom.hyundai.domain.RateLimitGuard
import com.custom.hyundai.domain.VehicleCommand
import com.custom.hyundai.notifications.NotificationHelper
import com.custom.hyundai.security.BiometricPinAuthorizer
import com.custom.hyundai.security.ControlTokenAuthorizer
import com.custom.hyundai.worker.BatteryWatchdogWorker
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import java.util.Locale
import java.util.concurrent.TimeUnit

/**
 * Lightweight Application container. Dependencies initialize lazily so cold-start
 * activity rendering from [SnapshotCache] completes well under 300ms.
 */
class BetterHyundaiApp : Application() {

    val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    val credentialStore: CredentialStore by lazy {
        CredentialStore.create(this)
    }

    val snapshotCache: SnapshotCache by lazy {
        SnapshotCache.create(this)
    }

    val rateLimitGuard: RateLimitGuard by lazy {
        RateLimitGuard(credentialStore.store)
    }

    private val authHttpClient by lazy {
        EuOAuthManager.defaultHttpClient()
    }

    val weatherService: WeatherService by lazy {
        WeatherService(httpClient = authHttpClient)
    }

    fun heroPhotoFile(): java.io.File = java.io.File(filesDir, "vehicle_hero.jpg")

    val oAuthManager: EuOAuthManager by lazy {
        EuOAuthManager(
            credentialStore = credentialStore,
            baseHttpClient = authHttpClient,
        )
    }

    private val telematicsHttpClient by lazy {
        val tokenAuth = TokenAuthenticator(oAuthManager)
        OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(45, TimeUnit.SECONDS)
            .writeTimeout(15, TimeUnit.SECONDS)
            .addInterceptor(tokenAuth)
            .authenticator(tokenAuth)
            .addInterceptor(RedactingLoggingInterceptor())
            .build()
    }

    private val hyundaiCipher: GspaCipher? by lazy {
        runCatching {
            assets.open("hyundai_cipher_params.json").use(GspaCipher::fromStream)
        }.getOrNull()
    }

    val telematicsRepository: TelematicsRepository by lazy {
        DirectEuApiClient(
            credentialStore = credentialStore,
            oAuthManager = oAuthManager,
            snapshotCache = snapshotCache,
            rateLimitGuard = rateLimitGuard,
            httpClient = telematicsHttpClient,
            gspaCipherProvider = { hyundaiCipher },
        )
    }

    val commandStateMachine: CommandStateMachine by lazy {
        CommandStateMachine(
            repository = telematicsRepository,
            rateLimitGuard = rateLimitGuard,
            scope = appScope,
        )
    }

    val backgroundNoBiometricAuthorizer: ControlTokenAuthorizer by lazy {
        BiometricPinAuthorizer(
            credentialStore = credentialStore,
            repository = telematicsRepository,
            activityProvider = { null },
            forceBiometric = false,
        )
    }

    override fun onCreate() {
        super.onCreate()
        NotificationHelper.ensureChannel(this)
        scheduleWatchdog()
    }

    private fun scheduleWatchdog() {
        val constraints = Constraints.Builder()
            .setRequiredNetworkType(NetworkType.CONNECTED)
            .build()
        val request = PeriodicWorkRequestBuilder<BatteryWatchdogWorker>(2, TimeUnit.HOURS)
            .setConstraints(constraints)
            .build()
        WorkManager.getInstance(this).enqueueUniquePeriodicWork(
            WATCHDOG_WORK_NAME,
            ExistingPeriodicWorkPolicy.KEEP,
            request,
        )
    }

    fun resolveClimateToggleCommand(): VehicleCommand {
        val climate = snapshotCache.readSync()?.climate
        return if (climate?.airCtrlOn == true || climate?.defrostOn == true) {
            VehicleCommand.STOP_CLIMATE
        } else {
            VehicleCommand.DEFROST
        }
    }

    /**
     * Dispatches a remote command from a Quick Settings Tile, Widget, or Biometric Trampoline
     * through the single-flight [commandStateMachine] and posts a heads-up notification on result.
     */
    fun submitBackgroundCommand(
        command: VehicleCommand,
        authorizer: ControlTokenAuthorizer = backgroundNoBiometricAuthorizer,
    ): Boolean {
        val accepted = commandStateMachine.submitCommand(command, authorizer)
        if (!accepted) return false

        appScope.launch {
            val terminal = commandStateMachine.state
                .filter { it is CommandUiState.CONFIRMED_SUCCESS || it is CommandUiState.FAILED }
                .first()
            when (terminal) {
                is CommandUiState.CONFIRMED_SUCCESS -> {
                    val title = when (command) {
                        VehicleCommand.LOCK -> "Tucson Locked"
                        VehicleCommand.UNLOCK -> "Tucson Unlocked"
                        VehicleCommand.DEFROST -> String.format(
                            Locale.US,
                            "Tucson Defrost Started (%.1f°C)",
                            credentialStore.getClimateTargetTempC(),
                        )
                        VehicleCommand.STOP_CLIMATE -> "Tucson Climate Stopped"
                        VehicleCommand.HAZARD_LIGHTS -> "Tucson Hazard Lights Flashed"
                        VehicleCommand.HORN_LIGHTS -> "Tucson Horn & Lights Triggered"
                        VehicleCommand.CLOSE_WINDOWS, VehicleCommand.WINDOWS_UP -> "Tucson Windows Closed"
                        VehicleCommand.OPEN_WINDOWS -> "Tucson Windows Opened"
                        VehicleCommand.VENT_WINDOWS, VehicleCommand.WINDOWS_DOWN -> "Tucson Windows Vented"
                        else -> "${command.label} Confirmed"
                    }
                    NotificationHelper.showAlert(
                        context = this@BetterHyundaiApp,
                        notificationId = NotificationHelper.NOTIF_ID_COMMAND,
                        title = title,
                        message = terminal.message,
                    )
                }

                is CommandUiState.FAILED -> {
                    val userCancelledBiometric = terminal.code == "AUTH_ERROR" &&
                        terminal.userMessage.startsWith("Biometric confirmation cancelled")
                    if (!userCancelledBiometric) {
                        NotificationHelper.showAlert(
                            context = this@BetterHyundaiApp,
                            notificationId = NotificationHelper.NOTIF_ID_COMMAND,
                            title = "${command.label} Failed",
                            message = terminal.userMessage,
                        )
                    }
                }

                else -> Unit
            }
        }
        return true
    }

    companion object {
        const val WATCHDOG_WORK_NAME = "tucson_battery_watchdog"
    }
}

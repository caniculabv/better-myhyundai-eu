package com.custom.hyundai.ui

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.widget.Toast
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.lifecycleScope
import com.custom.hyundai.BetterHyundaiApp
import com.custom.hyundai.BuildConfig
import com.custom.hyundai.domain.CommandUiState
import com.custom.hyundai.domain.VehicleCommand
import com.custom.hyundai.security.BiometricPinAuthorizer
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/**
 * Invisible translucent [FragmentActivity] hosting [androidx.biometric.BiometricPrompt]
 * when triggered from Quick Settings tiles ([com.custom.hyundai.tiles.UnlockTileService] or
 * [com.custom.hyundai.tiles.LockTileService]) or the Home Screen widget.
 *
 * Dismisses as soon as biometric authorization completes while [BetterHyundaiApp.submitBackgroundCommand]
 * drives execution, [com.custom.hyundai.data.local.SnapshotCache] update, widget sync, and heads-up notification.
 */
class TileBiometricTrampolineActivity : FragmentActivity() {

    private val app by lazy { application as BetterHyundaiApp }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val (command, forceBiometric) = when (intent.action) {
            ACTION_SHORTCUT_LOCK -> VehicleCommand.LOCK to app.credentialStore.isBiometricRequiredForLock()
            ACTION_SHORTCUT_UNLOCK -> VehicleCommand.UNLOCK to true
            ACTION_SHORTCUT_LIGHTS -> VehicleCommand.HAZARD_LIGHTS to app.credentialStore.isBiometricRequiredForLock()
            else -> {
                val commandName = intent.getStringExtra(EXTRA_COMMAND) ?: VehicleCommand.UNLOCK.name
                val parsed = runCatching { VehicleCommand.valueOf(commandName) }
                    .getOrDefault(VehicleCommand.UNLOCK)
                val force = if (parsed == VehicleCommand.UNLOCK) {
                    true
                } else {
                    intent.getBooleanExtra(EXTRA_FORCE_BIOMETRIC, false)
                }
                parsed to force
            }
        }

        if (!app.credentialStore.hasRefreshToken() || app.credentialStore.getPin().isNullOrBlank()) {
            Toast.makeText(
                this,
                "Configure Hyundai EU account and 4-digit PIN in Settings first.",
                Toast.LENGTH_SHORT,
            ).show()
            startActivity(Intent(this, SettingsActivity::class.java))
            finish()
            return
        }

        val authorizer = BiometricPinAuthorizer(
            credentialStore = app.credentialStore,
            repository = app.telematicsRepository,
            activityProvider = { this },
            forceBiometric = forceBiometric,
        )

        val accepted = app.submitBackgroundCommand(command, authorizer)
        if (!accepted) {
            Toast.makeText(this, "A remote command is already in progress.", Toast.LENGTH_SHORT).show()
            finish()
            return
        }

        lifecycleScope.launch {
            val nextState = app.commandStateMachine.state
                .first { it !is CommandUiState.AWAITING_BIOMETRIC }
            if (nextState is CommandUiState.FAILED &&
                nextState.code == "AUTH_ERROR" &&
                nextState.userMessage.startsWith("Biometric confirmation cancelled")
            ) {
                Toast.makeText(
                    this@TileBiometricTrampolineActivity,
                    "${command.label} cancelled.",
                    Toast.LENGTH_SHORT,
                ).show()
            } else if (nextState !is CommandUiState.FAILED) {
                Toast.makeText(
                    this@TileBiometricTrampolineActivity,
                    "${command.label} dispatched…",
                    Toast.LENGTH_SHORT,
                ).show()
            }
            if (!isFinishing) {
                finish()
            }
        }
    }

    companion object {
        const val ACTION_SHORTCUT_LOCK = "${BuildConfig.APPLICATION_ID}.action.SHORTCUT_LOCK"
        const val ACTION_SHORTCUT_UNLOCK = "${BuildConfig.APPLICATION_ID}.action.SHORTCUT_UNLOCK"
        const val ACTION_SHORTCUT_LIGHTS = "${BuildConfig.APPLICATION_ID}.action.SHORTCUT_LIGHTS"

        private const val EXTRA_COMMAND = "extra_command"
        private const val EXTRA_FORCE_BIOMETRIC = "extra_force_biometric"

        fun createIntent(
            context: Context,
            command: VehicleCommand,
            forceBiometric: Boolean = command == VehicleCommand.UNLOCK,
        ): Intent = Intent(context, TileBiometricTrampolineActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS
            putExtra(EXTRA_COMMAND, command.name)
            putExtra(EXTRA_FORCE_BIOMETRIC, forceBiometric)
        }
    }
}

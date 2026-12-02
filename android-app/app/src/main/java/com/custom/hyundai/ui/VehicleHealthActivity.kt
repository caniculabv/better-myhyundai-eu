package com.custom.hyundai.ui

import android.content.res.Configuration
import android.graphics.Color
import android.os.Bundle
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.core.view.updatePadding
import com.custom.hyundai.BetterHyundaiApp
import com.custom.hyundai.R
import com.custom.hyundai.databinding.ActivityVehicleHealthBinding
import com.custom.hyundai.v2.RoutineActionReceiver
import java.util.Locale
import kotlin.math.roundToInt

/**
 * Displays parsed cluster diagnostics, warning lights, maintenance countdown,
 * 4-corner tire pressures, full door/window/trunk/hood matrix, and Samsung Modes & Routines intents.
 */
class VehicleHealthActivity : AppCompatActivity() {

    private lateinit var binding: ActivityVehicleHealthBinding
    private val app by lazy { application as BetterHyundaiApp }

    override fun onCreate(savedInstanceState: Bundle?) {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        window.statusBarColor = Color.TRANSPARENT
        window.navigationBarColor = Color.TRANSPARENT
        val isNight = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES
        WindowInsetsControllerCompat(window, window.decorView).apply {
            isAppearanceLightStatusBars = !isNight
            isAppearanceLightNavigationBars = !isNight
        }
        super.onCreate(savedInstanceState)
        binding = ActivityVehicleHealthBinding.inflate(layoutInflater)
        setContentView(binding.root)

        val dp8 = (8 * resources.displayMetrics.density).roundToInt()
        val dp14 = (14 * resources.displayMetrics.density).roundToInt()
        val dp18 = (18 * resources.displayMetrics.density).roundToInt()
        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { _, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            binding.healthRootContent.updatePadding(
                left = bars.left + dp18,
                top = bars.top + dp8,
                right = bars.right + dp18,
                bottom = bars.bottom + dp14,
            )
            insets
        }

        binding.btnBack.setOnClickListener { finish() }
        renderCachedHealth()
    }

    private fun renderCachedHealth() {
        val snap = app.snapshotCache.readSync()
        if (snap == null) {
            binding.tvHealthHeadline.text = "No cached telemetry yet"
            binding.tvHealthHeadline.setTextColor(ContextCompat.getColor(this, R.color.text_secondary))
            binding.tvHealthDetails.text = "Sync cached telemetry from the Dashboard first."
            binding.tvTireCornersGrid.text = "--"
            binding.tvAperturesMatrix.text = "--"
        } else {
            val warnings = snap.diagnostics.activeWarnings(
                battery12VWarning = snap.battery12V.warning,
                tiresLowWarning = snap.tires.lowPressureWarning,
            )
            if (warnings.isEmpty()) {
                binding.tvHealthHeadline.text = "All systems OK"
                binding.tvHealthHeadline.setTextColor(ContextCompat.getColor(this, R.color.sky_cyan))
            } else {
                binding.tvHealthHeadline.text = "${warnings.size} Warning${if (warnings.size > 1) "s" else ""} Active"
                binding.tvHealthHeadline.setTextColor(ContextCompat.getColor(this, R.color.status_danger))
            }

            val batStr = snap.battery12V.socPercent?.let { "12V Battery: $it%" } ?: "12V Battery: --"
            val washerStr = "Washer fluid: ${if (snap.diagnostics.lowWasherFluid) "LOW" else "OK"}"
            val absStr = "ABS / ESC: ${if (snap.diagnostics.absWarning) "WARNING" else "OK"}"
            val engineStr = "Powertrain: ${if (snap.diagnostics.engineWarning) "WARNING" else "OK"}"
            val keyStr = "Smart key battery: ${if (snap.diagnostics.smartKeyBatteryWarning) "LOW" else "OK"}"
            val maintParts = listOfNotNull(
                snap.diagnostics.maintenanceRemainingDays?.let { "$it days" },
                snap.diagnostics.maintenanceRemainingKm?.let { "${it.roundToInt()} km" },
            )
            val maintStr = if (maintParts.isNotEmpty()) {
                "Next service: ${maintParts.joinToString(" / ")}"
            } else {
                "Next service: --"
            }

            binding.tvHealthDetails.text = buildString {
                if (warnings.isNotEmpty()) {
                    appendLine(warnings.joinToString("\n• ", prefix = "• "))
                    appendLine()
                }
                appendLine("$engineStr • $absStr")
                appendLine("$washerStr • $keyStr")
                appendLine(batStr)
                append(maintStr)
            }

            fun fmtBar(v: Double?, warn: Boolean): String {
                val bar = v?.let { String.format(Locale.US, "%.2f bar", it) } ?: "-- bar"
                return if (warn) "$bar (!)" else bar
            }
            binding.tvTireCornersGrid.text = buildString {
                appendLine("Front Left : ${fmtBar(snap.tires.frontLeftBar, snap.diagnostics.tirePressureLowFl)}")
                appendLine("Front Right: ${fmtBar(snap.tires.frontRightBar, snap.diagnostics.tirePressureLowFr)}")
                appendLine("Rear Left  : ${fmtBar(snap.tires.rearLeftBar, snap.diagnostics.tirePressureLowRl)}")
                append("Rear Right : ${fmtBar(snap.tires.rearRightBar, snap.diagnostics.tirePressureLowRr)}")
            }

            fun stateLabel(open: Boolean?): String = when (open) {
                true -> "OPEN"
                false -> "Closed"
                null -> "--"
            }
            binding.tvAperturesMatrix.text = buildString {
                appendLine("Lock: ${if (snap.doors.locked == true) "Locked" else if (snap.doors.locked == false) "Unlocked" else "--"}")
                appendLine("Doors: FL ${stateLabel(snap.doors.frontLeftOpen)} | FR ${stateLabel(snap.doors.frontRightOpen)} | RL ${stateLabel(snap.doors.rearLeftOpen)} | RR ${stateLabel(snap.doors.rearRightOpen)}")
                appendLine("Body: Trunk ${stateLabel(snap.doors.trunkOpen)} | Hood ${stateLabel(snap.doors.hoodOpen)}")
                append("Windows: FL ${stateLabel(snap.windows.frontLeftOpen)} | FR ${stateLabel(snap.windows.frontRightOpen)} | RL ${stateLabel(snap.windows.rearLeftOpen)} | RR ${stateLabel(snap.windows.rearRightOpen)}")
            }
        }

        binding.tvRoutineIntents.text = buildString {
            appendLine("Package: $packageName")
            appendLine("Sync Cache: ${RoutineActionReceiver.ACTION_SYNC_CACHE}")
            append("Auto-Lock: ${RoutineActionReceiver.ACTION_LOCK_CAR}")
        }
    }
}

package com.custom.hyundai.ui

import android.content.Intent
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
import androidx.lifecycle.lifecycleScope
import com.custom.hyundai.BetterHyundaiApp
import com.custom.hyundai.R
import com.custom.hyundai.databinding.ActivityVehicleHealthBinding
import com.custom.hyundai.v2.RoutineActionReceiver
import kotlinx.coroutines.launch
import java.util.Locale
import kotlin.math.roundToInt

/**
 * Displays categorized Material 3 Vehicle Status cards: Odometer, Doors & Locks, Windows,
 * Tire Pressure, 12V Battery & Fuel, System Diagnostics, and Samsung Modes & Routines intents.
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
        binding.cardHealthOdometer.setOnClickListener {
            startActivity(Intent(this, TripsActivity::class.java))
        }
        renderCachedHealth()
    }

    private fun renderCachedHealth() {
        val snap = app.snapshotCache.readSync()
        val prefs = getSharedPreferences("vehicle_health_prefs", MODE_PRIVATE)
        val extraOdo = intent.getDoubleExtra("extra_odometer_km", -1.0).takeIf { it > 0.0 }
        val snapOdo = snap?.powertrain?.odometerKm?.takeIf { it > 0.0 }
        val savedOdo = prefs.getFloat("last_odometer_km", -1f).toDouble().takeIf { it > 0.0 }
        val effectiveOdo = snapOdo ?: extraOdo ?: savedOdo
        if (effectiveOdo != null) {
            prefs.edit().putFloat("last_odometer_km", effectiveOdo.toFloat()).apply()
            binding.tvOdometerValue.text = String.format(Locale.US, "%,d km", effectiveOdo.roundToInt())
        } else {
            binding.tvOdometerValue.text = "-- km (fetching...)"
            lifecycleScope.launch {
                runCatching {
                    app.telematicsRepository.fetchFallbackOdometerKm()
                }.onSuccess { fetched ->
                    if (fetched != null && fetched > 0.0) {
                        prefs.edit().putFloat("last_odometer_km", fetched.toFloat()).apply()
                        binding.tvOdometerValue.text = String.format(Locale.US, "%,d km", fetched.roundToInt())
                    } else {
                        binding.tvOdometerValue.text = "-- km (not in SPA/trip)"
                    }
                }.onFailure { err ->
                    val tag = (err.message ?: err::class.java.simpleName).take(24)
                    binding.tvOdometerValue.text = "-- km ($tag)"
                }
            }
        }

        if (snap == null) {
            binding.tvDoorsHeadline.text = "--"
            binding.tvDoorsDetails.text = "Sync cached telemetry from Dashboard."
            binding.tvWindowsHeadline.text = "--"
            binding.tvWindowsDetails.text = "--"
            binding.tvTiresHeadline.text = "--"
            binding.tvTireCornersGrid.text = "--"
            binding.tvBatteryFuelHeadline.text = "--"
            binding.tvBatteryFuelDetails.text = "--"
            binding.tvHealthHeadline.text = "No cached telemetry yet"
            binding.tvHealthHeadline.setTextColor(ContextCompat.getColor(this, R.color.text_secondary))
            binding.tvHealthDetails.text = "Sync cached telemetry from the Dashboard first."
        } else {
            fun stateLabel(open: Boolean?): String = when (open) {
                true -> "OPEN"
                false -> "Closed"
                null -> "--"
            }

            // 2. Doors & Locks
            val anyDoorOpen = listOf(
                snap.doors.frontLeftOpen,
                snap.doors.frontRightOpen,
                snap.doors.rearLeftOpen,
                snap.doors.rearRightOpen,
                snap.doors.trunkOpen,
                snap.doors.hoodOpen,
            ).any { it == true }
            val lockText = when (snap.doors.locked) {
                true -> "Locked"
                false -> "Unlocked"
                null -> "Unknown"
            }
            binding.tvDoorsHeadline.text = if (anyDoorOpen) "$lockText · Door/Body open" else "$lockText · All closed"
            binding.tvDoorsHeadline.setTextColor(
                ContextCompat.getColor(
                    this,
                    if (snap.doors.locked == false || anyDoorOpen) R.color.status_unlocked else R.color.sky_cyan,
                )
            )
            binding.ivDoorsCardIcon.setImageResource(
                if (snap.doors.locked == false) R.drawable.ic_tile_unlock else R.drawable.ic_tile_lock
            )
            binding.ivDoorsCardIcon.setColorFilter(
                ContextCompat.getColor(
                    this,
                    if (snap.doors.locked == false || anyDoorOpen) R.color.status_unlocked else R.color.sky_cyan,
                )
            )
            binding.tvDoorsDetails.text = buildString {
                appendLine("Doors: FL ${stateLabel(snap.doors.frontLeftOpen)} · FR ${stateLabel(snap.doors.frontRightOpen)} · RL ${stateLabel(snap.doors.rearLeftOpen)} · RR ${stateLabel(snap.doors.rearRightOpen)}")
                append("Trunk: ${stateLabel(snap.doors.trunkOpen)} · Hood: ${stateLabel(snap.doors.hoodOpen)}")
            }

            // 3. Windows
            val openWindows = listOfNotNull(
                if (snap.windows.frontLeftOpen == true) "Front Left" else null,
                if (snap.windows.frontRightOpen == true) "Front Right" else null,
                if (snap.windows.rearLeftOpen == true) "Rear Left" else null,
                if (snap.windows.rearRightOpen == true) "Rear Right" else null,
            )
            binding.tvWindowsHeadline.text = when {
                openWindows.size == 4 -> "All windows open / vented"
                openWindows.isNotEmpty() -> "${openWindows.joinToString(", ")} open"
                else -> "All windows closed"
            }
            binding.tvWindowsHeadline.setTextColor(
                ContextCompat.getColor(
                    this,
                    if (openWindows.isNotEmpty()) R.color.status_unlocked else R.color.text_primary,
                )
            )
            binding.ivWindowsCardIcon.setColorFilter(
                ContextCompat.getColor(
                    this,
                    if (openWindows.isNotEmpty()) R.color.status_unlocked else R.color.sky_cyan,
                )
            )
            binding.tvWindowsDetails.text =
                "FL ${stateLabel(snap.windows.frontLeftOpen)} · FR ${stateLabel(snap.windows.frontRightOpen)} · RL ${stateLabel(snap.windows.rearLeftOpen)} · RR ${stateLabel(snap.windows.rearRightOpen)}"

            // 4. Tire Pressure
            val pressures = listOfNotNull(
                snap.tires.frontLeftBar,
                snap.tires.frontRightBar,
                snap.tires.rearLeftBar,
                snap.tires.rearRightBar,
            )
            binding.tvTiresHeadline.text = when {
                snap.tires.lowPressureWarning -> "Low Tire Pressure Warning"
                pressures.isNotEmpty() -> String.format(Locale.US, "Normal · %.1f bar avg", pressures.average())
                else -> "Normal (Last drive)"
            }
            binding.tvTiresHeadline.setTextColor(
                ContextCompat.getColor(
                    this,
                    if (snap.tires.lowPressureWarning) R.color.status_danger else R.color.text_primary,
                )
            )
            fun fmtBar(v: Double?, warn: Boolean): String {
                val bar = v?.let { String.format(Locale.US, "%.2f bar", it) } ?: "-- bar"
                return if (warn) "$bar (!)" else bar
            }
            binding.tvTireCornersGrid.text = buildString {
                appendLine("FL: ${fmtBar(snap.tires.frontLeftBar, snap.diagnostics.tirePressureLowFl)}  |  FR: ${fmtBar(snap.tires.frontRightBar, snap.diagnostics.tirePressureLowFr)}")
                append("RL: ${fmtBar(snap.tires.rearLeftBar, snap.diagnostics.tirePressureLowRl)}  |  RR: ${fmtBar(snap.tires.rearRightBar, snap.diagnostics.tirePressureLowRr)}")
            }

            // 5. 12V Battery & Fuel
            val batStr = snap.battery12V.socPercent?.let { "$it%" } ?: "--%"
            val fuelStr = snap.powertrain.fuelLevelPercent?.let { "${it.roundToInt()}%" } ?: "--%"
            val rangeStr = snap.powertrain.fuelRangeKm?.let { "${it.roundToInt()} km" } ?: "-- km"
            binding.tvBatteryFuelHeadline.text = "12V $batStr · Fuel $fuelStr"
            binding.tvBatteryFuelDetails.text = "Estimated range: $rangeStr"

            // 6. System Diagnostics
            val warnings = snap.diagnostics.activeWarnings(
                battery12VWarning = snap.battery12V.warning,
                tiresLowWarning = snap.tires.lowPressureWarning,
            )
            if (warnings.isEmpty()) {
                binding.tvHealthHeadline.text = "All systems OK"
                binding.tvHealthHeadline.setTextColor(Color.parseColor("#22C55E"))
                binding.ivDiagnosticsIcon.setColorFilter(Color.parseColor("#22C55E"))
            } else {
                binding.tvHealthHeadline.text = "${warnings.size} Warning${if (warnings.size > 1) "s" else ""} Active"
                binding.tvHealthHeadline.setTextColor(ContextCompat.getColor(this, R.color.status_danger))
                binding.ivDiagnosticsIcon.setColorFilter(ContextCompat.getColor(this, R.color.status_danger))
            }

            val washerStr = "Washer fluid: ${if (snap.diagnostics.lowWasherFluid) "LOW" else "OK"}"
            val absStr = "ABS/ESC: ${if (snap.diagnostics.absWarning) "WARNING" else "OK"}"
            val engineStr = "Powertrain: ${if (snap.diagnostics.engineWarning) "WARNING" else "OK"}"
            val keyStr = "Key battery: ${if (snap.diagnostics.smartKeyBatteryWarning) "LOW" else "OK"}"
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
                }
                appendLine("$engineStr · $absStr")
                appendLine("$washerStr · $keyStr")
                append(maintStr)
            }
        }

        binding.tvRoutineIntents.text = buildString {
            appendLine("Package: $packageName")
            appendLine("Sync Cache: ${RoutineActionReceiver.ACTION_SYNC_CACHE}")
            append("Auto-Lock: ${RoutineActionReceiver.ACTION_LOCK_CAR}")
        }
    }
}

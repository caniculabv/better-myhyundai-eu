package com.custom.hyundai.widget

import com.custom.hyundai.domain.VehicleSnapshot
import java.time.Clock
import java.time.Duration
import java.time.Instant
import kotlin.math.roundToInt

enum class WidgetLockState {
    LOCKED,
    UNLOCKED,
    UNKNOWN,
}

enum class BatterySeverity {
    NORMAL,
    AMBER,
    RED,
    UNKNOWN,
}

data class FormattedWidgetState(
    val nickname: String,
    val lockLabel: String,
    val lockState: WidgetLockState,
    val fuelText: String,
    val batteryText: String,
    val batterySeverity: BatterySeverity,
    val relativeUpdatedText: String,
    val lightsButtonLabel: String = "Lights",
)

/**
 * Pure JVM formatter translating [VehicleSnapshot] into home-screen widget display values
 * and 12V auxiliary battery color severity thresholds (`<70%` red, `<75%` amber).
 */
object WidgetSnapshotFormatter {

    fun format(
        snapshot: VehicleSnapshot?,
        clock: Clock = Clock.systemUTC(),
    ): FormattedWidgetState {
        if (snapshot == null) {
            return FormattedWidgetState(
                nickname = "Hyundai Tucson",
                lockLabel = "UNKNOWN",
                lockState = WidgetLockState.UNKNOWN,
                fuelText = "Fuel -- • -- km",
                batteryText = "12V --%",
                batterySeverity = BatterySeverity.UNKNOWN,
                relativeUpdatedText = "Tap Sync to load cached telemetry",
                lightsButtonLabel = "Lights",
            )
        }

        val lockState = when (snapshot.doors.locked) {
            true -> WidgetLockState.LOCKED
            false -> WidgetLockState.UNLOCKED
            null -> WidgetLockState.UNKNOWN
        }
        val lockLabel = when (lockState) {
            WidgetLockState.LOCKED -> "LOCKED"
            WidgetLockState.UNLOCKED -> "UNLOCKED"
            WidgetLockState.UNKNOWN -> "UNKNOWN"
        }

        val fuelPart = snapshot.powertrain.fuelLevelPercent?.let { "Fuel ${it.roundToInt()}%" }
            ?: snapshot.powertrain.evBatteryPercent?.let { "EV $it%" }
            ?: "Fuel --%"
        val rangePart = snapshot.powertrain.fuelRangeKm?.let { "${it.roundToInt()} km" } ?: "-- km"

        val soc = snapshot.battery12V.socPercent
        val batteryText = soc?.let { "12V $it%" } ?: "12V --%"
        val batterySeverity = when {
            soc == null -> BatterySeverity.UNKNOWN
            soc < 70 -> BatterySeverity.RED
            soc < 75 -> BatterySeverity.AMBER
            else -> BatterySeverity.NORMAL
        }

        return FormattedWidgetState(
            nickname = snapshot.nickname.ifBlank { "Hyundai Tucson" },
            lockLabel = lockLabel,
            lockState = lockState,
            fuelText = "$fuelPart • $rangePart",
            batteryText = batteryText,
            batterySeverity = batterySeverity,
            relativeUpdatedText = formatRelativeTime(snapshot.lastUpdatedAt, clock),
            lightsButtonLabel = "Lights",
        )
    }

    fun formatRelativeTime(
        lastUpdatedIso: String?,
        clock: Clock = Clock.systemUTC(),
    ): String {
        if (lastUpdatedIso.isNullOrBlank()) return "Updated --"
        val instant = runCatching { Instant.parse(lastUpdatedIso) }.getOrNull()
            ?: return "Updated $lastUpdatedIso"
        val seconds = Duration.between(instant, clock.instant()).seconds.coerceAtLeast(0L)
        return when {
            seconds < 60L -> "Updated just now"
            seconds < 3_600L -> "Updated ${seconds / 60L}m ago"
            seconds < 86_400L -> "Updated ${seconds / 3_600L}h ago"
            else -> "Updated ${seconds / 86_400L}d ago"
        }
    }
}

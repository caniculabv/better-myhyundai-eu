package com.custom.hyundai.domain

import kotlinx.serialization.Serializable

@Serializable
data class VehicleSnapshot(
    val vehicleId: String,
    val nickname: String,
    val lastUpdatedAt: String? = null,
    val fetchedAt: String,
    val isCached: Boolean,
    val doors: DoorsStatus,
    val windows: WindowsStatus,
    val powertrain: PowertrainStatus,
    val battery12V: Battery12VStatus,
    val tires: TiresStatus,
    val climate: ClimateStatus,
    val location: LocationStatus,
    val quota: QuotaStatus,
    val diagnostics: VehicleDiagnostics = VehicleDiagnostics(),
    val driverProfile: DriverProfileStatus = DriverProfileStatus(),
)

enum class WindowAction {
    VENT,
    OPEN,
    CLOSE,
}

@Serializable
enum class DriverProfileSlot {
    DRIVER_1,
    DRIVER_2,
    GUEST,
    VALET,
    UNKNOWN,
}

@Serializable
data class DriverProfileStatus(
    val slot: DriverProfileSlot = DriverProfileSlot.UNKNOWN,
    val cloudName: String? = null,
    val valetModeActive: Boolean = false,
    val speedKmh: Double? = null,
)

@Serializable
data class CcncSoftwareInfo(
    val firmwareVersion: String? = null,
    val mapVersion: String? = null,
    val otaAvailable: Boolean = false,
)

@Serializable
data class VehicleDiagnostics(
    val engineWarning: Boolean = false,
    val absWarning: Boolean = false,
    val lowWasherFluid: Boolean = false,
    val brakeFluidWarning: Boolean = false,
    val smartKeyBatteryWarning: Boolean = false,
    val fuelLowWarning: Boolean = false,
    val lampWarning: Boolean = false,
    val tirePressureLowFl: Boolean = false,
    val tirePressureLowFr: Boolean = false,
    val tirePressureLowRl: Boolean = false,
    val tirePressureLowRr: Boolean = false,
    val maintenanceRemainingDays: Int? = null,
    val maintenanceRemainingKm: Double? = null,
) {
    fun activeWarnings(battery12VWarning: Boolean, tiresLowWarning: Boolean): List<String> = buildList {
        if (engineWarning) add("Engine / Powertrain warning light")
        if (absWarning) add("ABS / ESC stability warning")
        if (brakeFluidWarning) add("Low brake fluid alert")
        if (lowWasherFluid) add("Low windshield washer fluid")
        if (smartKeyBatteryWarning) add("Smart key fob battery low")
        if (fuelLowWarning) add("Low fuel reserve warning")
        if (lampWarning) add("Exterior bulb / lamp fault")
        if (battery12VWarning) add("12V auxiliary battery low or warning")
        val corners = buildList {
            if (tirePressureLowFl) add("Front Left")
            if (tirePressureLowFr) add("Front Right")
            if (tirePressureLowRl) add("Rear Left")
            if (tirePressureLowRr) add("Rear Right")
        }
        if (corners.isNotEmpty()) {
            add("Low tire pressure: ${corners.joinToString(", ")}")
        } else if (tiresLowWarning) {
            add("Tire pressure low (TPMS warning)")
        }
    }
}

@Serializable
data class DoorsStatus(
    val locked: Boolean? = null,
    val frontLeftOpen: Boolean? = null,
    val frontRightOpen: Boolean? = null,
    val rearLeftOpen: Boolean? = null,
    val rearRightOpen: Boolean? = null,
    val trunkOpen: Boolean? = null,
    val hoodOpen: Boolean? = null,
)

@Serializable
data class WindowsStatus(
    val frontLeftOpen: Boolean? = null,
    val frontRightOpen: Boolean? = null,
    val rearLeftOpen: Boolean? = null,
    val rearRightOpen: Boolean? = null,
)

@Serializable
data class PowertrainStatus(
    val engineRunning: Boolean? = null,
    val fuelLevelPercent: Double? = null,
    val fuelRangeKm: Double? = null,
    val evBatteryPercent: Int? = null,
    val odometerKm: Double? = null,
)

@Serializable
data class Battery12VStatus(
    val socPercent: Int? = null,
    val warning: Boolean = false,
)

@Serializable
data class TiresStatus(
    val frontLeftBar: Double? = null,
    val frontRightBar: Double? = null,
    val rearLeftBar: Double? = null,
    val rearRightBar: Double? = null,
    val lowPressureWarning: Boolean = false,
    val measuredAt: String? = null,
)

@Serializable
data class ClimateStatus(
    val airCtrlOn: Boolean = false,
    val defrostOn: Boolean = false,
    val rearWindowHeatingOn: Boolean = false,
    val targetTempC: Double? = null,
)

@Serializable
data class LocationStatus(
    val latitude: Double? = null,
    val longitude: Double? = null,
    val updatedAt: String? = null,
)

@Serializable
data class QuotaStatus(
    val wakeupsUsedToday: Int,
    val wakeupsDailyLimit: Int,
    val nextWakeupAllowedAt: String? = null,
)

@Serializable
data class VehicleSummary(
    val vehicleId: String,
    val nickname: String,
    val model: String? = null,
    val year: Int? = null,
    val ccuCcs2ProtocolSupport: Int = 0,
    val engineType: String? = null,
)

/**
 * EU CCS2 remote climate / defrost is gated to EV/PHEV vehicles unless explicitly overridden
 * in Settings (`show_climate_controls`).
 */
fun VehicleSnapshot?.shouldShowClimateControls(showOverride: Boolean): Boolean =
    showOverride || this?.powertrain?.evBatteryPercent != null

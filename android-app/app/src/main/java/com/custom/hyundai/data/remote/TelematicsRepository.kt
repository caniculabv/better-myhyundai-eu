package com.custom.hyundai.data.remote

import com.custom.hyundai.domain.CcncSoftwareInfo
import com.custom.hyundai.domain.DriverProfileStatus
import com.custom.hyundai.domain.MonthlyTripSummary
import com.custom.hyundai.domain.VehicleSnapshot
import com.custom.hyundai.domain.VehicleSummary
import com.custom.hyundai.domain.WindowAction

data class ControlTokenResult(
    val controlToken: String,
    val expiresAtEpochMs: Long,
)

enum class CommandPollResult {
    PENDING,
    SUCCESS,
    FAILED,
    TIMEOUT,
}

/**
 * Repository contract for EU vehicle telemetry and remote commands.
 */
interface TelematicsRepository {
    suspend fun discoverVehicles(): List<VehicleSummary>
    suspend fun getCachedStatus(vehicleId: String? = null): VehicleSnapshot
    suspend fun forceRefresh(vehicleId: String? = null): VehicleSnapshot

    suspend fun verifyPin(pin: String): ControlTokenResult
    suspend fun lockDoors(controlToken: String, vehicleId: String? = null): String
    suspend fun unlockDoors(controlToken: String, vehicleId: String? = null): String
    suspend fun startDefrost(controlToken: String, vehicleId: String? = null): String
    suspend fun stopClimate(controlToken: String, vehicleId: String? = null): String
    suspend fun flashHazardLights(controlToken: String, vehicleId: String? = null): String
    suspend fun flashHornAndLights(controlToken: String, vehicleId: String? = null): String
    suspend fun closeWindows(controlToken: String, vehicleId: String? = null): String
    suspend fun openWindows(controlToken: String, vehicleId: String? = null): String
    suspend fun controlWindows(
        controlToken: String,
        action: WindowAction,
        vehicleId: String? = null,
    ): String = if (action == WindowAction.CLOSE) {
        closeWindows(controlToken, vehicleId)
    } else {
        openWindows(controlToken, vehicleId)
    }
    suspend fun fetchCcncSoftwareVersion(vehicleId: String? = null): CcncSoftwareInfo? = null
    suspend fun fetchValetAndProfileState(vehicleId: String? = null): DriverProfileStatus? = null
    suspend fun getDrivingHistory(
        yearMonth: String,
        dayYyyyMmDd: String? = null,
        vehicleId: String? = null,
    ): MonthlyTripSummary
    suspend fun sendPoiToVehicle(
        name: String,
        latitude: Double,
        longitude: Double,
        address: String? = null,
        vehicleId: String? = null,
    ): String
    suspend fun pollCommandStatus(actionId: String, vehicleId: String? = null): CommandPollResult

    suspend fun fetchFallbackOdometerKm(vehicleId: String? = null): Double? = null
}

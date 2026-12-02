package com.custom.hyundai.worker

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import com.custom.hyundai.BetterHyundaiApp
import com.custom.hyundai.data.auth.CredentialStore
import com.custom.hyundai.data.remote.TelematicsRepository
import com.custom.hyundai.domain.CcncSoftwareInfo
import com.custom.hyundai.domain.DriverProfileSlot
import com.custom.hyundai.domain.VehicleSnapshot
import com.custom.hyundai.notifications.NotificationHelper
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.ZonedDateTime
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

interface WatchdogAlertStateStore {
    fun getLastUnlockedAlertTimestamp(): String?
    fun setLastUnlockedAlertTimestamp(timestamp: String?)
    fun isLowBatteryAlertActive(): Boolean
    fun setLowBatteryAlertActive(active: Boolean)

    fun getCcncFirmwareVersion(): String? = null
    fun setCcncFirmwareVersion(version: String?) {}
    fun getCcncMapVersion(): String? = null
    fun setCcncMapVersion(version: String?) {}
    fun isCcncOtaAvailable(): Boolean = false
    fun setCcncOtaAvailable(available: Boolean) {}

    fun isValetAlertEnabled(): Boolean = true
    fun getValetGeofenceRadiusMeters(): Int = 0
    fun getValetMaxSpeedKmh(): Int = 0
    fun getValetAnchorLat(): Double? = null
    fun getValetAnchorLon(): Double? = null
    fun getLastValetAlertSignature(): String? = null
    fun setLastValetAlertSignature(sig: String?) {}
}

class CredentialWatchdogAlertStore(
    private val credentialStore: CredentialStore,
) : WatchdogAlertStateStore {
    override fun getLastUnlockedAlertTimestamp(): String? =
        credentialStore.getLastUnlockedAlertTimestamp()

    override fun setLastUnlockedAlertTimestamp(timestamp: String?) =
        credentialStore.setLastUnlockedAlertTimestamp(timestamp)

    override fun isLowBatteryAlertActive(): Boolean =
        credentialStore.isLowBatteryAlertActive()

    override fun setLowBatteryAlertActive(active: Boolean) =
        credentialStore.setLowBatteryAlertActive(active)

    override fun getCcncFirmwareVersion(): String? =
        credentialStore.getCcncFirmwareVersion()

    override fun setCcncFirmwareVersion(version: String?) =
        credentialStore.setCcncFirmwareVersion(version)

    override fun getCcncMapVersion(): String? =
        credentialStore.getCcncMapVersion()

    override fun setCcncMapVersion(version: String?) =
        credentialStore.setCcncMapVersion(version)

    override fun isCcncOtaAvailable(): Boolean =
        credentialStore.isCcncOtaAvailable()

    override fun setCcncOtaAvailable(available: Boolean) =
        credentialStore.setCcncOtaAvailable(available)

    override fun isValetAlertEnabled(): Boolean =
        credentialStore.isValetAlertEnabled()

    override fun getValetGeofenceRadiusMeters(): Int =
        credentialStore.getValetGeofenceRadiusMeters()

    override fun getValetMaxSpeedKmh(): Int =
        credentialStore.getValetMaxSpeedKmh()

    override fun getValetAnchorLat(): Double? =
        credentialStore.getValetAnchorLat()

    override fun getValetAnchorLon(): Double? =
        credentialStore.getValetAnchorLon()

    override fun getLastValetAlertSignature(): String? =
        credentialStore.getLastValetAlertSignature()

    override fun setLastValetAlertSignature(sig: String?) =
        credentialStore.setLastValetAlertSignature(sig)
}

fun interface WatchdogNotifier {
    fun notify(notificationId: Int, title: String, message: String)
}

/**
 * Pure JVM-testable watchdog evaluator inspecting cached telemetry ONLY.
 * Never triggers live vehicle wake-ups.
 */
class WatchdogEvaluator(
    private val repository: TelematicsRepository,
    private val alertStore: WatchdogAlertStateStore,
    private val notifier: WatchdogNotifier,
    private val clock: Clock = Clock.systemUTC(),
    private val zoneId: ZoneId = ZoneId.systemDefault(),
) {
    suspend fun runOnce(): VehicleSnapshot {
        // Hard safety rule: ONLY call cached endpoints — NEVER call forceRefresh().
        val rawSnapshot = repository.getCachedStatus()
        val snapshot = if (rawSnapshot.driverProfile.slot == DriverProfileSlot.UNKNOWN &&
            !rawSnapshot.driverProfile.valetModeActive
        ) {
            val extraProfile = runCatching { repository.fetchValetAndProfileState() }.getOrNull()
            if (extraProfile != null) rawSnapshot.copy(driverProfile = extraProfile) else rawSnapshot
        } else {
            rawSnapshot
        }
        evaluateSnapshot(snapshot)
        runCatching { repository.fetchCcncSoftwareVersion() }.getOrNull()?.let(::evaluateCcncSoftware)
        return snapshot
    }

    fun evaluateSnapshot(snapshot: VehicleSnapshot) {
        evaluateNightUnlocked(snapshot)
        evaluateLow12VBattery(snapshot)
        evaluateValetAndGuestAlerts(snapshot)
    }

    fun evaluateCcncSoftware(info: CcncSoftwareInfo) {
        val prevFirmware = alertStore.getCcncFirmwareVersion()
        val prevOta = alertStore.isCcncOtaAvailable()

        if (info.otaAvailable && !prevOta) {
            val buildSuffix = info.firmwareVersion?.let { " ($it)" }.orEmpty()
            notifier.notify(
                notificationId = NotificationHelper.NOTIF_ID_OTA_UPDATE,
                title = "Tucson ccNC Update Ready",
                message = "A new infotainment OTA update is ready to install$buildSuffix.",
            )
        } else if (prevFirmware != null && info.firmwareVersion != null && info.firmwareVersion != prevFirmware) {
            notifier.notify(
                notificationId = NotificationHelper.NOTIF_ID_OTA_UPDATE,
                title = "Tucson ccNC Updated",
                message = "Infotainment software updated to ${info.firmwareVersion}.",
            )
        }

        if (info.firmwareVersion != null) {
            alertStore.setCcncFirmwareVersion(info.firmwareVersion)
        }
        if (info.mapVersion != null) {
            alertStore.setCcncMapVersion(info.mapVersion)
        }
        alertStore.setCcncOtaAvailable(info.otaAvailable)
    }

    fun evaluateValetAndGuestAlerts(snapshot: VehicleSnapshot) {
        if (!alertStore.isValetAlertEnabled()) return
        val profile = snapshot.driverProfile
        val isRestricted = profile.valetModeActive ||
            profile.slot == DriverProfileSlot.VALET ||
            profile.slot == DriverProfileSlot.GUEST

        if (!isRestricted) {
            if (alertStore.getLastValetAlertSignature() != null) {
                alertStore.setLastValetAlertSignature(null)
            }
            return
        }

        val modeLabel = if (profile.valetModeActive || profile.slot == DriverProfileSlot.VALET) {
            "Valet Mode"
        } else {
            "Guest Profile"
        }

        val issues = mutableListOf<String>()
        val maxSpeed = alertStore.getValetMaxSpeedKmh()
        if (maxSpeed > 0 && profile.speedKmh != null && profile.speedKmh > maxSpeed) {
            issues.add("Speed ${profile.speedKmh.roundToInt()} km/h exceeds $maxSpeed km/h limit")
        }

        val geofenceRadius = alertStore.getValetGeofenceRadiusMeters()
        val anchorLat = alertStore.getValetAnchorLat()
        val anchorLon = alertStore.getValetAnchorLon()
        val carLat = snapshot.location.latitude
        val carLon = snapshot.location.longitude
        if (geofenceRadius > 0 && anchorLat != null && anchorLon != null && carLat != null && carLon != null) {
            val distM = haversineMeters(anchorLat, anchorLon, carLat, carLon).roundToInt()
            if (distM > geofenceRadius) {
                issues.add("Vehicle is ${distM}m outside ${geofenceRadius}m geofence")
            }
        }

        val summary = if (issues.isNotEmpty()) {
            "$modeLabel active: ${issues.joinToString(" • ")}"
        } else {
            "$modeLabel active on ${snapshot.nickname}."
        }
        val signature = "$modeLabel|${issues.joinToString(",")}"
        if (alertStore.getLastValetAlertSignature() == signature) return

        notifier.notify(
            notificationId = NotificationHelper.NOTIF_ID_VALET_ALERT,
            title = "Tucson Valet Alert",
            message = summary,
        )
        alertStore.setLastValetAlertSignature(signature)
    }

    private fun haversineMeters(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
        val r = 6_371_000.0
        val dLat = Math.toRadians(lat2 - lat1)
        val dLon = Math.toRadians(lon2 - lon1)
        val a = sin(dLat / 2) * sin(dLat / 2) +
            cos(Math.toRadians(lat1)) * cos(Math.toRadians(lat2)) *
            sin(dLon / 2) * sin(dLon / 2)
        return 2.0 * r * atan2(sqrt(a), sqrt(1.0 - a))
    }

    private fun evaluateNightUnlocked(snapshot: VehicleSnapshot) {
        if (snapshot.doors.locked != false) return
        val updatedRaw = snapshot.lastUpdatedAt ?: return
        val updatedInstant = runCatching { Instant.parse(updatedRaw) }.getOrNull() ?: return

        val nowInstant = clock.instant()
        val sixHoursAgo = nowInstant.minus(Duration.ofHours(6))
        if (updatedInstant.isBefore(sixHoursAgo)) return

        val localHour = ZonedDateTime.ofInstant(nowInstant, zoneId).hour
        val isNightWindow = localHour >= 21 || localHour < 7
        if (!isNightWindow) return

        if (alertStore.getLastUnlockedAlertTimestamp() == updatedRaw) return

        notifier.notify(
            notificationId = NotificationHelper.NOTIF_ID_NIGHT_UNLOCKED,
            title = "Tucson Left Unlocked",
            message = "${snapshot.nickname} reported doors unlocked (cached telemetry $updatedRaw).",
        )
        alertStore.setLastUnlockedAlertTimestamp(updatedRaw)
    }

    private fun evaluateLow12VBattery(snapshot: VehicleSnapshot) {
        val soc = snapshot.battery12V.socPercent ?: return
        if (soc < 70) {
            if (!alertStore.isLowBatteryAlertActive()) {
                notifier.notify(
                    notificationId = NotificationHelper.NOTIF_ID_LOW_12V,
                    title = "Tucson 12V Battery Low: $soc%",
                    message = "${snapshot.nickname} auxiliary 12V battery dropped to $soc%.",
                )
                alertStore.setLowBatteryAlertActive(true)
            }
        } else if (soc > 75 && alertStore.isLowBatteryAlertActive()) {
            alertStore.setLowBatteryAlertActive(false)
        }
    }
}

/**
 * Periodic 2-hour cache-only watchdog alerting on night-time unlocked doors (21:00–07:00)
 * and auxiliary 12V battery drops below 70%.
 */
class BatteryWatchdogWorker(
    appContext: Context,
    params: WorkerParameters,
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        val app = applicationContext as? BetterHyundaiApp ?: return Result.success()
        if (!app.credentialStore.hasRefreshToken()) {
            return Result.success()
        }

        NotificationHelper.ensureChannel(app)
        val evaluator = WatchdogEvaluator(
            repository = app.telematicsRepository,
            alertStore = CredentialWatchdogAlertStore(app.credentialStore),
            notifier = WatchdogNotifier { id, title, msg ->
                NotificationHelper.showAlert(app, id, title, msg)
            },
        )

        return runCatching {
            evaluator.runOnce()
            Result.success()
        }.getOrElse {
            Result.retry()
        }
    }
}

package com.custom.hyundai.domain

import com.custom.hyundai.BuildConfig
import com.custom.hyundai.data.auth.CredentialStore
import com.custom.hyundai.data.local.SnapshotCache
import org.json.JSONArray
import org.json.JSONObject
import java.time.Clock

/**
 * Builds a strictly sanitized diagnostics JSON bundle suitable for sharing via `Intent.ACTION_SEND`.
 * Redacts tokens, PINs, VINs, email, device/vehicle UUIDs, Bluetooth MACs, and exact GPS.
 */
object RedactingDiagnosticsExporter {

    private const val REDACTED = "[REDACTED]"

    fun buildRedactedReport(
        credentialStore: CredentialStore,
        rateLimitGuard: RateLimitGuard,
        snapshotCache: SnapshotCache,
        clock: Clock = Clock.systemUTC(),
    ): String {
        val tokens = credentialStore.getTokens()
        val quota = rateLimitGuard.currentQuota()
        val snapshot = snapshotCache.readSync()

        val identityObj = JSONObject()
            .put("signedIn", credentialStore.hasRefreshToken())
            .put("authFlow", tokens.authFlow.wireValue)
            .put("backendMode", credentialStore.getBackendMode().wireValue)
            .put("ccuCcs2ProtocolSupport", credentialStore.getCcuCcs2Support())
            .put("forceLegacySpa", credentialStore.isForceLegacySpa())
            .put("email", if (credentialStore.getAccountEmail().isNullOrBlank()) JSONObject.NULL else REDACTED)
            .put("deviceId", if (credentialStore.getDeviceId().isNullOrBlank()) JSONObject.NULL else REDACTED)
            .put("vehicleId", if (credentialStore.getVehicleId().isNullOrBlank()) JSONObject.NULL else REDACTED)
            .put("pinConfigured", !credentialStore.getPin().isNullOrBlank())
            .put("customStampSeedConfigured", !credentialStore.getStampSeed().isNullOrBlank())
            .put("accessToken", if (tokens.accessToken.isNullOrBlank()) JSONObject.NULL else REDACTED)
            .put("refreshToken", if (tokens.refreshToken.isNullOrBlank()) JSONObject.NULL else REDACTED)

        val securityObj = JSONObject()
            .put("requireBiometricLock", credentialStore.isBiometricRequiredForLock())
            .put("requireBiometricUnlock", credentialStore.isBiometricRequiredForUnlock())
            .put("requireBiometricClimate", credentialStore.isBiometricRequiredForClimate())
            .put("showClimateControls", credentialStore.isClimateControlsVisible())
            .put("autoLockEnabled", credentialStore.isAutoLockEnabled())
            .put("autoLockDelaySeconds", credentialStore.getAutoLockDelaySeconds())
            .put("autoLockBtConfigured", !credentialStore.getAutoLockBtAddress().isNullOrBlank())
            .put("autoLockBtAddress", if (credentialStore.getAutoLockBtAddress().isNullOrBlank()) JSONObject.NULL else REDACTED)
            .put("autoLockBtName", credentialStore.getAutoLockBtName() ?: JSONObject.NULL)

        val quotaObj = JSONObject()
            .put("wakeupsUsedToday", quota.wakeupsUsedToday)
            .put("wakeupsDailyLimit", quota.wakeupsDailyLimit)
            .put("nextWakeupAllowedAt", quota.nextWakeupAllowedAt ?: JSONObject.NULL)

        val pebblesArray = JSONArray().apply {
            credentialStore.getPebbleOrder().forEach { put(it.key) }
        }

        val snapshotObj = if (snapshot == null) {
            JSONObject.NULL
        } else {
            JSONObject()
                .put("vehicleId", REDACTED)
                .put("nickname", snapshot.nickname)
                .put("lastUpdatedAt", snapshot.lastUpdatedAt ?: JSONObject.NULL)
                .put("fetchedAt", snapshot.fetchedAt)
                .put("isCached", snapshot.isCached)
                .put("locked", snapshot.doors.locked ?: JSONObject.NULL)
                .put("fuelLevelPercent", snapshot.powertrain.fuelLevelPercent ?: JSONObject.NULL)
                .put("fuelRangeKm", snapshot.powertrain.fuelRangeKm ?: JSONObject.NULL)
                .put("evBatteryPercent", snapshot.powertrain.evBatteryPercent ?: JSONObject.NULL)
                .put("odometerKm", snapshot.powertrain.odometerKm ?: JSONObject.NULL)
                .put("battery12VSocPercent", snapshot.battery12V.socPercent ?: JSONObject.NULL)
                .put(
                    "location",
                    JSONObject()
                        .put("latitude", if (snapshot.location.latitude != null) REDACTED else JSONObject.NULL)
                        .put("longitude", if (snapshot.location.longitude != null) REDACTED else JSONObject.NULL)
                        .put("updatedAt", snapshot.location.updatedAt ?: JSONObject.NULL),
                )
        }

        return JSONObject()
            .put("generatedAt", clock.instant().toString())
            .put("appVersion", BuildConfig.VERSION_NAME)
            .put("identity", identityObj)
            .put("securityAndPreferences", securityObj)
            .put("quota", quotaObj)
            .put("pebbleOrder", pebblesArray)
            .put("cachedSnapshot", snapshotObj)
            .toString(2)
    }
}

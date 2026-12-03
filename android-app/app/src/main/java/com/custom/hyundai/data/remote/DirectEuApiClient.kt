package com.custom.hyundai.data.remote

import android.util.Log
import com.custom.hyundai.BuildConfig
import com.custom.hyundai.data.auth.CredentialStore
import com.custom.hyundai.data.auth.EuOAuthManager
import com.custom.hyundai.data.auth.GspaCipher
import com.custom.hyundai.data.auth.StampGenerator
import com.custom.hyundai.data.local.SnapshotCache
import com.custom.hyundai.domain.ApiResponseException
import com.custom.hyundai.domain.AuthenticationException
import com.custom.hyundai.domain.CcncSoftwareInfo
import com.custom.hyundai.domain.DeviceIdInvalidException
import com.custom.hyundai.domain.DriverProfileSlot
import com.custom.hyundai.domain.DriverProfileStatus
import com.custom.hyundai.domain.EuBackendMode
import com.custom.hyundai.domain.MonthlyTripSummary
import com.custom.hyundai.domain.PinVerificationException
import com.custom.hyundai.domain.RateLimitExceededException
import com.custom.hyundai.domain.RateLimitGuard
import com.custom.hyundai.domain.SubscriptionEntitlementException
import com.custom.hyundai.domain.TelemetryParser
import com.custom.hyundai.domain.TripHistoryParser
import com.custom.hyundai.domain.VehicleDeepSleepException
import com.custom.hyundai.domain.VehicleSnapshot
import com.custom.hyundai.domain.VehicleSummary
import com.custom.hyundai.domain.WindowAction
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.InterruptedIOException
import java.net.SocketTimeoutException
import java.time.Clock

/**
 * Standalone direct EU Hyundai telematics client (Architecture B).
 *
 * Supports vehicle discovery, cached telemetry reads, rate-limited live wake-ups,
 * PIN-to-controlToken verification, remote commands, and notification record polling.
 */
class DirectEuApiClient(
    private val credentialStore: CredentialStore,
    private val oAuthManager: EuOAuthManager,
    private val snapshotCache: SnapshotCache,
    private val rateLimitGuard: RateLimitGuard,
    private val httpClient: OkHttpClient = EuOAuthManager.defaultHttpClient(),
    private val spaBaseUrl: String = EuOAuthManager.DEFAULT_SPA_HOST,
    private val cciBaseUrl: String = EuOAuthManager.DEFAULT_CCI_HOST,
    private val clock: Clock = Clock.systemUTC(),
    private val telemetryParser: TelemetryParser = TelemetryParser(rateLimitGuard, clock),
    private val ccs2WakePollDelayMs: Long = 20_000L,
    private val gspaBaseUrl: String = DEFAULT_GSPA_HOST,
    private val gspaCipherProvider: (() -> GspaCipher?)? = null,
) : TelematicsRepository {

    private val jsonMediaType = "application/json;charset=UTF-8".toMediaType()

    override suspend fun discoverVehicles(): List<VehicleSummary> = withContext(Dispatchers.IO) {
        val mode = credentialStore.getBackendMode()
        val vehicles = if (mode == EuBackendMode.ONEAPP_CCI &&
            !credentialStore.getTokens().cciAccessToken.isNullOrBlank()
        ) {
            runCatching { fetchVehiclesFromCci() }
                .getOrElse { fetchVehiclesFromSpa() }
        } else {
            fetchVehiclesFromSpa()
        }

        if (vehicles.isEmpty()) {
            throw ApiResponseException("No vehicles found on this Hyundai EU account.")
        }

        val currentId = credentialStore.getVehicleId()
        val selected = vehicles.firstOrNull { it.vehicleId == currentId } ?: vehicles.first()
        credentialStore.setVehicleId(selected.vehicleId)
        credentialStore.setVehicleNickname(selected.nickname)
        credentialStore.setCcuCcs2Support(selected.ccuCcs2ProtocolSupport)
        vehicles
    }

    override suspend fun getCachedStatus(vehicleId: String?): VehicleSnapshot =
        withContext(Dispatchers.IO) {
            val targetId = resolveVehicleId(vehicleId)
            val ccs2Support = credentialStore.getCcuCcs2Support()
            val forceLegacy = credentialStore.isForceLegacySpa()
            val nickname = credentialStore.getVehicleNickname() ?: "Tucson NX4"
            val previousSnapshot = snapshotCache.readSync()

            val parkedLocationJson = runCatching {
                executeSpaGet(
                    path = "/api/v1/spa/vehicles/$targetId/location/park",
                    ccs2Support = ccs2Support,
                )
            }.getOrNull()

            val snapshot = if (forceLegacy) {
                fetchAndParseEndpoint(
                    endpointLabel = "GET /api/v1/spa/vehicles/{id}/status/latest",
                    path = "/api/v1/spa/vehicles/$targetId/status/latest",
                    targetId = targetId,
                    nickname = nickname,
                    ccs2Support = ccs2Support,
                    parkedLocationJson = parkedLocationJson,
                    previousSnapshot = previousSnapshot,
                    isCached = true,
                )
            } else {
                tryCcs2WithLegacyFallback(
                    targetId = targetId,
                    nickname = nickname,
                    ccs2Support = if (ccs2Support > 0) ccs2Support else 2,
                    parkedLocationJson = parkedLocationJson,
                    previousSnapshot = previousSnapshot,
                )
            }

            val finalSnapshot = ensureNonZeroOdometer(
                snapshot = snapshot,
                previousSnapshot = previousSnapshot,
                targetId = targetId,
                ccs2Support = ccs2Support,
                forceLegacy = forceLegacy,
            )
            snapshotCache.write(finalSnapshot)
            finalSnapshot
        }

    override suspend fun forceRefresh(vehicleId: String?): VehicleSnapshot =
        withContext(Dispatchers.IO) {
            if (!rateLimitGuard.canWake()) {
                val quota = rateLimitGuard.currentQuota()
                throw RateLimitExceededException(
                    message = if (quota.wakeupsUsedToday >= quota.wakeupsDailyLimit) {
                        "Daily wake-up quota reached (${quota.wakeupsUsedToday}/${quota.wakeupsDailyLimit})."
                    } else {
                        "12V battery protection cooldown active until ${quota.nextWakeupAllowedAt ?: "later"}."
                    },
                    resCode = "LOCAL_COOLDOWN",
                )
            }

            val targetId = resolveVehicleId(vehicleId)
            val ccs2Support = credentialStore.getCcuCcs2Support()
            val forceLegacy = credentialStore.isForceLegacySpa()
            val nickname = credentialStore.getVehicleNickname() ?: "Tucson NX4"
            val previousSnapshot = snapshotCache.readSync()

            rateLimitGuard.recordWakeup()

            val statusPayload = if (forceLegacy || ccs2Support == 0) {
                executeSpaGet(
                    path = "/api/v1/spa/vehicles/$targetId/status",
                    ccs2Support = ccs2Support,
                )
            } else {
                try {
                    // CCS2 live wake: GET /api/v1/spa/.../ccs2/carstatus wakes modem and returns msgId;
                    // then read the refreshed /api/v1/spa/.../ccs2/carstatus/latest snapshot.
                    executeSpaGet(
                        path = "/api/v1/spa/vehicles/$targetId/ccs2/carstatus",
                        ccs2Support = ccs2Support,
                    )
                    if (ccs2WakePollDelayMs > 0L) {
                        delay(ccs2WakePollDelayMs)
                    }
                    executeSpaGet(
                        path = "/api/v1/spa/vehicles/$targetId/ccs2/carstatus/latest",
                        ccs2Support = ccs2Support,
                    )
                } catch (err: ApiResponseException) {
                    if (err.httpCode == 403) {
                        credentialStore.setForceLegacySpa(true)
                        logFallback("CCS2 wake returned HTTP 403; pinned forceLegacySpa=true and falling back to /status")
                    }
                    if (err.httpCode in setOf(400, 403, 404)) {
                        executeSpaGet(
                            path = "/api/v1/spa/vehicles/$targetId/status",
                            ccs2Support = ccs2Support,
                        )
                    } else {
                        throw err
                    }
                }
            }

            val parkedLocationJson = runCatching {
                executeSpaGet(
                    path = "/api/v1/spa/vehicles/$targetId/location/park",
                    ccs2Support = ccs2Support,
                )
            }.getOrNull()

            val snapshot = telemetryParser.parseSnapshot(
                vehicleId = targetId,
                nickname = nickname,
                statusRoot = statusPayload,
                parkedLocationRoot = parkedLocationJson,
                previousSnapshot = previousSnapshot,
                isCached = false,
            )

            val finalSnapshot = ensureNonZeroOdometer(
                snapshot = snapshot,
                previousSnapshot = previousSnapshot,
                targetId = targetId,
                ccs2Support = ccs2Support,
                forceLegacy = forceLegacy,
            )
            snapshotCache.write(finalSnapshot)
            finalSnapshot
        }

    override suspend fun verifyPin(pin: String): ControlTokenResult =
        withContext(Dispatchers.IO) {
            val trimmedPin = pin.trim()
            if (trimmedPin.length != 4 || !trimmedPin.all { it.isDigit() }) {
                throw PinVerificationException("A valid 4-digit Bluelink PIN is required.")
            }
            val deviceId = oAuthManager.registerDeviceIfNeeded()
            val body = JSONObject()
                .put("deviceId", deviceId)
                .put("pin", trimmedPin)
                .toString()

            val root = try {
                executeSpaRequest(
                    method = "PUT",
                    path = "/api/v1/user/pin",
                    ccs2Support = null,
                    jsonBody = body,
                )
            } catch (err: ApiResponseException) {
                throw PinVerificationException(err.message ?: "PIN verification rejected.")
            }

            val controlToken = root.optString("controlToken")
                .ifBlank { root.optJSONObject("resMsg")?.optString("controlToken").orEmpty() }
            if (controlToken.isBlank()) {
                throw PinVerificationException("Hyundai EU did not return a controlToken.")
            }
            val expiresSeconds = root.optLong("expiresTime", 600L).coerceAtLeast(60L)
            val expiresAtMs = clock.instant().toEpochMilli() + expiresSeconds * 1000L
            ControlTokenResult(
                controlToken = controlToken.removePrefix("Bearer ").trim(),
                expiresAtEpochMs = expiresAtMs,
            )
        }

    override suspend fun lockDoors(controlToken: String, vehicleId: String?): String =
        dispatchControlCommand(
            v2Path = "/api/v2/spa/vehicles/{id}/ccs2/control/door",
            v1Path = "/api/v1/spa/vehicles/{id}/control/door",
            v2Body = JSONObject().put("command", "close"),
            v1BodyBuilder = { devId -> JSONObject().put("action", "close").put("deviceId", devId) },
            controlToken = controlToken,
            vehicleId = vehicleId,
        )

    override suspend fun unlockDoors(controlToken: String, vehicleId: String?): String =
        dispatchControlCommand(
            v2Path = "/api/v2/spa/vehicles/{id}/ccs2/control/door",
            v1Path = "/api/v1/spa/vehicles/{id}/control/door",
            v2Body = JSONObject().put("command", "open"),
            v1BodyBuilder = { devId -> JSONObject().put("action", "open").put("deviceId", devId) },
            controlToken = controlToken,
            vehicleId = vehicleId,
        )

    override suspend fun startDefrost(controlToken: String, vehicleId: String?): String {
        val targetTempC = credentialStore.getClimateTargetTempC().toDouble()
        val frontDefrost = credentialStore.isClimateFrontDefrostEnabled()
        val mirrorHeating = if (credentialStore.isClimateMirrorHeatingEnabled()) 1 else 0

        val ccs2Payload = JSONObject()
            .put("command", "start")
            .put("ignitionDuration", 10)
            .put("hvacTempType", 1)
            .put("hvacTemp", targetTempC)
            .put("sideRearMirrorHeating", mirrorHeating)
            .put("tempUnit", "C")
            .put("windshieldFrontDefogState", frontDefrost)
        val options = JSONObject()
            .put("defrost", frontDefrost)
            .put("heating1", mirrorHeating)
            .put("sideRearMirrorHeating", mirrorHeating)
            .put("igniOnDuration", 10)
        val legacyPayload = JSONObject()
            .put("action", "start")
            .put("hvacType", 0)
            .put("options", options)
            .put("tempCode", encodeEuLegacyTempHex(targetTempC))
            .put("unit", "C")
        return dispatchControlCommand(
            v2Path = "/api/v2/spa/vehicles/{id}/ccs2/control/temperature",
            v1Path = "/api/v1/spa/vehicles/{id}/control/temperature",
            v2Body = ccs2Payload,
            v1BodyBuilder = { legacyPayload },
            controlToken = controlToken,
            vehicleId = vehicleId,
        )
    }

    override suspend fun stopClimate(controlToken: String, vehicleId: String?): String {
        val ccs2Payload = JSONObject().put("command", "off")
        val legacyOptions = JSONObject()
            .put("defrost", true)
            .put("heating1", 1)
        val legacyPayload = JSONObject()
            .put("action", "stop")
            .put("hvacType", 0)
            .put("options", legacyOptions)
            .put("tempCode", "10H")
            .put("unit", "C")
        return dispatchControlCommand(
            v2Path = "/api/v2/spa/vehicles/{id}/ccs2/control/temperature",
            v1Path = "/api/v1/spa/vehicles/{id}/control/temperature",
            v2Body = ccs2Payload,
            v1BodyBuilder = { legacyPayload },
            controlToken = controlToken,
            vehicleId = vehicleId,
        )
    }

    override suspend fun flashHazardLights(controlToken: String, vehicleId: String?): String {
        val ccs2Payload = JSONObject().put("command", "on")
        val legacyPayload = JSONObject()
            .put("horn", false)
            .put("light", true)
        return dispatchControlCommand(
            v2Path = "/api/v2/spa/vehicles/{id}/ccs2/control/light",
            v1Path = "/api/v1/spa/vehicles/{id}/control/light",
            v2Body = ccs2Payload,
            v1BodyBuilder = { legacyPayload },
            controlToken = controlToken,
            vehicleId = vehicleId,
        )
    }

    override suspend fun flashHornAndLights(controlToken: String, vehicleId: String?): String {
        val ccs2Payload = JSONObject().put("command", "on")
        val legacyPayload = JSONObject()
            .put("horn", true)
            .put("light", true)
        return try {
            dispatchControlCommand(
                v2Path = "/api/v2/spa/vehicles/{id}/ccs2/control/hornlight",
                v1Path = "/api/v1/spa/vehicles/{id}/control/light",
                v2Body = ccs2Payload,
                v1BodyBuilder = { legacyPayload },
                controlToken = controlToken,
                vehicleId = vehicleId,
            )
        } catch (err: ApiResponseException) {
            if (err.httpCode in setOf(400, 404)) {
                logFallback("hornlight rejected with HTTP ${err.httpCode}; falling back to flashHazardLights")
                flashHazardLights(controlToken, vehicleId)
            } else {
                throw err
            }
        }
    }

    override suspend fun closeWindows(controlToken: String, vehicleId: String?): String =
        controlWindows(controlToken = controlToken, action = WindowAction.CLOSE, vehicleId = vehicleId)

    override suspend fun openWindows(controlToken: String, vehicleId: String?): String =
        controlWindows(controlToken = controlToken, action = WindowAction.VENT, vehicleId = vehicleId)

    override suspend fun controlWindows(
        controlToken: String,
        action: WindowAction,
        vehicleId: String?,
    ): String {
        val level = when (action) {
            WindowAction.CLOSE -> 0
            WindowAction.OPEN -> 1
            WindowAction.VENT -> 2
        }
        val legacyState = if (action == WindowAction.CLOSE) "close" else "open"
        val ccs2Payload = JSONObject()
            .put("frontLeft", level)
            .put("frontRight", level)
            .put("rearLeft", level)
            .put("rearRight", level)
        val legacyPayloadBuilder: (String) -> JSONObject = { devId ->
            JSONObject()
                .put("action", legacyState)
                .put("frontLeft", level)
                .put("frontRight", level)
                .put("rearLeft", level)
                .put("rearRight", level)
                .put("deviceId", devId)
        }
        return try {
            dispatchControlCommand(
                v2Path = "/api/v2/spa/vehicles/{id}/ccs2/control/window",
                v1Path = "/api/v1/spa/vehicles/{id}/control/window",
                v2Body = ccs2Payload,
                v1BodyBuilder = legacyPayloadBuilder,
                controlToken = controlToken,
                vehicleId = vehicleId,
            )
        } catch (err: DeviceIdInvalidException) {
            logFallback("ccs2/control/window returned 4002; falling back to /api/v2/spa/vehicles/{id}/control/window")
            dispatchControlCommand(
                v2Path = "/api/v2/spa/vehicles/{id}/control/window",
                v1Path = "/api/v1/spa/vehicles/{id}/control/window",
                v2Body = ccs2Payload,
                v1BodyBuilder = legacyPayloadBuilder,
                controlToken = controlToken,
                vehicleId = vehicleId,
            )
        } catch (err: ApiResponseException) {
            if (err.httpCode in setOf(404, 405) || err.resCode == "4002") {
                logFallback("ccs2/control/window rejected (${err.httpCode}/${err.resCode}); falling back to /api/v2/spa/vehicles/{id}/control/window")
                dispatchControlCommand(
                    v2Path = "/api/v2/spa/vehicles/{id}/control/window",
                    v1Path = "/api/v1/spa/vehicles/{id}/control/window",
                    v2Body = ccs2Payload,
                    v1BodyBuilder = legacyPayloadBuilder,
                    controlToken = controlToken,
                    vehicleId = vehicleId,
                )
            } else {
                throw err
            }
        }
    }

    override suspend fun fetchCcncSoftwareVersion(vehicleId: String?): CcncSoftwareInfo? =
        withContext(Dispatchers.IO) {
            val targetId = resolveVehicleId(vehicleId)
            val ccs2Support = credentialStore.getCcuCcs2Support()
            val gspaRoot = runCatching {
                executeSpaGet(
                    path = "/gspa/v1/device-info/vehicles/$targetId/software-version",
                    ccs2Support = ccs2Support,
                )
            }.getOrNull()

            if (gspaRoot != null) {
                val parsed = TelemetryParser.parseCcncSoftwareInfo(gspaRoot)
                if (parsed.firmwareVersion != null || parsed.mapVersion != null || parsed.otaAvailable) {
                    return@withContext parsed
                }
            }

            // Graceful fallback to any swVersion / ota fields inside ccs2/carstatus/latest
            val cachedRoot = runCatching {
                executeSpaGet(
                    path = "/api/v1/spa/vehicles/$targetId/ccs2/carstatus/latest",
                    ccs2Support = if (ccs2Support > 0) ccs2Support else 2,
                )
            }.getOrNull()
            cachedRoot?.let { TelemetryParser.parseCcncSoftwareInfo(it) }
                ?.takeIf { it.firmwareVersion != null || it.mapVersion != null || it.otaAvailable }
        }

    override suspend fun fetchValetAndProfileState(vehicleId: String?): DriverProfileStatus? =
        withContext(Dispatchers.IO) {
            val targetId = resolveVehicleId(vehicleId)
            val ccs2Support = credentialStore.getCcuCcs2Support()
            val valetRoot = runCatching {
                executeSpaGet(
                    path = "/gspa/v1/vehicles/$targetId/valet",
                    ccs2Support = ccs2Support,
                )
            }.getOrNull() ?: runCatching {
                executeSpaGet(
                    path = "/api/v1/spa/vehicles/$targetId/profile",
                    ccs2Support = ccs2Support,
                )
            }.getOrNull() ?: return@withContext null

            val msg = valetRoot.optJSONObject("resMsg") ?: valetRoot
            val valetActive = msg.optBoolean("valetMode", false) ||
                msg.optBoolean("valetState", false) ||
                msg.optBoolean("active", false) ||
                msg.optInt("valetMode", 0) == 1
            val rawSlot = msg.opt("profileId") ?: msg.opt("driverProfile") ?: msg.opt("activeProfile")
            val slot = if (valetActive) {
                DriverProfileSlot.VALET
            } else {
                when (rawSlot?.toString()?.trim()?.lowercase()) {
                    "1", "driver1", "driver 1" -> DriverProfileSlot.DRIVER_1
                    "2", "driver2", "driver 2" -> DriverProfileSlot.DRIVER_2
                    "3", "guest" -> DriverProfileSlot.GUEST
                    "4", "valet" -> DriverProfileSlot.VALET
                    else -> DriverProfileSlot.UNKNOWN
                }
            }
            val name = listOf("profileName", "driverName", "name")
                .firstNotNullOfOrNull { key -> msg.optCleanString(key) }
            val speed = msg.optDouble("speed", Double.NaN)
                .takeIf { !it.isNaN() && it in 0.0..300.0 }
            DriverProfileStatus(
                slot = slot,
                cloudName = name,
                valetModeActive = valetActive || slot == DriverProfileSlot.VALET,
                speedKmh = speed,
            )
        }

    override suspend fun getDrivingHistory(
        yearMonth: String,
        dayYyyyMmDd: String?,
        vehicleId: String?,
    ): MonthlyTripSummary = withContext(Dispatchers.IO) {
        val targetId = resolveVehicleId(vehicleId)
        val ccs2Support = credentialStore.getCcuCcs2Support()
        val forceLegacy = credentialStore.isForceLegacySpa()
        val cleanMonth = yearMonth.filter { it.isDigit() }.take(6)

        val monthlyBody = JSONObject()
            .put("tripPeriodType", 0)
            .put("setTripMonth", cleanMonth)
            .toString()

        val tripPath = if (!forceLegacy && ccs2Support != 0) {
            "/api/v1/spa/vehicles/$targetId/ccs2/drivinghistory"
        } else {
            "/api/v1/spa/vehicles/$targetId/tripinfo"
        }

        val monthlyRoot = try {
            executeSpaRequest(
                method = "POST",
                path = tripPath,
                ccs2Support = ccs2Support,
                jsonBody = monthlyBody,
            )
        } catch (err: ApiResponseException) {
            if (tripPath.endsWith("/ccs2/drivinghistory") && err.httpCode in setOf(400, 403, 404)) {
                executeSpaRequest(
                    method = "POST",
                    path = "/api/v1/spa/vehicles/$targetId/tripinfo",
                    ccs2Support = ccs2Support,
                    jsonBody = monthlyBody,
                )
            } else {
                throw err
            }
        }

        val dailyRoot = if (!dayYyyyMmDd.isNullOrBlank()) {
            val cleanDay = dayYyyyMmDd.filter { it.isDigit() }.take(8)
            val dailyBody = JSONObject()
                .put("tripPeriodType", 1)
                .put("setTripDay", cleanDay)
                .toString()
            runCatching {
                executeSpaRequest(
                    method = "POST",
                    path = tripPath,
                    ccs2Support = ccs2Support,
                    jsonBody = dailyBody,
                )
            }.getOrElse {
                runCatching {
                    executeSpaRequest(
                        method = "POST",
                        path = "/api/v1/spa/vehicles/$targetId/tripinfo",
                        ccs2Support = ccs2Support,
                        jsonBody = dailyBody,
                    )
                }.getOrNull()
            }
        } else {
            null
        }

        TripHistoryParser.parseMonthlyAndDaily(cleanMonth, monthlyRoot, dailyRoot)
    }

    override suspend fun sendPoiToVehicle(
        name: String,
        latitude: Double,
        longitude: Double,
        address: String?,
        vehicleId: String?,
    ): String = withContext(Dispatchers.IO) {
        val targetId = resolveVehicleId(vehicleId)
        val ccs2Support = credentialStore.getCcuCcs2Support()
        val deviceId = oAuthManager.registerDeviceIfNeeded()

        val poiObj = JSONObject()
            .put("poiName", name.take(60))
            .put("name", name.take(60))
            .put("addr", address ?: name)
            .put("coord", JSONObject().put("lat", latitude).put("lon", longitude).put("type", 0))
            .put("lat", latitude)
            .put("lon", longitude)
        val bodyJson = JSONObject()
            .put("deviceId", deviceId)
            .put("poiInfoList", JSONArray().put(poiObj))
            .toString()

        val paths = if (credentialStore.isForceLegacySpa() || ccs2Support == 0) {
            listOf(
                "/api/v1/spa/vehicles/$targetId/location/sendpoi",
                "/api/v1/spa/vehicles/$targetId/location/routes",
            )
        } else {
            listOf(
                "/api/v2/spa/vehicles/$targetId/location/sendpoi",
                "/api/v1/spa/vehicles/$targetId/location/sendpoi",
                "/api/v1/spa/vehicles/$targetId/location/routes",
            )
        }

        var lastError: Exception? = null
        for (path in paths) {
            try {
                val root = executeSpaRequest(
                    method = "POST",
                    path = path,
                    ccs2Support = ccs2Support,
                    jsonBody = bodyJson,
                )
                return@withContext root.optCleanString("msgId")
                    ?: root.optJSONObject("resMsg")?.optCleanString("msgId")
                    ?: "OK"
            } catch (err: ApiResponseException) {
                lastError = err
                if (err.httpCode !in setOf(400, 403, 404, 405)) {
                    throw err
                }
            }
        }
        throw (lastError ?: ApiResponseException("Unable to send destination to vehicle."))
    }

    override suspend fun pollCommandStatus(
        actionId: String,
        vehicleId: String?,
    ): CommandPollResult = withContext(Dispatchers.IO) {
        val targetId = resolveVehicleId(vehicleId)
        val ccs2Support = credentialStore.getCcuCcs2Support()

        if (actionId.startsWith("accepted:")) {
            return@withContext CommandPollResult.SUCCESS
        }

        if (actionId.startsWith("gspa:")) {
            if (actionId == "gspa:") return@withContext CommandPollResult.SUCCESS
            val cipher = gspaCipherProvider?.invoke() ?: return@withContext CommandPollResult.PENDING
            val root = runCatching {
                executeGspaRequest(
                    cipher = cipher,
                    method = "GET",
                    path = "/gspa/v1/status/vehicles/$targetId/update-status",
                    ccs2Support = if (ccs2Support > 0) ccs2Support else 1,
                    jsonBody = null,
                    controlToken = null,
                )
            }.getOrNull() ?: return@withContext CommandPollResult.PENDING
            val metaRet = root.optJSONObject("metaInfo")?.optCleanString("retCode")
            if (metaRet != "S") return@withContext CommandPollResult.PENDING
            val state = root.optJSONObject("data")?.optCleanString("pollingState").orEmpty()
            return@withContext when (state.uppercase()) {
                "SUCCESS" -> CommandPollResult.SUCCESS
                "FAILURE", "FAILED" -> CommandPollResult.FAILED
                "TIMEOUT" -> CommandPollResult.TIMEOUT
                else -> CommandPollResult.PENDING
            }
        }

        val root = try {
            executeSpaGet(
                path = "/api/v1/spa/notifications/$targetId/records",
                ccs2Support = ccs2Support,
            )
        } catch (err: ApiResponseException) {
            if (err.httpCode == 405) {
                logDebug("notifications/records returned HTTP 405; treating as accepted")
                return@withContext CommandPollResult.SUCCESS
            }
            throw err
        }
        val records = extractRecordsArray(root) ?: run {
            logDebug("notifications/records had no array; topKeys=[${root.keys().asSequence().toList().sorted().joinToString(",")}]")
            return@withContext CommandPollResult.PENDING
        }

        val normalizedActionId = actionId.trim().lowercase()
        for (i in 0 until records.length()) {
            val item = records.optJSONObject(i) ?: continue
            val candidateIds = listOf("recordId", "msgId", "sid", "id")
                .mapNotNull { key -> item.optCleanString(key)?.lowercase() }
            if (normalizedActionId in candidateIds) {
                val rawResult = item.optCleanString("result")
                    ?: item.optCleanString("status")
                    ?: item.optCleanString("commandResult")
                    ?: item.optCleanString("resCode")
                val norm = rawResult?.lowercase().orEmpty()
                val actionName = item.optCleanString("action").orEmpty()
                val confirmedYn = item.optCleanString("confirmedYn").orEmpty()
                val createdAt = item.optCleanString("createdAt").orEmpty()
                val updatedAt = item.optCleanString("updatedAt").orEmpty()
                val recordKeys = item.optJSONObject("record")?.keys()?.asSequence()?.toList()?.sorted()?.joinToString(",") ?: ""
                logDebug(
                    "Matched record index=$i action=$actionName confirmedYn=$confirmedYn " +
                        "createdAt=$createdAt updatedAt=$updatedAt recordKeys=[$recordKeys] result=$norm"
                )
                return@withContext when (norm) {
                    "success", "ok", "s", "complete", "completed", "0000", "true" -> CommandPollResult.SUCCESS
                    "fail", "failed", "failure", "error", "f" -> CommandPollResult.FAILED
                    "non-response", "timeout", "timedout" -> CommandPollResult.TIMEOUT
                    else -> CommandPollResult.PENDING
                }
            }
        }
        val firstKeys = records.optJSONObject(0)?.keys()?.asSequence()?.toList()?.sorted()?.joinToString(",") ?: "empty"
        logDebug("ActionId unmatched in ${records.length()} record(s); firstKeys=[$firstKeys]")
        CommandPollResult.PENDING
    }

    /**
     * Read-only diagnostic helper (zero car wake-up) returning redacted notification record metadata.
     */
    suspend fun inspectNotificationRecordsRedacted(vehicleId: String? = null): List<String> =
        withContext(Dispatchers.IO) {
            val targetId = resolveVehicleId(vehicleId)
            val ccs2Support = credentialStore.getCcuCcs2Support()
            val root = executeSpaGet(
                path = "/api/v1/spa/notifications/$targetId/records",
                ccs2Support = ccs2Support,
            )
            val records = extractRecordsArray(root) ?: return@withContext emptyList()
            val summaries = mutableListOf<String>()
            for (i in 0 until minOf(records.length(), 10)) {
                val item = records.optJSONObject(i) ?: continue
                val action = item.optCleanString("action").orEmpty()
                val confirmedYn = item.optCleanString("confirmedYn").orEmpty()
                val result = item.optCleanString("result").orEmpty()
                val createdAt = item.optCleanString("createdAt").orEmpty()
                val updatedAt = item.optCleanString("updatedAt").orEmpty()
                val recVal = item.opt("record")?.let { rec ->
                    if (rec is JSONObject) {
                        rec.keys().asSequence().toList().sorted().joinToString(",")
                    } else {
                        rec.toString().take(60)
                    }
                }.orEmpty()
                val summary = "rec[$i] action=$action confirmedYn=$confirmedYn result=$result createdAt=$createdAt updatedAt=$updatedAt record=$recVal"
                logDebug(summary)
                summaries += summary
            }
            summaries
        }

    private fun extractRecordsArray(root: JSONObject): JSONArray? {
        root.optJSONArray("resMsg")?.let { return it }
        val resMsgObj = root.optJSONObject("resMsg") ?: return null
        return resMsgObj.optJSONArray("records")
            ?: resMsgObj.optJSONArray("recordList")
            ?: resMsgObj.optJSONArray("list")
            ?: resMsgObj.optJSONArray("notifications")
    }

    private fun JSONObject.optCleanString(key: String): String? {
        if (!has(key) || isNull(key)) return null
        val value = opt(key)
        if (value == null || value == JSONObject.NULL) return null
        val str = value.toString().trim()
        return if (str.isEmpty() || str.equals("null", ignoreCase = true)) null else str
    }

    private suspend fun dispatchControlCommand(
        v2Path: String,
        v1Path: String,
        v2Body: JSONObject,
        v1BodyBuilder: (String) -> JSONObject,
        controlToken: String,
        vehicleId: String?,
    ): String = withContext(Dispatchers.IO) {
        val targetId = resolveVehicleId(vehicleId)
        val ccs2Support = credentialStore.getCcuCcs2Support()
        val forceLegacy = credentialStore.isForceLegacySpa()
        val deviceId = oAuthManager.registerDeviceIfNeeded()

        val resolvedV2 = v2Path.replace("{id}", targetId)
        val resolvedV1 = v1Path.replace("{id}", targetId)

        val root = if (forceLegacy || ccs2Support == 0) {
            executeSpaRequest(
                method = "POST",
                path = resolvedV1,
                ccs2Support = ccs2Support,
                jsonBody = v1BodyBuilder(deviceId).toString(),
                controlToken = controlToken,
                useCcs2ControlHeaders = false,
            )
        } else {
            try {
                executeSpaRequest(
                    method = "POST",
                    path = resolvedV2,
                    ccs2Support = ccs2Support,
                    jsonBody = v2Body.toString(),
                    controlToken = controlToken,
                    useCcs2ControlHeaders = true,
                )
            } catch (err: ApiResponseException) {
                if (err.httpCode == 403) {
                    credentialStore.setForceLegacySpa(true)
                    logFallback("Control v2 returned HTTP 403; auto-pinned forceLegacySpa=true and falling back to v1")
                }
                if (err.httpCode in setOf(403, 404)) {
                    executeSpaRequest(
                        method = "POST",
                        path = resolvedV1,
                        ccs2Support = ccs2Support,
                        jsonBody = v1BodyBuilder(deviceId).toString(),
                        controlToken = controlToken,
                        useCcs2ControlHeaders = false,
                    )
                } else {
                    throw err
                }
            }
        }

        val actionId = root.optCleanString("msgId")
            ?: root.optJSONObject("resMsg")?.optCleanString("msgId")
            ?: root.optJSONObject("resMsg")?.optCleanString("sid")
            ?: root.optCleanString("sid")
            ?: if (root.optCleanString("resCode") == "0000" || root.optCleanString("retCode") == "S") {
                "accepted:0000"
            } else {
                throw ApiResponseException("Command response missing msgId/sid.")
            }
        logDebug("Control dispatched; topKeys=[${root.keys().asSequence().toList().sorted().joinToString(",")}] actionIdLen=${actionId.length}")
        actionId
    }

    private suspend fun ensureNonZeroOdometer(
        snapshot: VehicleSnapshot,
        previousSnapshot: VehicleSnapshot?,
        targetId: String,
        ccs2Support: Int,
        forceLegacy: Boolean,
    ): VehicleSnapshot {
        val current = snapshot.powertrain.odometerKm?.takeIf { it > 0.0 }
        if (current != null) return snapshot
        val preserved = previousSnapshot?.powertrain?.odometerKm?.takeIf { it > 0.0 }
            ?: runCatching { resolveFallbackOdometerKm(targetId, ccs2Support, forceLegacy) }.getOrNull()
            ?: return snapshot
        return snapshot.copy(powertrain = snapshot.powertrain.copy(odometerKm = preserved))
    }

    override suspend fun fetchFallbackOdometerKm(vehicleId: String?): Double? =
        withContext(Dispatchers.IO) {
            val targetId = resolveVehicleId(vehicleId)
            val ccs2Support = credentialStore.getCcuCcs2Support()
            val forceLegacy = credentialStore.isForceLegacySpa()
            val odo = resolveFallbackOdometerKm(targetId, ccs2Support, forceLegacy)
            if (odo != null && odo > 0.0) {
                snapshotCache.readSync()?.let { cached ->
                    if ((cached.powertrain.odometerKm ?: 0.0) <= 0.0) {
                        snapshotCache.write(cached.copy(powertrain = cached.powertrain.copy(odometerKm = odo)))
                    }
                }
            }
            odo
        }

    private suspend fun resolveFallbackOdometerKm(
        targetId: String,
        ccs2Support: Int,
        forceLegacy: Boolean,
    ): Double? {
        fun extractOdoFromJson(node: Any?): Double? {
            when (node) {
                is JSONObject -> {
                    val keys = node.keys()
                    while (keys.hasNext()) {
                        val key = keys.next()
                        val child = node.opt(key)
                        if (key.contains("odo", ignoreCase = true) || key.contains("mileage", ignoreCase = true)) {
                            when (child) {
                                is Number -> {
                                    val d = child.toDouble()
                                    if (!d.isNaN() && d > 0.0) return d
                                }
                                is String -> {
                                    val d = child.trim().toDoubleOrNull()
                                    if (d != null && d > 0.0) return d
                                }
                                is JSONObject -> {
                                    val unit = child.optInt("unit", 1)
                                    val valNum = child.optDouble("value").takeIf { !it.isNaN() && it > 0.0 }
                                        ?: child.optString("value").trim().toDoubleOrNull()?.takeIf { it > 0.0 }
                                    if (valNum != null) {
                                        return if (unit == 2 || unit == 3) valNum * 1.60934 else valNum
                                    }
                                }
                            }
                        }
                        extractOdoFromJson(child)?.let { return it }
                    }
                }
                is JSONArray -> {
                    for (i in 0 until node.length()) {
                        extractOdoFromJson(node.opt(i))?.let { return it }
                    }
                }
            }
            return null
        }

        var lastError: Throwable? = null

        // 1. Check GET /api/v2/spa/vehicles/{id}/status/latest, /v1/.../status/latest, and /v2/.../status
        for (path in listOf(
            "/api/v2/spa/vehicles/$targetId/status/latest",
            "/api/v1/spa/vehicles/$targetId/status/latest",
            "/api/v2/spa/vehicles/$targetId/status",
        )) {
            val res = runCatching {
                val root = executeSpaGet(path, ccs2Support = ccs2Support)
                runCatching { Log.d("OdoDebug", "$path -> ${root.toString().take(180)}") }
                extractOdoFromJson(root)
            }.onFailure { err ->
                lastError = err
                runCatching { Log.d("OdoDebug", "$path failed: ${err.message}") }
            }.getOrNull()
            if (res != null && res > 0.0) return res
        }

        // 2. Check GET /api/v1/spa/vehicles list entry
        val vehiclesRes = runCatching {
            val root = executeSpaGet("/api/v1/spa/vehicles", ccs2Support = null)
            runCatching { Log.d("OdoDebug", "vehicles -> ${root.toString().take(180)}") }
            val resMsg = root.optJSONObject("resMsg") ?: root
            val arr = resMsg.optJSONArray("vehicles")
            var found: Double? = null
            if (arr != null) {
                for (i in 0 until arr.length()) {
                    val item = arr.optJSONObject(i) ?: continue
                    if (item.optString("vehicleId") == targetId || arr.length() == 1) {
                        found = extractOdoFromJson(item)
                        if (found != null) break
                    }
                }
            }
            found
        }.onFailure { err ->
            lastError = err
            runCatching { Log.d("OdoDebug", "vehicles failed: ${err.message}") }
        }.getOrNull()
        if (vehiclesRes != null && vehiclesRes > 0.0) return vehiclesRes

        // 3. Check latest drivinghistory / tripinfo entry for current month
        val tripRes = runCatching {
            val nowYm = java.time.YearMonth.now(clock)
            val ymStr = "%04d%02d".format(nowYm.year, nowYm.monthValue)
            val body = JSONObject()
                .put("tripPeriodType", 0)
                .put("setTripMonth", ymStr)
                .toString()
            val primaryPath = if (!forceLegacy && ccs2Support != 0) {
                "/api/v1/spa/vehicles/$targetId/ccs2/drivinghistory"
            } else {
                "/api/v1/spa/vehicles/$targetId/tripinfo"
            }
            val root = try {
                executeSpaRequest("POST", primaryPath, ccs2Support = ccs2Support, jsonBody = body)
            } catch (_: ApiResponseException) {
                executeSpaRequest("POST", "/api/v1/spa/vehicles/$targetId/tripinfo", ccs2Support = ccs2Support, jsonBody = body)
            }
            runCatching { Log.d("OdoDebug", "trip -> ${root.toString().take(180)}") }
            extractOdoFromJson(root)
        }.onFailure { err ->
            lastError = err
            runCatching { Log.d("OdoDebug", "trip failed: ${err.message}") }
        }.getOrNull()
        if (tripRes != null && tripRes > 0.0) return tripRes

        if (lastError != null) throw lastError!!
        return null
    }

    private suspend fun resolveVehicleId(vehicleId: String?): String =
        vehicleId?.takeIf { it.isNotBlank() }
            ?: credentialStore.getVehicleId()
            ?: discoverVehicles().first().vehicleId

    private suspend fun tryCcs2WithLegacyFallback(
        targetId: String,
        nickname: String,
        ccs2Support: Int,
        parkedLocationJson: JSONObject?,
        previousSnapshot: VehicleSnapshot?,
    ): VehicleSnapshot {
        val ccs2Snapshot = try {
            val payload = executeSpaGet(
                path = "/api/v1/spa/vehicles/$targetId/ccs2/carstatus/latest",
                ccs2Support = ccs2Support,
            )
            if (!hasUsableResMsg(payload)) {
                logFallback("CCS2 returned null/empty resMsg; falling back to legacy /status/latest")
                null
            } else {
                val parsed = telemetryParser.parseSnapshot(
                    vehicleId = targetId,
                    nickname = nickname,
                    statusRoot = payload,
                    parkedLocationRoot = parkedLocationJson,
                    previousSnapshot = previousSnapshot,
                    isCached = true,
                )
                if (parsed.doors.locked == null && parsed.powertrain.fuelLevelPercent == null) {
                    logFallback("CCS2 snapshot had null locked & fuelLevelPercent; falling back to legacy /status/latest")
                    null
                } else {
                    logSuccessKeys("GET /api/v1/spa/vehicles/{id}/ccs2/carstatus/latest", payload)
                    parsed
                }
            }
        } catch (rateLimit: RateLimitExceededException) {
            throw rateLimit
        } catch (deepSleep: VehicleDeepSleepException) {
            throw deepSleep
        } catch (auth: AuthenticationException) {
            throw auth
        } catch (err: Exception) {
            if (err is ApiResponseException && err.httpCode == 403) {
                credentialStore.setForceLegacySpa(true)
                logFallback("CCS2 returned HTTP 403; auto-pinned forceLegacySpa=true and falling back to /status/latest")
            } else {
                logFallback("CCS2 failed (${err::class.java.simpleName}: ${err.message}); falling back to legacy /status/latest")
            }
            null
        }

        if (ccs2Snapshot != null) {
            return ccs2Snapshot
        }

        return fetchAndParseEndpoint(
            endpointLabel = "GET /api/v1/spa/vehicles/{id}/status/latest",
            path = "/api/v1/spa/vehicles/$targetId/status/latest",
            targetId = targetId,
            nickname = nickname,
            ccs2Support = ccs2Support,
            parkedLocationJson = parkedLocationJson,
            previousSnapshot = previousSnapshot,
            isCached = true,
        )
    }

    private suspend fun fetchAndParseEndpoint(
        endpointLabel: String,
        path: String,
        targetId: String,
        nickname: String,
        ccs2Support: Int,
        parkedLocationJson: JSONObject?,
        previousSnapshot: VehicleSnapshot?,
        isCached: Boolean,
    ): VehicleSnapshot {
        val payload = executeSpaGet(path = path, ccs2Support = ccs2Support)
        if (!hasUsableResMsg(payload)) {
            throw ApiResponseException("$endpointLabel returned empty resMsg.")
        }
        val parsed = telemetryParser.parseSnapshot(
            vehicleId = targetId,
            nickname = nickname,
            statusRoot = payload,
            parkedLocationRoot = parkedLocationJson,
            previousSnapshot = previousSnapshot,
            isCached = isCached,
        )
        logSuccessKeys(endpointLabel, payload)
        return parsed
    }

    private fun hasUsableResMsg(root: JSONObject): Boolean {
        val resMsg = root.opt("resMsg") ?: return false
        return when (resMsg) {
            is JSONObject -> resMsg.length() > 0
            is String -> resMsg.isNotBlank() && resMsg != "null"
            else -> false
        }
    }

    private fun logSuccessKeys(endpointLabel: String, root: JSONObject) {
        if (!BuildConfig.DEBUG) return
        val topKeys = root.keys().asSequence().toList().sorted().joinToString(",")
        val resMsgKeys = root.optJSONObject("resMsg")?.keys()?.asSequence()?.toList()?.sorted()?.joinToString(",") ?: ""
        runCatching {
            Log.i(TAG, "Succeeded $endpointLabel topKeys=[$topKeys] resMsgKeys=[$resMsgKeys]")
        }
    }

    private fun logFallback(reason: String) {
        if (!BuildConfig.DEBUG) return
        runCatching {
            Log.w(TAG, reason)
        }
    }

    private fun logDebug(message: String) {
        if (!BuildConfig.DEBUG) return
        runCatching {
            Log.d(TAG, message)
        }
    }

    private suspend fun fetchVehiclesFromSpa(): List<VehicleSummary> {
        val root = executeSpaGet("/api/v1/spa/vehicles", ccs2Support = null)
        val resMsg = root.optJSONObject("resMsg") ?: root
        val array = resMsg.optJSONArray("vehicles") ?: JSONArray()
        val results = mutableListOf<VehicleSummary>()
        for (i in 0 until array.length()) {
            val item = array.optJSONObject(i) ?: continue
            val id = item.optString("vehicleId")
            if (id.isBlank()) continue
            results += VehicleSummary(
                vehicleId = id,
                nickname = item.optString("nickname").ifBlank {
                    item.optString("vehicleName").ifBlank { "Tucson NX4" }
                },
                model = item.optString("modelName").ifBlank { null },
                year = item.optInt("year", 0).takeIf { it > 0 },
                ccuCcs2ProtocolSupport = item.optInt(
                    "ccuCCS2ProtocolSupport",
                    item.optInt("ccs2ProtocolSupport", item.optInt("ccu_ccs2_protocol_support", 0)),
                ),
                engineType = item.optString("type").ifBlank { null },
            )
        }
        return results
    }

    private suspend fun fetchVehiclesFromCci(): List<VehicleSummary> {
        val token = oAuthManager.getValidAccessToken()
        val stored = credentialStore.getTokens()
        val deviceId = oAuthManager.registerDeviceIfNeeded()
        val cciToken = stored.cciAccessToken.orEmpty().ifBlank { token }.removePrefix("Bearer ")
        val nonCcs = stored.nonCcsToken.orEmpty()

        val request = Request.Builder()
            .url("$cciBaseUrl/domain/api/v1/vehicle/available-vehicles?detail=true")
            .header("client-id", StampGenerator.ONEAPP_PACKAGE_ID)
            .header("client-name", "hyundai")
            .header("client-version", "1.3.3")
            .header("client-os-code", "ios")
            .header("client-os-version", "18.7")
            .header("client-device-id", deviceId)
            .header("authorization", "Bearer $cciToken")
            .apply {
                if (nonCcs.isNotBlank()) header("Authentication", nonCcs)
            }
            .header("Accept", "application/json")
            .header("User-Agent", "okhttp/3.12.0")
            .get()
            .build()

        val raw = httpClient.newCall(request).execute().use { resp ->
            val body = resp.body?.string().orEmpty()
            if (resp.code == 401) {
                throw AuthenticationException("CCI vehicles unauthorized (HTTP 401).")
            }
            if (!resp.isSuccessful) {
                throw ApiResponseException("CCI vehicles failed: HTTP ${resp.code}", httpCode = resp.code)
            }
            body
        }

        val root = JSONObject(raw)
        val contents = root.optJSONArray("contents")
            ?: root.optJSONArray("vehicles")
            ?: JSONArray()
        val results = mutableListOf<VehicleSummary>()
        for (i in 0 until contents.length()) {
            val item = contents.optJSONObject(i) ?: continue
            val ccsp = item.optJSONObject("ccspVehicle")
            val id = item.optString("ccspCarId")
                .ifBlank { ccsp?.optString("carId").orEmpty() }
                .ifBlank { item.optString("vehicleId") }
            if (id.isBlank()) continue
            var ccs2 = item.optInt("ccs2ProtocolSupport", item.optInt("ccu_ccs2_protocol_support", 0))
            if (ccs2 == 0 && item.optBoolean("isCcs", false) && item.optBoolean("isCcsOpen", false)) {
                ccs2 = 2
            }
            results += VehicleSummary(
                vehicleId = id,
                nickname = item.optString("vehicleNameView")
                    .ifBlank { item.optString("nickname") }
                    .ifBlank { item.optString("vehicleName") }
                    .ifBlank { "Tucson NX4" },
                model = item.optString("vehicleModelName").ifBlank { null },
                year = null,
                ccuCcs2ProtocolSupport = ccs2,
                engineType = item.optString("fuelType").ifBlank { null },
            )
        }
        return results
    }

    private suspend fun executeSpaGet(path: String, ccs2Support: Int?): JSONObject =
        executeSpaRequest(
            method = "GET",
            path = path,
            ccs2Support = ccs2Support,
            jsonBody = null,
            controlToken = null,
        )

    private suspend fun executeSpaRequest(
        method: String,
        path: String,
        ccs2Support: Int?,
        jsonBody: String? = null,
        controlToken: String? = null,
        useCcs2ControlHeaders: Boolean = false,
    ): JSONObject {
        var token = oAuthManager.getValidAccessToken()
        var deviceId = oAuthManager.registerDeviceIfNeeded()

        for (attempt in 0..1) {
            val cleanControlToken = controlToken?.removePrefix("Bearer ")?.trim()?.takeIf { it.isNotEmpty() }
            val authHeaderValue = "Bearer ${token.removePrefix("Bearer ").trim()}"
            val reqBuilder = Request.Builder()
                .url("$spaBaseUrl$path")
                .header("Authorization", authHeaderValue)
                .header("ccsp-service-id", StampGenerator.HYUNDAI_CCSP_SERVICE_ID)
                .header("ccsp-application-id", StampGenerator.HYUNDAI_APP_ID)
                .header("ccsp-device-id", deviceId)
                .header(
                    "Stamp",
                    StampGenerator.generateSpaStamp(
                        epochSeconds = clock.instant().epochSecond,
                        stampSeedBase64 = credentialStore.getStampSeed(),
                    ),
                )
                .header("Content-Type", "application/json;charset=UTF-8")
                .header("User-Agent", EuOAuthManager.SPA_OKHTTP_UA)
            if (ccs2Support != null) {
                reqBuilder.header("Ccuccs2protocolsupport", ccs2Support.toString())
            }
            if (cleanControlToken != null) {
                if (useCcs2ControlHeaders) {
                    reqBuilder.header("AuthorizationCCSP", "Bearer $cleanControlToken")
                } else {
                    reqBuilder.header("Ccsp-Control-Token", "Bearer $cleanControlToken")
                }
            }

            when (method) {
                "GET" -> reqBuilder.get()
                "POST" -> reqBuilder.post((jsonBody ?: "{}").toRequestBody(jsonMediaType))
                "PUT" -> reqBuilder.put((jsonBody ?: "{}").toRequestBody(jsonMediaType))
                else -> error("Unsupported HTTP method: $method")
            }

            try {
                return httpClient.newCall(reqBuilder.build()).execute().use { resp ->
                    val raw = resp.body?.string().orEmpty()
                    handleSpaResponse(resp.code, raw)
                }
            } catch (_: AuthenticationException) {
                if (attempt == 1) {
                    throw AuthenticationException("Session or control token rejected (HTTP 401).")
                }
                token = oAuthManager.getValidAccessToken(forceRefresh = true, failedToken = token)
            } catch (_: DeviceIdInvalidException) {
                if (attempt == 1) {
                    throw ApiResponseException(
                        message = "4002 Invalid ccsp-device-id on $path [appId=${StampGenerator.HYUNDAI_APP_ID}, ccs2Hdr=$useCcs2ControlHeaders, auth=${authHeaderValue.take(18)}..., dev=${deviceId.take(8)}...]",
                        resCode = "4002",
                    )
                }
                credentialStore.setDeviceId(null)
                deviceId = oAuthManager.registerDeviceIfNeeded(force = true)
            } catch (timeout: SocketTimeoutException) {
                throw VehicleDeepSleepException("Vehicle in Deep Sleep or request timed out (${timeout.message}).")
            } catch (timeout: InterruptedIOException) {
                throw VehicleDeepSleepException("Vehicle in Deep Sleep or request timed out (${timeout.message}).")
            }
        }
        throw ApiResponseException("Unexpected SPA request retry termination.")
    }

    private fun handleSpaResponse(httpCode: Int, rawBody: String): JSONObject {
        if (httpCode == 509) {
            rateLimitGuard.tripUpstream5091Lockout()
            throw RateLimitExceededException("Hyundai EU HTTP 509 quota exceeded.", resCode = "509")
        }
        if (httpCode == 401) {
            throw AuthenticationException("Hyundai EU API returned HTTP 401.")
        }

        val json = runCatching { JSONObject(rawBody) }.getOrNull()
        val resCode = json?.optString("resCode")?.takeIf { it.isNotBlank() }
        val retCode = json?.optString("retCode")?.takeIf { it.isNotBlank() }
        val resMsgText = json?.optString("resMsg").orEmpty()

        if (resCode == "5091") {
            rateLimitGuard.tripUpstream5091Lockout()
            throw RateLimitExceededException(
                "Hyundai EU rate limit reached (resCode 5091). Forced wake-ups locked until UTC rollover.",
                resCode = "5091",
            )
        }
        if (resCode == "4002") {
            throw DeviceIdInvalidException()
        }
        if (resCode == "4081" || httpCode == 408 || httpCode == 504) {
            throw VehicleDeepSleepException("Vehicle in Deep Sleep — start engine to re-enable remote commands")
        }
        if (resCode == "7501") {
            throw AuthenticationException("Hyundai EU token rejected (resCode 7501).")
        }
        if (httpCode == 402 ||
            resCode in ENTITLEMENT_RES_CODES ||
            isEntitlementRejection(resMsgText)
        ) {
            throw SubscriptionEntitlementException(
                message = resMsgText.ifBlank { "Remote command unavailable on current Bluelink plan" },
                resCode = resCode ?: httpCode.toString(),
            )
        }

        if (httpCode !in 200..299 || json == null) {
            throw ApiResponseException(
                message = listOfNotNull(
                    "Hyundai EU API error: HTTP $httpCode",
                    resCode,
                    resMsgText.takeIf { it.isNotBlank() },
                ).joinToString(" "),
                httpCode = httpCode,
                resCode = resCode,
            )
        }

        if (retCode == "F" || (resCode != null && resCode != "0000")) {
            val codePrefix = resCode ?: retCode ?: "ERR"
            val msg = if (resMsgText.isNotBlank()) "$codePrefix: $resMsgText" else "Upstream failure ($codePrefix)"
            throw ApiResponseException(msg, httpCode = httpCode, resCode = resCode)
        }

        return json
    }

    private fun encodeEuLegacyTempHex(tempC: Double): String {
        // Legacy EU SPA temp range is 14.0..31.5 C in 0.5 C steps -> hex index from 0x00
        val idx = ((tempC - 14.0) * 2.0).toInt().coerceIn(0, 35)
        return "%02XH".format(idx)
    }

    private fun isEntitlementRejection(message: String): Boolean {
        if (message.isBlank()) return false
        val lower = message.lowercase()
        return lower.contains("subscription") ||
            lower.contains("not subscribed") ||
            lower.contains("entitlement") ||
            lower.contains("service is not available") ||
            lower.contains("not available") ||
            lower.contains("unavailable") ||
            lower.contains("unsupported") ||
            lower.contains("not supported") ||
            lower.contains("cannot be used") ||
            lower.contains("upgrade") ||
            lower.contains("tier") ||
            lower.contains("package") ||
            lower.contains("vehicle type") ||
            lower.contains("ice vehicle")
    }

    private suspend fun executeGspaRequest(
        cipher: GspaCipher,
        method: String,
        path: String,
        ccs2Support: Int,
        jsonBody: String? = null,
        controlToken: String? = null,
    ): JSONObject {
        var token = oAuthManager.getValidAccessToken()
        val deviceId = oAuthManager.registerDeviceIfNeeded()

        for (attempt in 0..1) {
            val cleanControlToken = controlToken?.removePrefix("Bearer ")?.trim()?.takeIf { it.isNotEmpty() }
            val cleanAccessToken = token.removePrefix("Bearer ").trim()
            val authHeaderValue = if (cleanControlToken != null) {
                "Bearer $cleanControlToken"
            } else {
                "Bearer $cleanAccessToken"
            }
            val userId = GspaCipher.extractJwtClaim(cleanAccessToken, "uid")
                ?: GspaCipher.extractJwtClaim(credentialStore.getTokens().idToken, "sub")
                ?: ""
            val now = clock.instant()
            val tsid = GspaCipher.createTsid(deviceId.replace("-", ""), nowMs = now.toEpochMilli())
            val xStamp = cipher.computeXStamp(
                tsid = tsid,
                epochSeconds = now.epochSecond,
                userId = userId,
            )

            val reqBuilder = Request.Builder()
                .url("$gspaBaseUrl$path")
                .header("Authorization", authHeaderValue)
                .header("ccsp-service-id", StampGenerator.HYUNDAI_CCSP_SERVICE_ID)
                .header("ccsp-application-id", StampGenerator.HYUNDAI_CCSP_SERVICE_ID)
                .header("ccsp-device-id", deviceId)
                .header("X-Device-Id", deviceId)
                .header("Ccuccs2protocolsupport", ccs2Support.toString())
                .header("client-id", StampGenerator.ONEAPP_CLIENT_ID)
                .header("client-name", StampGenerator.ONEAPP_CLIENT_NAME)
                .header("client-version", StampGenerator.ONEAPP_CLIENT_VERSION)
                .header("client-os-code", "AOS")
                .header("client-os-version", StampGenerator.ONEAPP_OS_VERSION)
                .header("Language", "en")
                .header("X-Stamp", xStamp)
                .header("X-Request-Id", tsid)
                .header("Content-Type", "application/json")
                .header("User-Agent", StampGenerator.ONEAPP_USER_AGENT)
            if (cleanControlToken != null) {
                reqBuilder.header("AuthorizationCCSP", "Bearer $cleanControlToken")
            }

            when (method) {
                "GET" -> reqBuilder.get()
                "POST" -> reqBuilder.post((jsonBody ?: "{}").toRequestBody("application/json; charset=utf-8".toMediaType()))
                else -> error("Unsupported GSPA method: $method")
            }

            try {
                return httpClient.newCall(reqBuilder.build()).execute().use { resp ->
                    val raw = resp.body?.string().orEmpty()
                    handleGspaResponse(resp.code, raw)
                }
            } catch (_: AuthenticationException) {
                if (attempt == 1 || cleanControlToken != null) {
                    throw AuthenticationException("GSPA session or control token rejected (HTTP 401).")
                }
                token = oAuthManager.getValidAccessToken(forceRefresh = true, failedToken = token)
            } catch (timeout: SocketTimeoutException) {
                throw VehicleDeepSleepException("Vehicle in Deep Sleep or request timed out (${timeout.message}).")
            } catch (timeout: InterruptedIOException) {
                throw VehicleDeepSleepException("Vehicle in Deep Sleep or request timed out (${timeout.message}).")
            }
        }
        throw ApiResponseException("Unexpected GSPA request retry termination.")
    }

    private fun handleGspaResponse(httpCode: Int, rawBody: String): JSONObject {
        if (httpCode == 401) {
            throw AuthenticationException("Hyundai EU GSPA returned HTTP 401.")
        }
        if (httpCode == 429) {
            throw RateLimitExceededException("Hyundai EU GSPA rate limit reached (HTTP 429).", resCode = "429")
        }
        val json = runCatching { JSONObject(rawBody) }.getOrNull()
        val meta = json?.optJSONObject("metaInfo")
        val retCode = meta?.optCleanString("retCode") ?: json?.optCleanString("retCode")
        val resCode = meta?.optCleanString("resCode") ?: json?.optCleanString("resCode")
        val resMsg = meta?.optCleanString("resMsg") ?: json?.optCleanString("resMsg").orEmpty()

        if (resCode == "401-001") {
            throw AuthenticationException("GSPA access token invalid (401-001).")
        }
        if (resCode == "408-000" || httpCode == 408 || httpCode == 504) {
            throw VehicleDeepSleepException("Vehicle in Deep Sleep or GSPA request timeout ($resCode).")
        }
        if (resCode == "429-003" || resCode == "429-004") {
            throw RateLimitExceededException("Hyundai EU GSPA limit reached ($resCode).", resCode = resCode)
        }
        if (httpCode == 404 || resCode?.startsWith("404") == true || isEntitlementRejection(resMsg)) {
            throw SubscriptionEntitlementException(
                message = resMsg.ifBlank { "Remote window control unsupported on GSPA ($resCode)" },
                resCode = resCode ?: httpCode.toString(),
            )
        }
        if (httpCode !in 200..299 || json == null) {
            throw ApiResponseException(
                message = "Hyundai EU GSPA error: HTTP $httpCode ${resCode ?: ""}".trim(),
                httpCode = httpCode,
                resCode = resCode,
            )
        }
        if (retCode == "F") {
            throw ApiResponseException(
                message = resMsg.ifBlank { "GSPA request failed ($resCode)" },
                httpCode = httpCode,
                resCode = resCode,
            )
        }
        return json
    }

    companion object {
        private const val TAG = "DirectEuApiClient"
        const val DEFAULT_GSPA_HOST = "https://gspa-ccs-eu.hyundai.com"
        private val ENTITLEMENT_RES_CODES = setOf("4005", "402-002", "403-001", "403-002", "5031")
    }
}

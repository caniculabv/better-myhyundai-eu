package com.custom.hyundai.domain

import org.json.JSONObject
import java.time.Clock
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import kotlin.math.roundToInt

/**
 * Normalizes Classic EU SPA (`/status`) and CCS2 (`/ccs2/carstatus/latest`) payloads
 * into immutable [VehicleSnapshot] instances, enforcing Tucson NX4 edge-case rules:
 * - Tire pressure `>= 250` (255 parked sentinel) is ignored while preserving last valid readings
 * - Accurate tire unit conversion (`psi * 0.0689476`, `kPa / 100.0`, `bar`)
 * - 12V battery SOC bounds (`0..100`) and `SensorReliability` guard
 */
class TelemetryParser(
    private val rateLimitGuard: RateLimitGuard,
    private val clock: Clock = Clock.systemUTC(),
) {

    fun parseSnapshot(
        vehicleId: String,
        nickname: String,
        statusRoot: JSONObject,
        parkedLocationRoot: JSONObject?,
        previousSnapshot: VehicleSnapshot?,
        isCached: Boolean,
        valetOrProfileRoot: JSONObject? = null,
    ): VehicleSnapshot {
        val fetchedIso = clock.instant().toString()
        val resMsg = statusRoot.optJSONObject("resMsg") ?: statusRoot
        val ccs2Vehicle = resMsg.optJSONObject("state")?.optJSONObject("Vehicle")
        val parkedCoord = parkedLocationRoot?.optJSONObject("resMsg") ?: parkedLocationRoot
        val driverProfile = parseDriverProfile(resMsg, ccs2Vehicle, valetOrProfileRoot)

        val resolvedOdometerKm = extractOdometerKm(
            statusRoot = statusRoot,
            resMsg = resMsg,
            ccs2Vehicle = ccs2Vehicle,
            previousSnapshot = previousSnapshot,
        )

        return if (ccs2Vehicle != null) {
            parseCcs2Vehicle(
                vehicleId = vehicleId,
                nickname = nickname,
                v = ccs2Vehicle,
                parkedCoord = parkedCoord,
                previousSnapshot = previousSnapshot,
                fetchedIso = fetchedIso,
                isCached = isCached,
                driverProfile = driverProfile,
                resolvedOdometerKm = resolvedOdometerKm,
            )
        } else {
            val statusInfo = resMsg.optJSONObject("vehicleStatusInfo")
            val statusObj = statusInfo?.optJSONObject("vehicleStatus")
                ?: resMsg.optJSONObject("vehicleStatus")
                ?: resMsg
            val odometerObj = statusInfo?.optJSONObject("odometer")
                ?: resMsg.optJSONObject("odometer")
                ?: statusObj.optJSONObject("odometer")
            val odometerDirect = statusObj.optDouble("odometer").takeIf { !it.isNaN() }
                ?: resMsg.optDouble("odometer").takeIf { !it.isNaN() }
            val vehicleLocObj = statusInfo?.optJSONObject("vehicleLocation")
                ?: statusObj.optJSONObject("vehicleLocation")
                ?: resMsg.optJSONObject("vehicleLocation")
            parseLegacyVehicle(
                vehicleId = vehicleId,
                nickname = nickname,
                status = statusObj,
                odometerObj = odometerObj,
                odometerDirectKm = resolvedOdometerKm ?: odometerDirect,
                vehicleLocationObj = vehicleLocObj,
                parkedCoord = parkedCoord,
                previousSnapshot = previousSnapshot,
                fetchedIso = fetchedIso,
                isCached = isCached,
                driverProfile = driverProfile,
                resolvedOdometerKm = resolvedOdometerKm,
            )
        }
    }

    private fun extractOdometerKm(
        statusRoot: JSONObject,
        resMsg: JSONObject,
        ccs2Vehicle: JSONObject?,
        previousSnapshot: VehicleSnapshot?,
    ): Double? {
        fun readOdoNode(obj: JSONObject?): Double? {
            if (obj == null) return null
            val odoObj = obj.optJSONObject("odometer")
            if (odoObj != null) {
                val unit = odoObj.optInt("unit", 1)
                val valNum = odoObj.optDouble("value").takeIf { !it.isNaN() && it > 0.0 }
                    ?: odoObj.optString("value").trim().toDoubleOrNull()?.takeIf { it > 0.0 }
                if (valNum != null) {
                    return if (unit == 2 || unit == 3) round1(valNum * 1.60934) else round1(valNum)
                }
            }
            val direct = obj.optDouble("odometer").takeIf { !it.isNaN() && it > 0.0 }
                ?: obj.optString("odometer").trim().toDoubleOrNull()?.takeIf { it > 0.0 }
            if (direct != null) return round1(direct)
            return readOdoNode(obj.optJSONObject("vehicleDetails"))
        }

        val ccs2Odo = ccs2Vehicle?.optJSONObject("Drivetrain")?.optDouble("Odometer")
            ?.takeIf { !it.isNaN() && it > 0.0 }?.let { round1(it) }
        val stateOdo = resMsg.optJSONObject("state")?.optJSONObject("Vehicle")
            ?.optJSONObject("Drivetrain")?.optDouble("Odometer")
            ?.takeIf { !it.isNaN() && it > 0.0 }?.let { round1(it) }
        val directDrivetrainOdo = resMsg.optJSONObject("Drivetrain")?.optDouble("Odometer")
            ?.takeIf { !it.isNaN() && it > 0.0 }?.let { round1(it) }
        val statusInfo = resMsg.optJSONObject("vehicleStatusInfo")
        val statusObj = statusInfo?.optJSONObject("vehicleStatus")
            ?: resMsg.optJSONObject("vehicleStatus")

        val odoKeyRegex = Regex("^(total)?odometer(value)?|odo(value)?$", RegexOption.IGNORE_CASE)
        fun scanOdometerRecursively(node: Any?): Double? {
            when (node) {
                is JSONObject -> {
                    val keys = node.keys()
                    while (keys.hasNext()) {
                        val key = keys.next()
                        val child = node.opt(key)
                        if (odoKeyRegex.matches(key)) {
                            when (child) {
                                is Number -> {
                                    val d = child.toDouble()
                                    if (!d.isNaN() && d > 0.0) return round1(d)
                                }
                                is String -> {
                                    val d = child.trim().toDoubleOrNull()
                                    if (d != null && d > 0.0) return round1(d)
                                }
                                is JSONObject -> {
                                    val unit = child.optInt("unit", 1)
                                    val valNum = child.optDouble("value").takeIf { !it.isNaN() && it > 0.0 }
                                        ?: child.optString("value").trim().toDoubleOrNull()?.takeIf { it > 0.0 }
                                    if (valNum != null) {
                                        return if (unit == 2 || unit == 3) round1(valNum * 1.60934) else round1(valNum)
                                    }
                                }
                            }
                        }
                        scanOdometerRecursively(child)?.let { return it }
                    }
                }
                is org.json.JSONArray -> {
                    for (i in 0 until node.length()) {
                        scanOdometerRecursively(node.opt(i))?.let { return it }
                    }
                }
            }
            return null
        }

        return ccs2Odo
            ?: stateOdo
            ?: directDrivetrainOdo
            ?: readOdoNode(statusInfo)
            ?: readOdoNode(statusObj)
            ?: readOdoNode(resMsg)
            ?: readOdoNode(statusRoot)
            ?: scanOdometerRecursively(statusRoot)
            ?: previousSnapshot?.powertrain?.odometerKm?.takeIf { it > 0.0 }
    }

    private fun parseCcs2Vehicle(
        vehicleId: String,
        nickname: String,
        v: JSONObject,
        parkedCoord: JSONObject?,
        previousSnapshot: VehicleSnapshot?,
        fetchedIso: String,
        isCached: Boolean,
        driverProfile: DriverProfileStatus,
        resolvedOdometerKm: Double?,
    ): VehicleSnapshot {
        val lastUpdatedIso = parseTimestampUtc(v.optString("Date").ifBlank { null })

        val doorRow1 = v.optJSONObject("Cabin")?.optJSONObject("Door")?.optJSONObject("Row1")
        val doorRow2 = v.optJSONObject("Cabin")?.optJSONObject("Door")?.optJSONObject("Row2")
        val flLocked = doorRow1?.optJSONObject("Driver")?.optNullableBool("Lock")?.let { !it }
        val frLocked = doorRow1?.optJSONObject("Passenger")?.optNullableBool("Lock")?.let { !it }
        val rlLocked = doorRow2?.optJSONObject("Left")?.optNullableBool("Lock")?.let { !it }
        val rrLocked = doorRow2?.optJSONObject("Right")?.optNullableBool("Lock")?.let { !it }
        val allLocked = listOfNotNull(flLocked, frLocked, rlLocked, rrLocked)
            .takeIf { it.isNotEmpty() }
            ?.all { it }

        val doors = DoorsStatus(
            locked = allLocked,
            frontLeftOpen = doorRow1?.optJSONObject("Driver")?.optNullableBool("Open"),
            frontRightOpen = doorRow1?.optJSONObject("Passenger")?.optNullableBool("Open"),
            rearLeftOpen = doorRow2?.optJSONObject("Left")?.optNullableBool("Open"),
            rearRightOpen = doorRow2?.optJSONObject("Right")?.optNullableBool("Open"),
            trunkOpen = v.optJSONObject("Body")?.optJSONObject("Trunk")?.optNullableBool("Open"),
            hoodOpen = v.optJSONObject("Body")?.optJSONObject("Hood")?.optNullableBool("Open"),
        )

        val winRow1 = v.optJSONObject("Cabin")?.optJSONObject("Window")?.optJSONObject("Row1")
        val winRow2 = v.optJSONObject("Cabin")?.optJSONObject("Window")?.optJSONObject("Row2")
        val windows = WindowsStatus(
            frontLeftOpen = parseCcs2WindowOpen(winRow1?.optJSONObject("Driver")),
            frontRightOpen = parseCcs2WindowOpen(winRow1?.optJSONObject("Passenger")),
            rearLeftOpen = parseCcs2WindowOpen(winRow2?.optJSONObject("Left")),
            rearRightOpen = parseCcs2WindowOpen(winRow2?.optJSONObject("Right")),
        )

        val drivetrain = v.optJSONObject("Drivetrain")
        val fuelSystem = drivetrain?.optJSONObject("FuelSystem")
        val dteObj = fuelSystem?.optJSONObject("DTE")
        val dteUnit = dteObj?.optInt("Unit", 1) ?: 1
        val rawRange = dteObj?.optDouble("ICE")?.takeIf { !it.isNaN() }
            ?: dteObj?.optDouble("Total")?.takeIf { !it.isNaN() }
        val cleanRange = rawRange?.takeIf { it in 0.0..4094.0 }?.let {
            if (dteUnit == 2 || dteUnit == 3) round1(it * 1.60934) else round1(it)
        }
        val odometer = resolvedOdometerKm
            ?: drivetrain?.optDouble("Odometer")?.takeIf { !it.isNaN() && it > 0.0 }?.let { round1(it) }
        val fuelLevel = fuelSystem?.optDouble("FuelLevel")?.takeIf { !it.isNaN() && it in 0.0..100.0 }
        val evSoc = v.optJSONObject("Green")
            ?.optJSONObject("BatteryManagement")
            ?.optJSONObject("BatteryRemain")
            ?.optInt("Ratio", -1)
            ?.takeIf { it in 0..100 }

        val powertrain = PowertrainStatus(
            engineRunning = v.optNullableBool("DrivingReady"),
            fuelLevelPercent = fuelLevel,
            fuelRangeKm = cleanRange,
            evBatteryPercent = evSoc,
            odometerKm = odometer,
        )

        val batteryObj = v.optJSONObject("Electronics")?.optJSONObject("Battery")
        val sensorReliability = batteryObj?.optInt("SensorReliability", 0) ?: 0
        val rawBatSoc = batteryObj?.optInt("Level", -1) ?: -1
        val batSoc = if (sensorReliability != 1 && rawBatSoc in 0..100) rawBatSoc else null
        val auxFailWarning = batteryObj?.optJSONObject("Auxiliary")?.optNullableBool("FailWarning") == true
        val preWarning = v.optJSONObject("Electronics")?.optJSONObject("AutoCut")
            ?.optNullableBool("BatteryPreWarning") == true
        val battery12V = Battery12VStatus(
            socPercent = batSoc,
            warning = auxFailWarning || preWarning || (batSoc != null && batSoc < 70),
        )

        val axle = v.optJSONObject("Chassis")?.optJSONObject("Axle")
        val tireUnit = axle?.optJSONObject("Tire")?.optInt("PressureUnit", -1) ?: -1
        val fl = parseCcs2TirePressureBar(axle?.optJSONObject("Row1")?.optJSONObject("Left")?.optJSONObject("Tire"), tireUnit)
        val fr = parseCcs2TirePressureBar(axle?.optJSONObject("Row1")?.optJSONObject("Right")?.optJSONObject("Tire"), tireUnit)
        val rl = parseCcs2TirePressureBar(axle?.optJSONObject("Row2")?.optJSONObject("Left")?.optJSONObject("Tire"), tireUnit)
        val rr = parseCcs2TirePressureBar(axle?.optJSONObject("Row2")?.optJSONObject("Right")?.optJSONObject("Tire"), tireUnit)
        val flLow = axle?.optJSONObject("Row1")?.optJSONObject("Left")?.optJSONObject("Tire")?.optInt("PressureLow", 0) == 1
        val frLow = axle?.optJSONObject("Row1")?.optJSONObject("Right")?.optJSONObject("Tire")?.optInt("PressureLow", 0) == 1
        val rlLow = axle?.optJSONObject("Row2")?.optJSONObject("Left")?.optJSONObject("Tire")?.optInt("PressureLow", 0) == 1
        val rrLow = axle?.optJSONObject("Row2")?.optJSONObject("Right")?.optJSONObject("Tire")?.optInt("PressureLow", 0) == 1
        val lowTireWarning = (axle?.optJSONObject("Tire")?.optInt("PressureLow", 0) == 1) ||
            flLow || frLow || rlLow || rrLow

        val tires = resolveTiresWithSentinelFallback(
            fl = fl,
            fr = fr,
            rl = rl,
            rr = rr,
            lowWarning = lowTireWarning,
            measuredAtCandidate = lastUpdatedIso ?: fetchedIso,
            previousTires = previousSnapshot?.tires,
        )

        val hvacDriver = v.optJSONObject("Cabin")?.optJSONObject("HVAC")?.optJSONObject("Row1")?.optJSONObject("Driver")
        val blowerSpeed = hvacDriver?.optJSONObject("Blower")?.optInt("SpeedLevel", 0) ?: 0
        val tempObj = hvacDriver?.optJSONObject("Temperature")
        val tempRaw = tempObj?.optString("Value")?.takeIf { it.isNotBlank() && it != "OFF" }?.toDoubleOrNull()
        val tempUnit = tempObj?.optInt("Unit", 0) ?: 0
        val targetTempC = tempRaw?.let { if (tempUnit == 1) round1((it - 32.0) * 5.0 / 9.0) else round1(it) }
        val windshield = v.optJSONObject("Body")?.optJSONObject("Windshield")
        val climate = ClimateStatus(
            airCtrlOn = blowerSpeed > 0,
            defrostOn = windshield?.optJSONObject("Front")?.optJSONObject("Defog")?.optInt("State", 0) == 1,
            rearWindowHeatingOn = windshield?.optJSONObject("Rear")?.optJSONObject("Defog")?.optInt("State", 0) == 1,
            targetTempC = targetTempC,
        )

        val geoCoord = v.optJSONObject("Location")?.optJSONObject("GeoCoord")
        val location = parseLocation(
            parkedCoord = parkedCoord,
            fallbackLat = geoCoord?.optDouble("Latitude")?.takeIf { !it.isNaN() },
            fallbackLon = geoCoord?.optDouble("Longitude")?.takeIf { !it.isNaN() },
            fallbackTime = lastUpdatedIso,
        )

        val bodyObj = v.optJSONObject("Body")
        val washerFluidLow = windshield?.optJSONObject("Front")?.optJSONObject("WasherFluid")?.optFlagTrue("LevelLow") == true ||
            bodyObj?.optJSONObject("Windshield")?.optJSONObject("Front")?.optJSONObject("WasherFluid")?.optFlagTrue("LevelLow") == true
        val engineWarn = drivetrain?.optFlagTrue("EngineWarning") == true ||
            v.optJSONObject("Powertrain")?.optFlagTrue("EngineWarning") == true ||
            v.optJSONObject("Service")?.optFlagTrue("EngineWarning") == true
        val brakeObj = v.optJSONObject("Chassis")?.optJSONObject("Brake")
        val absWarn = brakeObj?.optFlagTrue("ABSWarning") == true ||
            brakeObj?.optFlagTrue("ESCWarning") == true ||
            v.optJSONObject("Chassis")?.optFlagTrue("ESCWarning") == true
        val brakeFluidWarn = brakeObj?.optFlagTrue("FluidLow") == true
        val smartKeyWarn = v.optJSONObject("Electronics")?.optJSONObject("SmartKey")?.optFlagTrue("BatteryWarning") == true
        val lampWarn = bodyObj?.optJSONObject("Lights")?.optFlagTrue("LampWarning") == true ||
            v.optJSONObject("Body")?.optFlagTrue("LampWarning") == true
        val fuelLowWarn = fuelSystem?.optFlagTrue("LowFuelWarning") == true ||
            (fuelLevel != null && fuelLevel < 12.0)
        val serviceMaint = v.optJSONObject("Service")?.optJSONObject("ConnectedCar")?.optJSONObject("Maintenance")
            ?: v.optJSONObject("Service")?.optJSONObject("Maintenance")
        val maintDays = serviceMaint?.optInt("RemainTime", -1)?.takeIf { it >= 0 }
            ?: serviceMaint?.optInt("RemainingDays", -1)?.takeIf { it >= 0 }
        val maintKm = serviceMaint?.optDouble("RemainDistance", Double.NaN)?.takeIf { !it.isNaN() && it >= 0.0 }
            ?: serviceMaint?.optDouble("RemainingDistance", Double.NaN)?.takeIf { !it.isNaN() && it >= 0.0 }

        val diagnostics = VehicleDiagnostics(
            engineWarning = engineWarn,
            absWarning = absWarn,
            lowWasherFluid = washerFluidLow,
            brakeFluidWarning = brakeFluidWarn,
            smartKeyBatteryWarning = smartKeyWarn,
            fuelLowWarning = fuelLowWarn,
            lampWarning = lampWarn,
            tirePressureLowFl = flLow,
            tirePressureLowFr = frLow,
            tirePressureLowRl = rlLow,
            tirePressureLowRr = rrLow,
            maintenanceRemainingDays = maintDays,
            maintenanceRemainingKm = maintKm?.let(::round1),
        )

        return VehicleSnapshot(
            vehicleId = vehicleId,
            nickname = nickname,
            lastUpdatedAt = lastUpdatedIso,
            fetchedAt = fetchedIso,
            isCached = isCached,
            doors = doors,
            windows = windows,
            powertrain = powertrain,
            battery12V = battery12V,
            tires = tires,
            climate = climate,
            location = location,
            quota = rateLimitGuard.currentQuota(),
            diagnostics = diagnostics,
            driverProfile = driverProfile,
        )
    }

    private fun parseLegacyVehicle(
        vehicleId: String,
        nickname: String,
        status: JSONObject,
        odometerObj: JSONObject?,
        odometerDirectKm: Double?,
        vehicleLocationObj: JSONObject?,
        parkedCoord: JSONObject?,
        previousSnapshot: VehicleSnapshot?,
        fetchedIso: String,
        isCached: Boolean,
        driverProfile: DriverProfileStatus,
        resolvedOdometerKm: Double?,
    ): VehicleSnapshot {
        val lastUpdatedIso = parseTimestampUtc(
            raw = status.optString("time").ifBlank { null },
            compactZone = EU_BERLIN_ZONE,
        )
        val doorOpen = status.optJSONObject("doorOpen")
        val windowOpen = status.optJSONObject("windowOpen")

        val doors = DoorsStatus(
            locked = status.optNullableBool("doorLock"),
            frontLeftOpen = doorOpen?.optNullableBool("frontLeft"),
            frontRightOpen = doorOpen?.optNullableBool("frontRight"),
            rearLeftOpen = doorOpen?.optNullableBool("backLeft"),
            rearRightOpen = doorOpen?.optNullableBool("backRight"),
            trunkOpen = status.optNullableBool("trunkOpen"),
            hoodOpen = status.optNullableBool("hoodOpen"),
        )

        val windows = WindowsStatus(
            frontLeftOpen = windowOpen?.optNullableBool("frontLeft"),
            frontRightOpen = windowOpen?.optNullableBool("frontRight"),
            rearLeftOpen = windowOpen?.optNullableBool("backLeft"),
            rearRightOpen = windowOpen?.optNullableBool("backRight"),
        )

        val dte = status.optJSONObject("dte")
        val dteUnit = dte?.optInt("unit", 1) ?: 1
        val dteVal = dte?.optDouble("value")?.takeIf { !it.isNaN() && it in 0.0..4094.0 }
            ?.let { if (dteUnit == 2 || dteUnit == 3) round1(it * 1.60934) else round1(it) }
        val odoUnit = odometerObj?.optInt("unit", 1) ?: 1
        val odoVal = (
            odometerObj?.optDouble("value")?.takeIf { !it.isNaN() }
                ?: odometerDirectKm
            )?.let { if (odoUnit == 2 || odoUnit == 3) round1(it * 1.60934) else round1(it) }
        val fuelLevel = status.optDouble("fuelLevel").takeIf { !it.isNaN() && it in 0.0..100.0 }
        val rawEvSoc = status.optJSONObject("evStatus")?.optInt("batteryStatus", -1)
        // MHEV/ICE vehicles may carry evStatus.batteryStatus=0; only expose evBatteryPercent for true EV/PHEV
        val evSoc = rawEvSoc?.takeIf { soc ->
            soc in 1..100 || (soc == 0 && fuelLevel == null)
        }

        val powertrain = PowertrainStatus(
            engineRunning = status.optNullableBool("engine"),
            fuelLevelPercent = fuelLevel,
            fuelRangeKm = dteVal,
            evBatteryPercent = evSoc,
            odometerKm = resolvedOdometerKm ?: odoVal?.takeIf { it > 0.0 },
        )

        val batSoc = status.optJSONObject("battery")?.optInt("batSoc", -1)?.takeIf { it in 0..100 }
        val battery12V = Battery12VStatus(
            socPercent = batSoc,
            warning = batSoc != null && batSoc < 70,
        )

        val lamp = status.optJSONObject("tirePressureLamp")
        val lowWarning = listOf(
            "tirePressureLampAll",
            "tirePressureLampFL",
            "tirePressureLampFR",
            "tirePressureLampRL",
            "tirePressureLampRR",
        ).any { key -> (lamp?.optInt(key, 0) ?: 0) != 0 }
        val tires = resolveTiresWithSentinelFallback(
            fl = null,
            fr = null,
            rl = null,
            rr = null,
            lowWarning = lowWarning,
            measuredAtCandidate = lastUpdatedIso ?: fetchedIso,
            previousTires = previousSnapshot?.tires,
        )

        val airTempObj = status.optJSONObject("airTemp")
        val hexTemp = airTempObj?.optString("value")?.takeIf { it.isNotBlank() }
        val tempUnit = airTempObj?.optInt("unit", 0) ?: 0
        val parsedTemp = parseLegacyHexTemp(hexTemp, tempUnit)
        val climate = ClimateStatus(
            airCtrlOn = status.optNullableBool("airCtrlOn") == true,
            defrostOn = status.optNullableBool("defrost") == true,
            rearWindowHeatingOn = (status.optInt("sideBackWindowHeat", 0) != 0),
            targetTempC = parsedTemp,
        )

        val vehicleLoc = vehicleLocationObj?.optJSONObject("coord")
            ?: status.optJSONObject("vehicleLocation")?.optJSONObject("coord")
        val location = parseLocation(
            parkedCoord = parkedCoord,
            fallbackLat = vehicleLoc?.optDouble("lat")?.takeIf { !it.isNaN() },
            fallbackLon = vehicleLoc?.optDouble("lon")?.takeIf { !it.isNaN() },
            fallbackTime = lastUpdatedIso,
        )

        val diagnostics = VehicleDiagnostics(
            engineWarning = status.optFlagTrue("engineWarning") == true,
            absWarning = status.optFlagTrue("absWarning") == true,
            lowWasherFluid = status.optFlagTrue("washerFluidStatus") == true,
            brakeFluidWarning = status.optFlagTrue("brakeOilStatus") == true,
            smartKeyBatteryWarning = status.optFlagTrue("smartKeyBatteryWarningStatus") == true,
            fuelLowWarning = status.optFlagTrue("lowFuelLight") == true || (fuelLevel != null && fuelLevel < 12.0),
            lampWarning = status.optFlagTrue("lampWireStatus") == true,
            tirePressureLowFl = (lamp?.optInt("tirePressureLampFL", 0) ?: 0) != 0,
            tirePressureLowFr = (lamp?.optInt("tirePressureLampFR", 0) ?: 0) != 0,
            tirePressureLowRl = (lamp?.optInt("tirePressureLampRL", 0) ?: 0) != 0,
            tirePressureLowRr = (lamp?.optInt("tirePressureLampRR", 0) ?: 0) != 0,
        )

        return VehicleSnapshot(
            vehicleId = vehicleId,
            nickname = nickname,
            lastUpdatedAt = lastUpdatedIso,
            fetchedAt = fetchedIso,
            isCached = isCached,
            doors = doors,
            windows = windows,
            powertrain = powertrain,
            battery12V = battery12V,
            tires = tires,
            climate = climate,
            location = location,
            quota = rateLimitGuard.currentQuota(),
            diagnostics = diagnostics,
            driverProfile = driverProfile,
        )
    }

    private fun parseCcs2WindowOpen(node: JSONObject?): Boolean? {
        if (node == null) return null
        val hasOpen = node.has("Open") && !node.isNull("Open")
        val hasLevel = node.has("OpenLevel") && !node.isNull("OpenLevel")
        if (!hasOpen && !hasLevel) return null
        val isOpen = node.optInt("Open", 0) != 0 || node.optBoolean("Open", false)
        val level = node.optInt("OpenLevel", 0)
        return isOpen || level > 0
    }

    /**
     * Converts raw CCS2 tire pressure (`Chassis.Axle.*.Tire.Pressure`) to `bar`:
     * - Any raw value `>= 250` (including the 255 parked sentinel) returns `null`.
     * - `0` (PSI): `raw * 0.0689476`
     * - `1` (KPA): handles both CCS2 5-kPa step encoding (`raw <= 100` -> `raw * 5.0 / 100.0`)
     *   and direct kPa (`raw > 100` -> `raw / 100.0`)
     * - `2` (BAR): handles integer tenths (`24 -> 2.4`) and decimal bar (`2.4 -> 2.4`)
     */
    internal fun parseCcs2TirePressureBar(tireObj: JSONObject?, pressureUnit: Int): Double? {
        if (tireObj == null || !tireObj.has("Pressure") || tireObj.isNull("Pressure")) return null
        val raw = tireObj.optDouble("Pressure", Double.NaN)
        if (raw.isNaN() || raw <= 0.0 || raw >= 250.0) {
            return null
        }
        val bar = when (pressureUnit) {
            0 -> raw * PSI_TO_BAR
            1 -> if (raw <= 100.0) (raw * 5.0) / 100.0 else raw / 100.0
            2 -> if (raw >= 10.0) raw * 0.1 else raw
            else -> if (raw <= 10.0) raw else raw * 0.1
        }
        if (bar <= 0.0 || bar > 10.0) return null
        return (bar * 100.0).roundToInt() / 100.0
    }

    private fun resolveTiresWithSentinelFallback(
        fl: Double?,
        fr: Double?,
        rl: Double?,
        rr: Double?,
        lowWarning: Boolean,
        measuredAtCandidate: String,
        previousTires: TiresStatus?,
    ): TiresStatus {
        return if (fl != null && fr != null && rl != null && rr != null) {
            TiresStatus(
                frontLeftBar = fl,
                frontRightBar = fr,
                rearLeftBar = rl,
                rearRightBar = rr,
                lowPressureWarning = lowWarning,
                measuredAt = measuredAtCandidate,
            )
        } else if (previousTires != null) {
            TiresStatus(
                frontLeftBar = fl ?: previousTires.frontLeftBar,
                frontRightBar = fr ?: previousTires.frontRightBar,
                rearLeftBar = rl ?: previousTires.rearLeftBar,
                rearRightBar = rr ?: previousTires.rearRightBar,
                lowPressureWarning = lowWarning,
                measuredAt = previousTires.measuredAt,
            )
        } else {
            TiresStatus(
                frontLeftBar = fl,
                frontRightBar = fr,
                rearLeftBar = rl,
                rearRightBar = rr,
                lowPressureWarning = lowWarning,
                measuredAt = null,
            )
        }
    }

    private fun parseLocation(
        parkedCoord: JSONObject?,
        fallbackLat: Double?,
        fallbackLon: Double?,
        fallbackTime: String?,
    ): LocationStatus {
        val coord = parkedCoord?.optJSONObject("coord")
        val parkLat = coord?.optDouble("lat")?.takeIf { !it.isNaN() }
        val parkLon = coord?.optDouble("lon")?.takeIf { !it.isNaN() }
        val parkTime = parseTimestampUtc(
            raw = parkedCoord?.optString("time")?.ifBlank { null },
            compactZone = EU_BERLIN_ZONE,
        )

        return if (parkLat != null && parkLon != null) {
            LocationStatus(
                latitude = parkLat,
                longitude = parkLon,
                updatedAt = parkTime ?: fallbackTime,
            )
        } else {
            LocationStatus(
                latitude = fallbackLat,
                longitude = fallbackLon,
                updatedAt = fallbackTime,
            )
        }
    }

    private fun parseLegacyHexTemp(raw: String?, unit: Int): Double? {
        if (raw.isNullOrBlank()) return null
        val index = runCatching {
            raw.replace("H", "", ignoreCase = true).trim().toInt(16)
        }.getOrNull() ?: return null
        val tempC = 14.0 + (index * 0.5)
        return if (unit == 1) round1((tempC - 32.0) * 5.0 / 9.0) else round1(tempC)
    }

    private fun parseTimestampUtc(
        raw: String?,
        compactZone: ZoneId = ZoneOffset.UTC,
    ): String? {
        if (raw.isNullOrBlank()) return null
        runCatching { return Instant.parse(raw).toString() }
        val hasZulu = raw.endsWith("Z", ignoreCase = true)
        val compact = raw.replace("-", "").replace("T", "").replace(":", "").replace("Z", "")
        if (compact.length >= 14 && compact.take(14).all { it.isDigit() }) {
            return runCatching {
                val ldt = LocalDateTime.parse(
                    compact.take(14),
                    DateTimeFormatter.ofPattern("yyyyMMddHHmmss"),
                )
                val zone = if (hasZulu) ZoneOffset.UTC else compactZone
                ldt.atZone(zone).toInstant().toString()
            }.getOrNull()
        }
        return runCatching {
            val zdt = Instant.from(DateTimeFormatter.RFC_1123_DATE_TIME.parse(raw))
            zdt.toString()
        }.getOrNull()
    }

    private fun JSONObject.optFlagTrue(key: String): Boolean? = optNullableBool(key)

    private fun JSONObject.optNullableBool(key: String): Boolean? {
        if (!has(key) || isNull(key)) return null
        val raw = opt(key)
        return when (raw) {
            is Boolean -> raw
            is Number -> raw.toInt() != 0
            is String -> when (raw.lowercase()) {
                "true", "1" -> true
                "false", "0" -> false
                else -> null
            }
            else -> null
        }
    }

    private fun round1(value: Double): Double = (value * 10.0).roundToInt() / 10.0

    private fun parseDriverProfile(
        resMsg: JSONObject,
        ccs2Vehicle: JSONObject?,
        valetOrProfileRoot: JSONObject?,
    ): DriverProfileStatus {
        val extraMsg = valetOrProfileRoot?.optJSONObject("resMsg") ?: valetOrProfileRoot
        val service = ccs2Vehicle?.optJSONObject("Service")
        val drvObj = ccs2Vehicle?.optJSONObject("DriverProfile")
            ?: service?.optJSONObject("DriverProfile")
            ?: resMsg.optJSONObject("drvProfile")
            ?: resMsg.optJSONObject("userProfile")
            ?: extraMsg?.optJSONObject("userProfile")
            ?: extraMsg

        val valetFlag = listOfNotNull(
            ccs2Vehicle?.optFlagTrue("ValetMode"),
            service?.optJSONObject("Valet")?.optFlagTrue("State"),
            service?.optJSONObject("Valet")?.optFlagTrue("Active"),
            resMsg.optFlagTrue("valetMode"),
            resMsg.optFlagTrue("ValetMode"),
            extraMsg?.optFlagTrue("valetMode"),
            extraMsg?.optFlagTrue("valetState"),
            extraMsg?.optFlagTrue("active"),
        ).any { it }

        val rawSlot = drvObj?.opt("profileId")
            ?: drvObj?.opt("activeProfile")
            ?: drvObj?.opt("ActiveProfile")
            ?: drvObj?.opt("slot")
            ?: resMsg.opt("drvProfile")
            ?: resMsg.opt("userProfile")
            ?: resMsg.opt("profileId")
            ?: extraMsg?.opt("profileId")
            ?: extraMsg?.opt("driverProfile")

        val slot = if (valetFlag) {
            DriverProfileSlot.VALET
        } else {
            when (rawSlot?.toString()?.trim()?.lowercase()) {
                "1", "driver1", "driver 1", "driver_1", "profile1", "profile 1" -> DriverProfileSlot.DRIVER_1
                "2", "driver2", "driver 2", "driver_2", "profile2", "profile 2" -> DriverProfileSlot.DRIVER_2
                "3", "guest", "guest_mode", "guest mode" -> DriverProfileSlot.GUEST
                "4", "valet", "valet_mode", "valet mode" -> DriverProfileSlot.VALET
                else -> DriverProfileSlot.UNKNOWN
            }
        }

        val cloudName = listOf("profileName", "driverName", "name", "userName")
            .firstNotNullOfOrNull { key ->
                drvObj?.optString(key)?.takeIf { it.isNotBlank() && it != "null" }
                    ?: extraMsg?.optString(key)?.takeIf { it.isNotBlank() && it != "null" }
            }

        val speedCandidates = listOfNotNull(
            ccs2Vehicle?.optJSONObject("Drivetrain")?.optDouble("Speed", Double.NaN),
            ccs2Vehicle?.optJSONObject("Location")?.optJSONObject("Speed")?.optDouble("Value", Double.NaN),
            resMsg.optJSONObject("vehicleStatusInfo")?.optJSONObject("vehicleStatus")?.optDouble("speed", Double.NaN),
            extraMsg?.optDouble("speed", Double.NaN),
            extraMsg?.optDouble("maxSpeed", Double.NaN),
        )
        val speedKmh = speedCandidates
            .firstOrNull { !it.isNaN() && it in 0.0..300.0 }
            ?.let(::round1)

        return DriverProfileStatus(
            slot = slot,
            cloudName = cloudName,
            valetModeActive = valetFlag || slot == DriverProfileSlot.VALET,
            speedKmh = speedKmh,
        )
    }

    companion object {
        private const val PSI_TO_BAR = 0.0689476
        private val EU_BERLIN_ZONE: ZoneId = ZoneId.of("Europe/Berlin")

        fun parseCcncSoftwareInfo(root: JSONObject): CcncSoftwareInfo {
            val resMsg = root.optJSONObject("resMsg") ?: root
            val info = resMsg.optJSONObject("softwareInfo")
                ?: resMsg.optJSONObject("deviceInfo")
                ?: resMsg.optJSONObject("state")?.optJSONObject("Vehicle")
                    ?.optJSONObject("Service")?.optJSONObject("ConnectedCar")
                ?: resMsg

            val fw = listOf(
                "swVersion", "softwareVersion", "firmwareVersion",
                "headUnitSwVersion", "ccncVersion", "navigationSwVersion", "swVer",
            ).firstNotNullOfOrNull { key ->
                info.optString(key).takeIf { it.isNotBlank() && it != "null" }
                    ?: resMsg.optString(key).takeIf { it.isNotBlank() && it != "null" }
            }

            val mapVer = listOf("mapVersion", "naviMapVersion", "mapVer")
                .firstNotNullOfOrNull { key ->
                    info.optString(key).takeIf { it.isNotBlank() && it != "null" }
                        ?: resMsg.optString(key).takeIf { it.isNotBlank() && it != "null" }
                }

            val otaRaw = info.opt("softwareUpdateRequired")
                ?: info.opt("otaAvailable")
                ?: info.opt("updateAvailable")
                ?: resMsg.opt("softwareUpdateRequired")
                ?: resMsg.opt("otaAvailable")
            val otaRequired = when (otaRaw) {
                is Boolean -> otaRaw
                is Number -> otaRaw.toInt() == 1
                is String -> otaRaw.equals("1", ignoreCase = true) || otaRaw.equals("true", ignoreCase = true)
                else -> false
            }

            return CcncSoftwareInfo(
                firmwareVersion = fw,
                mapVersion = mapVer,
                otaAvailable = otaRequired,
            )
        }
    }
}

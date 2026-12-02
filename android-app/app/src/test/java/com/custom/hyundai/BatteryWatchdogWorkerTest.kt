package com.custom.hyundai

import com.custom.hyundai.data.remote.CommandPollResult
import com.custom.hyundai.data.remote.ControlTokenResult
import com.custom.hyundai.data.remote.TelematicsRepository
import com.custom.hyundai.domain.Battery12VStatus
import com.custom.hyundai.domain.CcncSoftwareInfo
import com.custom.hyundai.domain.ClimateStatus
import com.custom.hyundai.domain.DoorsStatus
import com.custom.hyundai.domain.DriverProfileSlot
import com.custom.hyundai.domain.DriverProfileStatus
import com.custom.hyundai.domain.LocationStatus
import com.custom.hyundai.domain.PowertrainStatus
import com.custom.hyundai.domain.QuotaStatus
import com.custom.hyundai.domain.TiresStatus
import com.custom.hyundai.domain.VehicleSnapshot
import com.custom.hyundai.domain.VehicleSummary
import com.custom.hyundai.domain.WindowsStatus
import com.custom.hyundai.notifications.NotificationHelper
import com.custom.hyundai.worker.WatchdogAlertStateStore
import com.custom.hyundai.worker.WatchdogEvaluator
import com.custom.hyundai.worker.WatchdogNotifier
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset

class BatteryWatchdogWorkerTest {

    private class FakeRepository(var snapshot: VehicleSnapshot) : TelematicsRepository {
        var cachedCalls = 0
        var forceRefreshCalls = 0

        override suspend fun discoverVehicles(): List<VehicleSummary> = emptyList()

        override suspend fun getCachedStatus(vehicleId: String?): VehicleSnapshot {
            cachedCalls++
            return snapshot
        }

        override suspend fun forceRefresh(vehicleId: String?): VehicleSnapshot {
            forceRefreshCalls++
            error("BatteryWatchdogWorker must never call forceRefresh()")
        }

        override suspend fun verifyPin(pin: String): ControlTokenResult =
            error("Unused in watchdog")

        override suspend fun lockDoors(controlToken: String, vehicleId: String?): String = ""
        override suspend fun unlockDoors(controlToken: String, vehicleId: String?): String = ""
        override suspend fun startDefrost(controlToken: String, vehicleId: String?): String = ""
        override suspend fun stopClimate(controlToken: String, vehicleId: String?): String = ""
        override suspend fun flashHazardLights(controlToken: String, vehicleId: String?): String = ""
        override suspend fun flashHornAndLights(controlToken: String, vehicleId: String?): String = ""
        override suspend fun closeWindows(controlToken: String, vehicleId: String?): String = ""
        override suspend fun openWindows(controlToken: String, vehicleId: String?): String = ""
        override suspend fun getDrivingHistory(
            yearMonth: String,
            dayYyyyMmDd: String?,
            vehicleId: String?,
        ) = com.custom.hyundai.domain.MonthlyTripSummary(yearMonth, 0.0, 0)
        override suspend fun sendPoiToVehicle(
            name: String,
            latitude: Double,
            longitude: Double,
            address: String?,
            vehicleId: String?,
        ): String = "OK"
        override suspend fun pollCommandStatus(actionId: String, vehicleId: String?): CommandPollResult =
            CommandPollResult.PENDING
    }

    private class InMemoryAlertStore : WatchdogAlertStateStore {
        private var lastUnlockedTs: String? = null
        private var lowBatteryActive = false

        override fun getLastUnlockedAlertTimestamp(): String? = lastUnlockedTs
        override fun setLastUnlockedAlertTimestamp(timestamp: String?) {
            lastUnlockedTs = timestamp
        }

        override fun isLowBatteryAlertActive(): Boolean = lowBatteryActive
        override fun setLowBatteryAlertActive(active: Boolean) {
            lowBatteryActive = active
        }
    }

    private data class PostedAlert(val id: Int, val title: String, val message: String)

    private fun buildSnapshot(
        locked: Boolean? = true,
        socPercent: Int? = 82,
        lastUpdatedAt: String = "2026-12-01T22:00:00Z",
    ) = VehicleSnapshot(
        vehicleId = "veh-nx4",
        nickname = "Hyundai Tucson",
        lastUpdatedAt = lastUpdatedAt,
        fetchedAt = lastUpdatedAt,
        isCached = true,
        doors = DoorsStatus(locked = locked),
        windows = WindowsStatus(),
        powertrain = PowertrainStatus(fuelLevelPercent = 72.0, fuelRangeKm = 380.0),
        battery12V = Battery12VStatus(socPercent = socPercent),
        tires = TiresStatus(),
        climate = ClimateStatus(),
        location = LocationStatus(),
        quota = QuotaStatus(wakeupsUsedToday = 0, wakeupsDailyLimit = 15),
    )

    @Test
    fun `watchdog calls getCachedStatus only and never calls forceRefresh`() = runTest {
        val repo = FakeRepository(buildSnapshot(locked = true, socPercent = 84))
        val alerts = mutableListOf<PostedAlert>()
        val clock = Clock.fixed(Instant.parse("2026-12-01T22:30:00Z"), ZoneOffset.UTC)

        val evaluator = WatchdogEvaluator(
            repository = repo,
            alertStore = InMemoryAlertStore(),
            notifier = WatchdogNotifier { id, title, msg -> alerts += PostedAlert(id, title, msg) },
            clock = clock,
            zoneId = ZoneOffset.UTC,
        )

        evaluator.runOnce()

        assertEquals(1, repo.cachedCalls)
        assertEquals(0, repo.forceRefreshCalls)
        assertEquals(0, alerts.size)
    }

    @Test
    fun `night unlocked alert fires between 21_00 and 07_00 for fresh snapshots and deduplicates per timestamp`() = runTest {
        val repo = FakeRepository(
            buildSnapshot(locked = false, socPercent = 82, lastUpdatedAt = "2026-12-01T21:15:00Z")
        )
        val alerts = mutableListOf<PostedAlert>()
        val clock = Clock.fixed(Instant.parse("2026-12-01T22:30:00Z"), ZoneOffset.UTC)

        val evaluator = WatchdogEvaluator(
            repository = repo,
            alertStore = InMemoryAlertStore(),
            notifier = WatchdogNotifier { id, title, msg -> alerts += PostedAlert(id, title, msg) },
            clock = clock,
            zoneId = ZoneOffset.UTC,
        )

        evaluator.runOnce()
        evaluator.runOnce() // same lastUpdatedAt -> deduplicated

        assertEquals(1, alerts.size)
        assertEquals(NotificationHelper.NOTIF_ID_NIGHT_UNLOCKED, alerts.single().id)
        assertEquals("Tucson Left Unlocked", alerts.single().title)

        // New unlocked telemetry timestamp -> allowed to alert again
        repo.snapshot = buildSnapshot(locked = false, socPercent = 82, lastUpdatedAt = "2026-12-01T22:20:00Z")
        evaluator.runOnce()
        assertEquals(2, alerts.size)
    }

    @Test
    fun `night unlocked alert stays silent during daytime or when snapshot is older than 6 hours`() = runTest {
        val store = InMemoryAlertStore()
        val alerts = mutableListOf<PostedAlert>()

        // Case 1: Daytime (14:00), fresh unlocked snapshot -> silent
        val dayClock = Clock.fixed(Instant.parse("2026-12-01T14:00:00Z"), ZoneOffset.UTC)
        val dayRepo = FakeRepository(
            buildSnapshot(locked = false, socPercent = 80, lastUpdatedAt = "2026-12-01T13:30:00Z")
        )
        WatchdogEvaluator(
            repository = dayRepo,
            alertStore = store,
            notifier = WatchdogNotifier { id, title, msg -> alerts += PostedAlert(id, title, msg) },
            clock = dayClock,
            zoneId = ZoneOffset.UTC,
        ).runOnce()
        assertEquals(0, alerts.size)

        // Case 2: Night (02:00), stale snapshot > 6 hours old -> silent
        val nightClock = Clock.fixed(Instant.parse("2026-12-02T02:00:00Z"), ZoneOffset.UTC)
        val staleRepo = FakeRepository(
            buildSnapshot(locked = false, socPercent = 80, lastUpdatedAt = "2026-12-01T19:00:00Z")
        )
        WatchdogEvaluator(
            repository = staleRepo,
            alertStore = store,
            notifier = WatchdogNotifier { id, title, msg -> alerts += PostedAlert(id, title, msg) },
            clock = nightClock,
            zoneId = ZoneOffset.UTC,
        ).runOnce()
        assertEquals(0, alerts.size)
    }

    @Test
    fun `low 12V battery alert fires below 70 percent and deduplicates until recovery above 75 percent`() = runTest {
        val repo = FakeRepository(buildSnapshot(locked = true, socPercent = 68))
        val alerts = mutableListOf<PostedAlert>()
        val clock = Clock.fixed(Instant.parse("2026-12-01T12:00:00Z"), ZoneOffset.UTC)

        val evaluator = WatchdogEvaluator(
            repository = repo,
            alertStore = InMemoryAlertStore(),
            notifier = WatchdogNotifier { id, title, msg -> alerts += PostedAlert(id, title, msg) },
            clock = clock,
            zoneId = ZoneOffset.UTC,
        )

        evaluator.runOnce()
        assertEquals(1, alerts.size)
        assertEquals("Tucson 12V Battery Low: 68%", alerts[0].title)

        // Still below 70% -> deduplicated
        repo.snapshot = buildSnapshot(locked = true, socPercent = 66)
        evaluator.runOnce()
        assertEquals(1, alerts.size)

        // Within hysteresis band (73%) -> still suppressed, does not re-arm yet
        repo.snapshot = buildSnapshot(locked = true, socPercent = 73)
        evaluator.runOnce()
        repo.snapshot = buildSnapshot(locked = true, socPercent = 67)
        evaluator.runOnce()
        assertEquals(1, alerts.size)

        // Recovers above 75% -> re-arms alert
        repo.snapshot = buildSnapshot(locked = true, socPercent = 78)
        evaluator.runOnce()
        repo.snapshot = buildSnapshot(locked = true, socPercent = 69)
        evaluator.runOnce()
        assertEquals(2, alerts.size)
        assertEquals("Tucson 12V Battery Low: 69%", alerts[1].title)
    }

    @Test
    fun `OTA update ready and firmware version change fire heads-up notifications`() = runTest {
        val alerts = mutableListOf<PostedAlert>()
        val store = object : WatchdogAlertStateStore {
            var fw: String? = "NX4e_P.EUR.ccNC.001.001"
            var map: String? = null
            var ota = false
            override fun getLastUnlockedAlertTimestamp(): String? = null
            override fun setLastUnlockedAlertTimestamp(timestamp: String?) {}
            override fun isLowBatteryAlertActive(): Boolean = false
            override fun setLowBatteryAlertActive(active: Boolean) {}
            override fun getCcncFirmwareVersion(): String? = fw
            override fun setCcncFirmwareVersion(version: String?) { fw = version }
            override fun getCcncMapVersion(): String? = map
            override fun setCcncMapVersion(version: String?) { map = version }
            override fun isCcncOtaAvailable(): Boolean = ota
            override fun setCcncOtaAvailable(available: Boolean) { ota = available }
        }
        val evaluator = WatchdogEvaluator(
            repository = FakeRepository(buildSnapshot(locked = true, socPercent = 85)),
            alertStore = store,
            notifier = WatchdogNotifier { id, title, msg -> alerts += PostedAlert(id, title, msg) },
        )

        evaluator.evaluateCcncSoftware(CcncSoftwareInfo("NX4e_P.EUR.ccNC.001.001", "EUR.18", otaAvailable = true))
        assertEquals(1, alerts.size)
        assertEquals("Tucson ccNC Update Ready", alerts[0].title)

        evaluator.evaluateCcncSoftware(CcncSoftwareInfo("NX4e_P.EUR.ccNC.001.002", "EUR.18", otaAvailable = false))
        assertEquals(2, alerts.size)
        assertEquals("Tucson ccNC Updated", alerts[1].title)
    }

    @Test
    fun `Valet mode geofence breach and speeding fire Tucson Valet Alert`() = runTest {
        val alerts = mutableListOf<PostedAlert>()
        val store = object : WatchdogAlertStateStore {
            var sig: String? = null
            override fun getLastUnlockedAlertTimestamp(): String? = null
            override fun setLastUnlockedAlertTimestamp(timestamp: String?) {}
            override fun isLowBatteryAlertActive(): Boolean = false
            override fun setLowBatteryAlertActive(active: Boolean) {}
            override fun isValetAlertEnabled(): Boolean = true
            override fun getValetGeofenceRadiusMeters(): Int = 500
            override fun getValetMaxSpeedKmh(): Int = 90
            override fun getValetAnchorLat(): Double = 45.6500
            override fun getValetAnchorLon(): Double = 25.6000
            override fun getLastValetAlertSignature(): String? = sig
            override fun setLastValetAlertSignature(sig: String?) { this.sig = sig }
        }
        val evaluator = WatchdogEvaluator(
            repository = FakeRepository(buildSnapshot(locked = true, socPercent = 85)),
            alertStore = store,
            notifier = WatchdogNotifier { id, title, msg -> alerts += PostedAlert(id, title, msg) },
        )

        val valetSnap = buildSnapshot(locked = false, socPercent = 85).copy(
            location = LocationStatus(latitude = 45.6700, longitude = 25.6000),
            driverProfile = DriverProfileStatus(
                slot = DriverProfileSlot.VALET,
                valetModeActive = true,
                speedKmh = 112.0,
            ),
        )
        evaluator.evaluateValetAndGuestAlerts(valetSnap)
        evaluator.evaluateValetAndGuestAlerts(valetSnap) // deduplicated

        assertEquals(1, alerts.size)
        assertEquals("Tucson Valet Alert", alerts[0].title)
        assertEquals(true, alerts[0].message.contains("112 km/h"))
        assertEquals(true, alerts[0].message.contains("500m geofence"))
    }
}

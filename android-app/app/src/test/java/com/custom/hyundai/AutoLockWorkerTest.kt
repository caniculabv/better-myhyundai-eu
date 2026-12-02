package com.custom.hyundai

import com.custom.hyundai.data.remote.CommandPollResult
import com.custom.hyundai.data.remote.ControlTokenResult
import com.custom.hyundai.data.remote.TelematicsRepository
import com.custom.hyundai.domain.Battery12VStatus
import com.custom.hyundai.domain.ClimateStatus
import com.custom.hyundai.domain.DoorsStatus
import com.custom.hyundai.domain.LocationStatus
import com.custom.hyundai.domain.PowertrainStatus
import com.custom.hyundai.domain.QuotaStatus
import com.custom.hyundai.domain.TiresStatus
import com.custom.hyundai.domain.VehicleSnapshot
import com.custom.hyundai.domain.VehicleSummary
import com.custom.hyundai.domain.WindowsStatus
import com.custom.hyundai.worker.AutoLockExecutor
import com.custom.hyundai.worker.AutoLockMatcher
import com.custom.hyundai.worker.AutoLockOutcome
import com.custom.hyundai.worker.AutoLockStateStore
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AutoLockWorkerTest {

    private class FakeAutoLockStore(
        var enabled: Boolean = true,
        var addr: String? = "AA:BB:CC:DD:EE:FF",
        var btName: String? = "TUCSON",
        var connected: Boolean = false,
        var storedPin: String? = "1234",
        var delaySec: Int = 30,
    ) : AutoLockStateStore {
        override fun isAutoLockEnabled() = enabled
        override fun getTargetBtAddress() = addr
        override fun getTargetBtName() = btName
        override fun isCarBluetoothConnected() = connected
        override fun setCarBluetoothConnected(connected: Boolean) {
            this.connected = connected
        }

        override fun hasCredentialsAndPin() = !storedPin.isNullOrBlank()
        override fun getPin() = storedPin
        override fun getAutoLockDelaySeconds() = delaySec
    }

    private class FakeAutoLockRepo(
        var locked: Boolean?,
        var doorsOverride: DoorsStatus? = null,
        var engineRunning: Boolean? = null,
    ) : TelematicsRepository {
        var cachedCalls = 0
        var verifyPinCalls = 0
        var lockCalls = 0

        override suspend fun discoverVehicles(): List<VehicleSummary> = emptyList()
        override suspend fun getCachedStatus(vehicleId: String?): VehicleSnapshot {
            cachedCalls++
            return VehicleSnapshot(
                vehicleId = "veh-nx4",
                nickname = "Hyundai Tucson",
                lastUpdatedAt = "2026-12-01T21:00:00Z",
                fetchedAt = "2026-12-01T21:00:05Z",
                isCached = true,
                doors = doorsOverride ?: DoorsStatus(locked = locked),
                windows = WindowsStatus(),
                powertrain = PowertrainStatus(
                    fuelLevelPercent = 70.0,
                    engineRunning = engineRunning,
                ),
                battery12V = Battery12VStatus(socPercent = 82),
                tires = TiresStatus(),
                climate = ClimateStatus(),
                location = LocationStatus(),
                quota = QuotaStatus(0, 15, null),
            )
        }

        override suspend fun forceRefresh(vehicleId: String?): VehicleSnapshot =
            error("AutoLock must never call forceRefresh()")

        override suspend fun verifyPin(pin: String): ControlTokenResult {
            verifyPinCalls++
            return ControlTokenResult("ctrl-1", Long.MAX_VALUE)
        }

        override suspend fun lockDoors(controlToken: String, vehicleId: String?): String {
            lockCalls++
            locked = true
            return "msg-autolock-1"
        }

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
            CommandPollResult.SUCCESS
    }

    @Test
    fun `AutoLockMatcher matches paired car MAC or device name case-insensitively`() {
        val store = FakeAutoLockStore(addr = "AA:BB:CC:DD:EE:FF", btName = "TUCSON")
        assertTrue(AutoLockMatcher.matchesPairedCar(store, "aa:bb:cc:dd:ee:ff", null))
        assertFalse(AutoLockMatcher.matchesPairedCar(store, "11:22:33:44:55:66", "TUCSON"))

        store.addr = null
        assertTrue(AutoLockMatcher.matchesPairedCar(store, "11:22:33:44:55:66", "tucson"))
    }

    @Test
    fun `AutoLock locks and notifies only when disconnected and unlocked`() = runTest {
        val store = FakeAutoLockStore(enabled = true, connected = false)
        val repo = FakeAutoLockRepo(locked = false)
        val alerts = mutableListOf<Pair<String, String>>()

        val outcome = AutoLockExecutor(
            store = store,
            repository = repo,
            notifyLocked = { t, m -> alerts += t to m },
            pollIntervalMs = 0L,
        ).executeIfStillDisconnectedAndUnlocked()

        assertEquals(AutoLockOutcome.LOCKED_AND_NOTIFIED, outcome)
        assertEquals(2, repo.cachedCalls)
        assertEquals(1, repo.verifyPinCalls)
        assertEquals(1, repo.lockCalls)
        assertEquals("Tucson Auto-Locked", alerts.single().first)
    }

    @Test
    fun `AutoLock skips if doors already locked or if Bluetooth reconnected`() = runTest {
        val store = FakeAutoLockStore(enabled = true, connected = false)
        val alreadyLockedRepo = FakeAutoLockRepo(locked = true)
        val alerts = mutableListOf<Pair<String, String>>()

        val outcomeAlreadyLocked = AutoLockExecutor(
            store = store,
            repository = alreadyLockedRepo,
            notifyLocked = { t, m -> alerts += t to m },
            pollIntervalMs = 0L,
        ).executeIfStillDisconnectedAndUnlocked()

        assertEquals(AutoLockOutcome.SKIPPED_ALREADY_LOCKED, outcomeAlreadyLocked)
        assertEquals(0, alreadyLockedRepo.lockCalls)
        assertEquals(0, alerts.size)

        store.connected = true
        val unlockedRepo = FakeAutoLockRepo(locked = false)
        val outcomeReconnected = AutoLockExecutor(
            store = store,
            repository = unlockedRepo,
            notifyLocked = { t, m -> alerts += t to m },
            pollIntervalMs = 0L,
        ).executeIfStillDisconnectedAndUnlocked()

        assertEquals(AutoLockOutcome.SKIPPED_RECONNECTED, outcomeReconnected)
        assertEquals(0, unlockedRepo.cachedCalls)
        assertEquals(0, unlockedRepo.lockCalls)
    }

    @Test
    fun `AutoLock aborts stale retries older than maxAgeMs without waking or locking`() = runTest {
        val store = FakeAutoLockStore(enabled = true, connected = false)
        val repo = FakeAutoLockRepo(locked = false)
        val alerts = mutableListOf<Pair<String, String>>()

        val disconnectedAt = 1_000_000L
        val fourMinutesLater = disconnectedAt + 240_000L

        val outcome = AutoLockExecutor(
            store = store,
            repository = repo,
            notifyLocked = { t, m -> alerts += t to m },
            pollIntervalMs = 0L,
            nowEpochMs = { fourMinutesLater },
        ).executeIfStillDisconnectedAndUnlocked(
            disconnectedAtEpochMs = disconnectedAt,
            maxAgeMs = 180_000L,
        )

        assertEquals(AutoLockOutcome.SKIPPED_STALE_RETRY, outcome)
        assertEquals(0, repo.cachedCalls)
        assertEquals(0, repo.lockCalls)
        assertEquals(0, alerts.size)
    }

    @Test
    fun `disconnecting Bluetooth headphones does not match paired car`() {
        val store = FakeAutoLockStore(addr = "AA:BB:CC:DD:EE:FF", btName = "TUCSON")
        assertFalse(
            AutoLockMatcher.matchesPairedCar(
                store = store,
                deviceAddress = "11:22:33:44:55:66",
                deviceName = "Sony WH-1000XM5",
            ),
        )
        // Even if headphones somehow had the same name, MAC address must match when targetAddr is configured
        assertFalse(
            AutoLockMatcher.matchesPairedCar(
                store = store,
                deviceAddress = "11:22:33:44:55:66",
                deviceName = "TUCSON",
            ),
        )
    }

    @Test
    fun `AutoLock skips when phone Bluetooth adapter is turned off`() = runTest {
        val store = FakeAutoLockStore(enabled = true, connected = false)
        val repo = FakeAutoLockRepo(locked = false)
        val alerts = mutableListOf<Pair<String, String>>()

        val outcome = AutoLockExecutor(
            store = store,
            repository = repo,
            notifyLocked = { t, m -> alerts += t to m },
            pollIntervalMs = 0L,
            isBluetoothEnabled = { false },
        ).executeIfStillDisconnectedAndUnlocked()

        assertEquals(AutoLockOutcome.SKIPPED_BT_DISABLED, outcome)
        assertEquals(0, repo.cachedCalls)
        assertEquals(0, repo.lockCalls)
        assertEquals(0, alerts.size)
    }

    @Test
    fun `AutoLock skips when engine is still running`() = runTest {
        val store = FakeAutoLockStore(enabled = true, connected = false)
        val repo = FakeAutoLockRepo(locked = false, engineRunning = true)
        val alerts = mutableListOf<Pair<String, String>>()

        val outcome = AutoLockExecutor(
            store = store,
            repository = repo,
            notifyLocked = { t, m -> alerts += t to m },
            pollIntervalMs = 0L,
        ).executeIfStillDisconnectedAndUnlocked()

        assertEquals(AutoLockOutcome.SKIPPED_ENGINE_RUNNING, outcome)
        assertEquals(1, repo.cachedCalls)
        assertEquals(0, repo.lockCalls)
        assertEquals(0, alerts.size)
    }

    @Test
    fun `AutoLock skips and warns when a door, trunk, or hood is open`() = runTest {
        val store = FakeAutoLockStore(enabled = true, connected = false)
        val repo = FakeAutoLockRepo(
            locked = false,
            doorsOverride = DoorsStatus(locked = false, trunkOpen = true),
        )
        val lockAlerts = mutableListOf<Pair<String, String>>()
        val openAlerts = mutableListOf<Pair<String, String>>()

        val outcome = AutoLockExecutor(
            store = store,
            repository = repo,
            notifyLocked = { t, m -> lockAlerts += t to m },
            pollIntervalMs = 0L,
            notifySkippedOpen = { t, m -> openAlerts += t to m },
        ).executeIfStillDisconnectedAndUnlocked()

        assertEquals(AutoLockOutcome.SKIPPED_DOOR_OPEN, outcome)
        assertEquals(1, repo.cachedCalls)
        assertEquals(0, repo.lockCalls)
        assertEquals(0, lockAlerts.size)
        assertEquals(1, openAlerts.size)
    }

    @Test
    fun `AutoLock skips when target car Bluetooth MAC and name are unconfigured`() = runTest {
        val store = FakeAutoLockStore(enabled = true, addr = null, btName = null, connected = false)
        val repo = FakeAutoLockRepo(locked = false)
        val alerts = mutableListOf<Pair<String, String>>()

        val outcome = AutoLockExecutor(
            store = store,
            repository = repo,
            notifyLocked = { t, m -> alerts += t to m },
            pollIntervalMs = 0L,
        ).executeIfStillDisconnectedAndUnlocked()

        assertEquals(AutoLockOutcome.SKIPPED_DISABLED_OR_UNCONFIGURED, outcome)
        assertEquals(0, repo.cachedCalls)
        assertEquals(0, repo.lockCalls)
        assertEquals(0, alerts.size)
    }
}

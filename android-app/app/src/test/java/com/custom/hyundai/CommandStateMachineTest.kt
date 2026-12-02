package com.custom.hyundai

import com.custom.hyundai.data.auth.AuthFlow
import com.custom.hyundai.data.auth.CredentialStore
import com.custom.hyundai.data.auth.EuOAuthManager
import com.custom.hyundai.data.auth.StoredTokens
import com.custom.hyundai.data.local.SnapshotCache
import com.custom.hyundai.data.remote.CommandPollResult
import com.custom.hyundai.data.remote.ControlTokenResult
import com.custom.hyundai.data.remote.DirectEuApiClient
import com.custom.hyundai.data.remote.TelematicsRepository
import com.custom.hyundai.domain.Battery12VStatus
import com.custom.hyundai.domain.ClimateStatus
import com.custom.hyundai.domain.CommandStateMachine
import com.custom.hyundai.domain.CommandUiState
import com.custom.hyundai.domain.DoorsStatus
import com.custom.hyundai.domain.LocationStatus
import com.custom.hyundai.domain.PowertrainStatus
import com.custom.hyundai.domain.QuotaStatus
import com.custom.hyundai.domain.RateLimitExceededException
import com.custom.hyundai.domain.RateLimitGuard
import com.custom.hyundai.domain.SubscriptionEntitlementException
import com.custom.hyundai.domain.TiresStatus
import com.custom.hyundai.domain.VehicleCommand
import com.custom.hyundai.domain.VehicleDeepSleepException
import com.custom.hyundai.domain.VehicleSnapshot
import com.custom.hyundai.domain.VehicleSummary
import com.custom.hyundai.domain.WindowsStatus
import com.custom.hyundai.security.BiometricPinAuthorizer
import com.custom.hyundai.security.ControlTokenAuthorizer
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.concurrent.atomic.AtomicInteger

@OptIn(ExperimentalCoroutinesApi::class)
class CommandStateMachineTest {

    @get:Rule
    val tempDir = TemporaryFolder()

    private class MutableClock(private var now: Instant) : Clock() {
        override fun getZone() = ZoneOffset.UTC
        override fun withZone(zone: java.time.ZoneId) = this
        override fun instant(): Instant = now
        fun advanceSeconds(sec: Long) {
            now = now.plusSeconds(sec)
        }
    }

    private class FakeAuthorizer(
        private val biometricRequired: Boolean = false,
        private val controlToken: String = "ctrl-token-1",
    ) : ControlTokenAuthorizer {
        var verifyCalls = 0
        var invalidateCalls = 0

        override fun requiresBiometric(command: VehicleCommand): Boolean = biometricRequired
        override suspend fun confirmBiometricIfRequired(command: VehicleCommand) = Unit
        override suspend fun getOrFetchControlToken(): String {
            verifyCalls++
            return controlToken
        }

        override fun invalidateControlToken() {
            invalidateCalls++
        }
    }

    private class FakeTelematicsRepository : TelematicsRepository {
        var lockCalls = 0
        var unlockCalls = 0
        var stopClimateCalls = 0
        var flashLightsCalls = 0
        var forceRefreshCalls = 0
        var cachedStatusCalls = 0
        var pollCalls = 0
        var pollResults = ArrayDeque<CommandPollResult>()
        var dispatchException: Exception? = null
        var dispatchDelayMs: Long = 0L

        private fun sampleSnapshot(locked: Boolean) = VehicleSnapshot(
            vehicleId = "veh-1",
            nickname = "Tucson NX4",
            lastUpdatedAt = "2026-12-01T20:00:00Z",
            fetchedAt = "2026-12-01T20:00:05Z",
            isCached = true,
            doors = DoorsStatus(locked = locked),
            windows = WindowsStatus(),
            powertrain = PowertrainStatus(fuelLevelPercent = 70.0),
            battery12V = Battery12VStatus(socPercent = 85),
            tires = TiresStatus(),
            climate = ClimateStatus(),
            location = LocationStatus(),
            quota = QuotaStatus(0, 15, null),
        )

        override suspend fun discoverVehicles(): List<VehicleSummary> = emptyList()
        override suspend fun getCachedStatus(vehicleId: String?): VehicleSnapshot {
            cachedStatusCalls++
            return sampleSnapshot(locked = true)
        }

        override suspend fun forceRefresh(vehicleId: String?): VehicleSnapshot {
            forceRefreshCalls++
            return sampleSnapshot(locked = true)
        }

        override suspend fun verifyPin(pin: String): ControlTokenResult =
            ControlTokenResult("ctrl-1", Long.MAX_VALUE)

        override suspend fun lockDoors(controlToken: String, vehicleId: String?): String {
            if (dispatchDelayMs > 0) delay(dispatchDelayMs)
            dispatchException?.let { throw it }
            lockCalls++
            return "msg-lock-1"
        }

        override suspend fun unlockDoors(controlToken: String, vehicleId: String?): String {
            if (dispatchDelayMs > 0) delay(dispatchDelayMs)
            dispatchException?.let { throw it }
            unlockCalls++
            return "msg-unlock-1"
        }

        override suspend fun startDefrost(controlToken: String, vehicleId: String?): String {
            if (dispatchDelayMs > 0) delay(dispatchDelayMs)
            dispatchException?.let { throw it }
            return "msg-defrost-1"
        }

        override suspend fun stopClimate(controlToken: String, vehicleId: String?): String {
            if (dispatchDelayMs > 0) delay(dispatchDelayMs)
            dispatchException?.let { throw it }
            stopClimateCalls++
            return "msg-stop-climate-1"
        }

        override suspend fun flashHazardLights(controlToken: String, vehicleId: String?): String {
            if (dispatchDelayMs > 0) delay(dispatchDelayMs)
            dispatchException?.let { throw it }
            flashLightsCalls++
            return "msg-light-1"
        }

        override suspend fun flashHornAndLights(controlToken: String, vehicleId: String?): String {
            if (dispatchDelayMs > 0) delay(dispatchDelayMs)
            dispatchException?.let { throw it }
            return "msg-hornlight-1"
        }

        override suspend fun closeWindows(controlToken: String, vehicleId: String?): String {
            if (dispatchDelayMs > 0) delay(dispatchDelayMs)
            dispatchException?.let { throw it }
            return "msg-win-up-1"
        }

        override suspend fun openWindows(controlToken: String, vehicleId: String?): String {
            if (dispatchDelayMs > 0) delay(dispatchDelayMs)
            dispatchException?.let { throw it }
            return "msg-win-down-1"
        }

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

        override suspend fun pollCommandStatus(actionId: String, vehicleId: String?): CommandPollResult {
            pollCalls++
            return if (pollResults.isEmpty()) CommandPollResult.SUCCESS else pollResults.removeFirst()
        }
    }

    @Test
    fun `full state sequence transitions cleanly to CONFIRMED_SUCCESS and back to IDLE`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val scope = TestScope(dispatcher)
        val repo = FakeTelematicsRepository().apply {
            pollResults.addLast(CommandPollResult.PENDING)
            pollResults.addLast(CommandPollResult.SUCCESS)
        }
        val guard = RateLimitGuard(InMemoryKeyValueStore())
        val machine = CommandStateMachine(
            repository = repo,
            rateLimitGuard = guard,
            scope = scope,
            pollIntervalMs = 3_000L,
            maxPollAttempts = 20,
            successResetDelayMs = 3_000L,
            failureResetDelayMs = 4_000L,
        )
        val authorizer = FakeAuthorizer(biometricRequired = false)

        val observed = mutableListOf<CommandUiState>()
        val collectJob = launch(UnconfinedTestDispatcher(testScheduler)) {
            machine.state.collect { observed += it }
        }
        runCurrent()

        assertTrue(machine.submitCommand(VehicleCommand.LOCK, authorizer))
        runCurrent()
        assertTrue(machine.state.value is CommandUiState.POLLING_CONFIRMATION)
        assertEquals(1, (machine.state.value as CommandUiState.POLLING_CONFIRMATION).attempt)

        advanceTimeBy(3_000L)
        runCurrent()
        assertTrue(machine.state.value is CommandUiState.POLLING_CONFIRMATION)
        assertEquals(2, (machine.state.value as CommandUiState.POLLING_CONFIRMATION).attempt)

        advanceTimeBy(3_000L)
        runCurrent()
        assertTrue(machine.state.value is CommandUiState.CONFIRMED_SUCCESS)
        assertEquals(1, repo.cachedStatusCalls)

        advanceTimeBy(3_000L)
        runCurrent()
        assertEquals(CommandUiState.IDLE, machine.state.value)

        // Verify exact progression
        assertTrue(observed.any { it is CommandUiState.VERIFYING_PIN })
        assertTrue(observed.any { it is CommandUiState.DISPATCHING_COMMAND })
        assertTrue(observed.any { it is CommandUiState.POLLING_CONFIRMATION && it.attempt == 1 })
        assertTrue(observed.any { it is CommandUiState.POLLING_CONFIRMATION && it.attempt == 2 })
        assertTrue(observed.any { it is CommandUiState.CONFIRMED_SUCCESS })
        assertEquals(CommandUiState.IDLE, observed.last())

        collectJob.cancel()
    }

    @Test
    fun `duplicate taps while command is in flight are rejected by idempotency guard`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val scope = TestScope(dispatcher)
        val repo = FakeTelematicsRepository().apply {
            dispatchDelayMs = 1_000L
            pollResults.addLast(CommandPollResult.SUCCESS)
        }
        val machine = CommandStateMachine(
            repository = repo,
            rateLimitGuard = RateLimitGuard(InMemoryKeyValueStore()),
            scope = scope,
            pollIntervalMs = 1_000L,
            successResetDelayMs = 1_000L,
        )
        val authorizer = FakeAuthorizer()

        assertTrue(machine.submitCommand(VehicleCommand.LOCK, authorizer))
        assertFalse(machine.submitCommand(VehicleCommand.UNLOCK, authorizer))
        assertFalse(machine.submitCommand(VehicleCommand.FORCE_REFRESH, authorizer))

        advanceUntilIdle()
        assertEquals(1, repo.lockCalls)
        assertEquals(0, repo.unlockCalls)
        assertEquals(0, repo.forceRefreshCalls)
        assertEquals(CommandUiState.IDLE, machine.state.value)
    }

    @Test
    fun `BiometricPinAuthorizer reuses in-memory controlToken until expiresTime minus 30s`() = runTest {
        val clock = MutableClock(Instant.parse("2026-12-01T20:00:00Z"))
        val pinCalls = AtomicInteger(0)
        val server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                return when (request.path) {
                    "/api/v1/user/pin" -> {
                        val n = pinCalls.incrementAndGet()
                        MockResponse().setResponseCode(200)
                            .setBody("""{"controlToken":"ctrl-$n","expiresTime":600}""")
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        server.start()

        try {
            val baseUrl = server.url("").toString().trimEnd('/')
            val kv = InMemoryKeyValueStore()
            val creds = CredentialStore(kv).apply {
                setDeviceId("dev-1")
                setPin("4321")
                saveTokensAtomically(
                    StoredTokens(
                        accessToken = "acc-1",
                        refreshToken = "ref-1",
                        tokenExpiryEpochMs = clock.instant().plusSeconds(3600).toEpochMilli(),
                        authFlow = AuthFlow.LEGACY_OAUTH,
                    )
                )
            }
            val oauth = EuOAuthManager(creds, OkHttpClient(), baseUrl, baseUrl, baseUrl, clock)
            val cache = SnapshotCache(tempDir.newFile("cache.json"))
            val repo = DirectEuApiClient(creds, oauth, cache, RateLimitGuard(kv, clock), OkHttpClient(), baseUrl, baseUrl, clock)
            val authorizer = BiometricPinAuthorizer(creds, repo, activityProvider = { null }, clock = clock)

            // First call hits PUT /api/v1/user/pin
            assertEquals("ctrl-1", authorizer.getOrFetchControlToken())
            assertEquals(1, pinCalls.get())

            // Within expiresTime - 30s (560s < 570s): reuses cached controlToken
            clock.advanceSeconds(560)
            assertEquals("ctrl-1", authorizer.getOrFetchControlToken())
            assertEquals(1, pinCalls.get())

            // Inside 30s safety margin (575s >= 570s): refreshes controlToken
            clock.advanceSeconds(15)
            assertEquals("ctrl-2", authorizer.getOrFetchControlToken())
            assertEquals(2, pinCalls.get())
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun `maps 5091, 4081 deep sleep, and entitlement rejections to non-retryable FAILED states`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val scope = TestScope(dispatcher)
        val guard = RateLimitGuard(InMemoryKeyValueStore())
        val authorizer = FakeAuthorizer()

        suspend fun runWithException(ex: Exception): CommandUiState.FAILED {
            val repo = FakeTelematicsRepository().apply { dispatchException = ex }
            val machine = CommandStateMachine(
                repository = repo,
                rateLimitGuard = guard,
                scope = scope,
                pollIntervalMs = 100L,
                failureResetDelayMs = 1_000L,
            )
            var captured: CommandUiState.FAILED? = null
            val job = launch(dispatcher) {
                machine.state.collect { if (it is CommandUiState.FAILED) captured = it }
            }
            runCurrent()
            machine.submitCommand(VehicleCommand.UNLOCK, authorizer)
            advanceUntilIdle()
            job.cancel()
            return captured!!
        }

        val rateErr = runWithException(RateLimitExceededException("Quota exhausted", resCode = "5091"))
        assertEquals("5091", rateErr.code)
        assertFalse(rateErr.retryable)

        val sleepErr = runWithException(VehicleDeepSleepException())
        assertEquals("4081", sleepErr.code)
        assertFalse(sleepErr.retryable)

        val planErr = runWithException(
            SubscriptionEntitlementException(
                message = "Remote climate not supported for ICE vehicle",
                resCode = "403-001",
            )
        )
        assertEquals("403-001", planErr.code)
        assertEquals("Remote climate not supported for ICE vehicle", planErr.userMessage)
        assertFalse(planErr.retryable)
    }

    @Test
    fun `STOP_CLIMATE dispatches stopClimate and entitlement rejection fails with zero polling`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val scope = TestScope(dispatcher)
        val guard = RateLimitGuard(InMemoryKeyValueStore())
        val authorizer = FakeAuthorizer()

        val stopRepo = FakeTelematicsRepository().apply {
            pollResults.addLast(CommandPollResult.SUCCESS)
        }
        val machine = CommandStateMachine(
            repository = stopRepo,
            rateLimitGuard = guard,
            scope = scope,
            pollIntervalMs = 10L,
            successResetDelayMs = 100L,
        )
        val states = mutableListOf<CommandUiState>()
        val job = launch(dispatcher) { machine.state.collect { states += it } }
        runCurrent()
        assertTrue(machine.submitCommand(VehicleCommand.STOP_CLIMATE, authorizer))
        advanceUntilIdle()
        job.cancel()
        assertEquals(1, stopRepo.stopClimateCalls)
        assertTrue(states.any { it is CommandUiState.CONFIRMED_SUCCESS })

        val rejectedRepo = FakeTelematicsRepository().apply {
            dispatchException = SubscriptionEntitlementException(
                message = "Bluelink Pro plan required",
                resCode = "4005",
            )
        }
        val rejectMachine = CommandStateMachine(
            repository = rejectedRepo,
            rateLimitGuard = guard,
            scope = scope,
            pollIntervalMs = 3_000L,
            failureResetDelayMs = 100L,
        )
        var capturedFail: CommandUiState.FAILED? = null
        val failJob = launch(dispatcher) {
            rejectMachine.state.collect { if (it is CommandUiState.FAILED) capturedFail = it }
        }
        runCurrent()
        assertTrue(rejectMachine.submitCommand(VehicleCommand.DEFROST, authorizer))
        advanceUntilIdle()
        failJob.cancel()

        assertEquals(0, rejectedRepo.pollCalls)
        assertEquals("4005", capturedFail?.code)
        assertEquals("Bluelink Pro plan required", capturedFail?.userMessage)
        assertEquals(false, capturedFail?.retryable)
    }

    @Test
    fun `HAZARD_LIGHTS dispatches flashHazardLights cleanly to CONFIRMED_SUCCESS`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val scope = TestScope(dispatcher)
        val repo = FakeTelematicsRepository().apply {
            pollResults.addLast(CommandPollResult.SUCCESS)
        }
        val machine = CommandStateMachine(
            repository = repo,
            rateLimitGuard = RateLimitGuard(InMemoryKeyValueStore()),
            scope = scope,
            pollIntervalMs = 10L,
            successResetDelayMs = 100L,
        )
        val states = mutableListOf<CommandUiState>()
        val job = launch(dispatcher) { machine.state.collect { states += it } }
        runCurrent()

        assertTrue(machine.submitCommand(VehicleCommand.HAZARD_LIGHTS, FakeAuthorizer()))
        advanceUntilIdle()
        job.cancel()

        assertEquals(1, repo.flashLightsCalls)
        assertTrue(states.any { it is CommandUiState.CONFIRMED_SUCCESS })
    }
}

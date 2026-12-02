package com.custom.hyundai

import com.custom.hyundai.data.auth.AuthFlow
import com.custom.hyundai.data.auth.CredentialStore
import com.custom.hyundai.data.auth.EuOAuthManager
import com.custom.hyundai.data.auth.StampGenerator
import com.custom.hyundai.data.auth.StoredTokens
import com.custom.hyundai.data.local.SnapshotCache
import com.custom.hyundai.data.remote.CommandPollResult
import com.custom.hyundai.data.remote.DirectEuApiClient
import com.custom.hyundai.domain.Battery12VStatus
import com.custom.hyundai.domain.ClimateStatus
import com.custom.hyundai.domain.DoorsStatus
import com.custom.hyundai.domain.LocationStatus
import com.custom.hyundai.domain.PowertrainStatus
import com.custom.hyundai.domain.QuotaStatus
import com.custom.hyundai.domain.RateLimitExceededException
import com.custom.hyundai.domain.RateLimitGuard
import com.custom.hyundai.domain.SubscriptionEntitlementException
import com.custom.hyundai.domain.TiresStatus
import com.custom.hyundai.domain.VehicleDeepSleepException
import com.custom.hyundai.domain.VehicleSnapshot
import com.custom.hyundai.domain.WindowAction
import com.custom.hyundai.domain.WindowsStatus
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset

class DirectEuApiClientTest {

    @get:Rule
    val tempDir = TemporaryFolder()

    private lateinit var server: MockWebServer
    private lateinit var kvStore: InMemoryKeyValueStore
    private lateinit var credentialStore: CredentialStore
    private lateinit var snapshotCache: SnapshotCache
    private lateinit var rateLimitGuard: RateLimitGuard
    private val fixedClock = Clock.fixed(Instant.parse("2026-12-01T19:00:00Z"), ZoneOffset.UTC)

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        kvStore = InMemoryKeyValueStore()
        credentialStore = CredentialStore(kvStore)
        credentialStore.setDeviceId("device-1")
        credentialStore.saveTokensAtomically(
            StoredTokens(
                accessToken = "valid-ccs-token",
                refreshToken = "valid-refresh-token",
                tokenExpiryEpochMs = fixedClock.instant().plusSeconds(3600).toEpochMilli(),
                authFlow = AuthFlow.LEGACY_OAUTH,
            )
        )
        snapshotCache = SnapshotCache(tempDir.newFile("snapshot_cache.json"))
        rateLimitGuard = RateLimitGuard(kvStore, clock = fixedClock)
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    @Test
    fun `SnapshotCache cold-start offline read returns persisted snapshot`() = runTest {
        val sample = VehicleSnapshot(
            vehicleId = "veh-1",
            nickname = "Tucson NX4",
            lastUpdatedAt = "2026-12-01T18:45:00Z",
            fetchedAt = "2026-12-01T19:00:00Z",
            isCached = true,
            doors = DoorsStatus(locked = true),
            windows = WindowsStatus(frontLeftOpen = false),
            powertrain = PowertrainStatus(fuelLevelPercent = 68.0, fuelRangeKm = 540.0, odometerKm = 18420.5),
            battery12V = Battery12VStatus(socPercent = 86, warning = false),
            tires = TiresStatus(frontLeftBar = 2.4, frontRightBar = 2.4, rearLeftBar = 2.4, rearRightBar = 2.4, measuredAt = "2026-12-01T17:10:00Z"),
            climate = ClimateStatus(targetTempC = 21.5),
            location = LocationStatus(latitude = 45.6579, longitude = 25.6012, updatedAt = "2026-12-01T18:45:00Z"),
            quota = QuotaStatus(wakeupsUsedToday = 0, wakeupsDailyLimit = 15, nextWakeupAllowedAt = null),
        )
        snapshotCache.write(sample)
        val offlineRead = snapshotCache.readSync()
        assertEquals(sample, offlineRead)
    }

    @Test
    fun `255 tire pressure sentinel is filtered and last valid reading retained from SnapshotCache`() = runTest {
        // Seed SnapshotCache with a valid reading from last drive
        val previous = VehicleSnapshot(
            vehicleId = "veh-nx4",
            nickname = "Tucson NX4",
            lastUpdatedAt = "2026-12-01T17:10:00Z",
            fetchedAt = "2026-12-01T17:10:05Z",
            isCached = true,
            doors = DoorsStatus(locked = true),
            windows = WindowsStatus(),
            powertrain = PowertrainStatus(),
            battery12V = Battery12VStatus(socPercent = 88),
            tires = TiresStatus(
                frontLeftBar = 2.4,
                frontRightBar = 2.4,
                rearLeftBar = 2.3,
                rearRightBar = 2.3,
                lowPressureWarning = false,
                measuredAt = "2026-12-01T17:10:00Z",
            ),
            climate = ClimateStatus(),
            location = LocationStatus(),
            quota = QuotaStatus(wakeupsUsedToday = 0, wakeupsDailyLimit = 15),
        )
        snapshotCache.write(previous)
        credentialStore.setVehicleId("veh-nx4")
        credentialStore.setVehicleNickname("Tucson NX4")
        credentialStore.setCcuCcs2Support(1)

        val ccs2With255Sentinel = """
            {
              "retCode": "S",
              "resCode": "0000",
              "resMsg": {
                "state": {
                  "Vehicle": {
                    "Date": "2026-12-01T18:45:00Z",
                    "DrivingReady": false,
                    "Drivetrain": {
                      "Odometer": 18420.5,
                      "FuelSystem": {
                        "FuelLevel": 68,
                        "DTE": { "Total": 540, "Unit": 1 }
                      }
                    },
                    "Electronics": {
                      "Battery": { "Level": 86, "SensorReliability": 0 }
                    },
                    "Cabin": {
                      "Door": {
                        "Row1": {
                          "Driver": { "Lock": 0, "Open": false },
                          "Passenger": { "Lock": 0, "Open": false }
                        },
                        "Row2": {
                          "Left": { "Lock": 0, "Open": false },
                          "Right": { "Lock": 0, "Open": false }
                        }
                      }
                    },
                    "Chassis": {
                      "Axle": {
                        "Tire": { "PressureUnit": 2, "PressureLow": 0 },
                        "Row1": {
                          "Left": { "Tire": { "Pressure": 255, "PressureLow": 0 } },
                          "Right": { "Tire": { "Pressure": 255, "PressureLow": 0 } }
                        },
                        "Row2": {
                          "Left": { "Tire": { "Pressure": 255, "PressureLow": 0 } },
                          "Right": { "Tire": { "Pressure": 255, "PressureLow": 0 } }
                        }
                      }
                    }
                  }
                }
              }
            }
        """.trimIndent()

        val requestedPaths = mutableListOf<String>()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                requestedPaths += path
                return when {
                    path == "/api/v1/spa/vehicles/veh-nx4/ccs2/carstatus/latest" ->
                        MockResponse().setResponseCode(200).setBody(ccs2With255Sentinel)
                    path == "/api/v1/spa/vehicles/veh-nx4/location/park" ->
                        MockResponse().setResponseCode(200)
                            .setBody("""{"retCode":"S","resCode":"0000","resMsg":{"coord":{"lat":45.6579,"lon":25.6012},"time":"20261201184500"}}""")
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        val baseUrl = server.url("").toString().trimEnd('/')
        val oauth = EuOAuthManager(credentialStore, OkHttpClient(), baseUrl, baseUrl, baseUrl, fixedClock)
        val client = DirectEuApiClient(
            credentialStore = credentialStore,
            oAuthManager = oauth,
            snapshotCache = snapshotCache,
            rateLimitGuard = rateLimitGuard,
            httpClient = OkHttpClient(),
            spaBaseUrl = baseUrl,
            cciBaseUrl = baseUrl,
            clock = fixedClock,
        )

        val snap = client.getCachedStatus()
        assertTrue(snap.isCached)
        assertEquals(true, snap.doors.locked)
        assertEquals(68.0, snap.powertrain.fuelLevelPercent)
        assertEquals(540.0, snap.powertrain.fuelRangeKm)
        assertEquals(86, snap.battery12V.socPercent)
        assertEquals(45.6579, snap.location.latitude)
        assertEquals(25.6012, snap.location.longitude)

        // Verify 255 did NOT overwrite valid cached bar readings and preserved measuredAt
        assertEquals(2.4, snap.tires.frontLeftBar)
        assertEquals(2.4, snap.tires.frontRightBar)
        assertEquals(2.3, snap.tires.rearLeftBar)
        assertEquals(2.3, snap.tires.rearRightBar)
        assertEquals("2026-12-01T17:10:00Z", snap.tires.measuredAt)
        assertFalse(snap.tires.lowPressureWarning)

        // Verify wake endpoint was NEVER called
        assertFalse(requestedPaths.any { it.endsWith("/status/latest") })
    }

    @Test
    fun `resCode 5091 triggers RateLimitExceededException and locks out wakeups until UTC rollover`() = runTest {
        credentialStore.setVehicleId("veh-nx4")
        credentialStore.setCcuCcs2Support(1)

        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                return MockResponse().setResponseCode(200)
                    .setBody("""{"retCode":"F","resCode":"5091","resMsg":"Exceeds number of requests"}""")
            }
        }

        val baseUrl = server.url("").toString().trimEnd('/')
        val oauth = EuOAuthManager(credentialStore, OkHttpClient(), baseUrl, baseUrl, baseUrl, fixedClock)
        val client = DirectEuApiClient(
            credentialStore = credentialStore,
            oAuthManager = oauth,
            snapshotCache = snapshotCache,
            rateLimitGuard = rateLimitGuard,
            httpClient = OkHttpClient(),
            spaBaseUrl = baseUrl,
            cciBaseUrl = baseUrl,
            clock = fixedClock,
        )

        var thrown = false
        try {
            client.getCachedStatus()
        } catch (ex: RateLimitExceededException) {
            thrown = true
            assertEquals("5091", ex.resCode)
        }
        assertTrue(thrown)
        assertFalse(rateLimitGuard.canWake())
        val quota = rateLimitGuard.currentQuota()
        assertEquals(15, quota.wakeupsUsedToday)
        assertEquals("2026-12-02T00:00:00Z", quota.nextWakeupAllowedAt)

        // Advance past UTC midnight -> lockout clears
        val nextDayClock = Clock.offset(fixedClock, Duration.ofHours(6))
        val guardNextDay = RateLimitGuard(kvStore, clock = nextDayClock)
        assertTrue(guardNextDay.canWake())
        assertEquals(0, guardNextDay.currentQuota().wakeupsUsedToday)
        assertNull(guardNextDay.currentQuota().nextWakeupAllowedAt)
    }

    @Test
    fun `StampGenerator produces non-empty Base64 SPA stamp and supports seed override`() {
        val defaultStamp = StampGenerator.generateSpaStamp(1733079600L)
        assertTrue(defaultStamp.isNotBlank())
        assertEquals(64, defaultStamp.length)

        val customSeed = java.util.Base64.getEncoder().encodeToString(ByteArray(50) { 0x5A })
        val customStamp = StampGenerator.generateSpaStamp(1733079600L, stampSeedBase64 = customSeed)
        assertTrue(customStamp != defaultStamp)

        val headers = StampGenerator.buildCciSignedHeaders(
            deviceId = "dev-123",
            body = """{"refreshToken":"abc"}""",
            timestampMs = 1733079600000L,
        )
        val fp = headers["X-Fingerprint"]
        assertNotNull(fp)
        assertEquals(64, fp!!.length)
    }

    @Test
    fun `resCode 4081 maps to VehicleDeepSleepException`() = runTest {
        credentialStore.setVehicleId("veh-nx4")
        credentialStore.setCcuCcs2Support(1)

        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                return MockResponse().setResponseCode(200)
                    .setBody("""{"retCode":"F","resCode":"4081","resMsg":"Request timeout"}""")
            }
        }

        val baseUrl = server.url("").toString().trimEnd('/')
        val oauth = EuOAuthManager(credentialStore, OkHttpClient(), baseUrl, baseUrl, baseUrl, fixedClock)
        val client = DirectEuApiClient(
            credentialStore = credentialStore,
            oAuthManager = oauth,
            snapshotCache = snapshotCache,
            rateLimitGuard = rateLimitGuard,
            httpClient = OkHttpClient(),
            spaBaseUrl = baseUrl,
            cciBaseUrl = baseUrl,
            clock = fixedClock,
        )

        var deepSleepThrown = false
        try {
            client.getCachedStatus()
        } catch (_: VehicleDeepSleepException) {
            deepSleepThrown = true
        }
        assertTrue(deepSleepThrown)
    }

    @Test
    fun `CCS2 404 falls back to legacy status_latest endpoint`() = runTest {
        credentialStore.setVehicleId("veh-nx4")
        credentialStore.setCcuCcs2Support(1)

        val paths = mutableListOf<String>()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                paths += path
                return when (path) {
                    "/api/v1/spa/vehicles/veh-nx4/ccs2/carstatus/latest" ->
                        MockResponse().setResponseCode(404).setBody("""{"retCode":"F","resCode":"404"}""")
                    "/api/v1/spa/vehicles/veh-nx4/status/latest" ->
                        MockResponse().setResponseCode(200)
                            .setBody("""{"retCode":"S","resCode":"0000","resMsg":{"doorLock":true,"fuelLevel":55,"battery":{"batSoc":88}}}""")
                    "/api/v1/spa/vehicles/veh-nx4/location/park" ->
                        MockResponse().setResponseCode(404)
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        val baseUrl = server.url("").toString().trimEnd('/')
        val oauth = EuOAuthManager(credentialStore, OkHttpClient(), baseUrl, baseUrl, baseUrl, fixedClock)
        val client = DirectEuApiClient(
            credentialStore = credentialStore,
            oAuthManager = oauth,
            snapshotCache = snapshotCache,
            rateLimitGuard = rateLimitGuard,
            httpClient = OkHttpClient(),
            spaBaseUrl = baseUrl,
            cciBaseUrl = baseUrl,
            clock = fixedClock,
        )

        val snap = client.getCachedStatus()
        assertEquals(true, snap.doors.locked)
        assertEquals(55.0, snap.powertrain.fuelLevelPercent)
        assertEquals(88, snap.battery12V.socPercent)
        assertTrue(paths.contains("/api/v1/spa/vehicles/veh-nx4/ccs2/carstatus/latest"))
        assertTrue(paths.contains("/api/v1/spa/vehicles/veh-nx4/status/latest"))
    }

    @Test
    fun `CCS2 HTTP 200 with empty resMsg automatically falls back to legacy status_latest and parses vehicleStatusInfo`() = runTest {
        credentialStore.setVehicleId("veh-nx4")
        credentialStore.setCcuCcs2Support(1)

        val legacyVehicleStatusInfoPayload = """
            {
              "retCode": "S",
              "resCode": "0000",
              "resMsg": {
                "vehicleStatusInfo": {
                  "odometer": { "value": 24150.2, "unit": 1 },
                  "vehicleStatus": {
                    "time": "20261201210000",
                    "doorLock": true,
                    "engine": false,
                    "fuelLevel": 72,
                    "dte": { "value": 515, "unit": 1 },
                    "battery": { "batSoc": 89 },
                    "doorOpen": { "frontLeft": 0, "frontRight": 0, "backLeft": 0, "backRight": 0 },
                    "windowOpen": { "frontLeft": 0, "frontRight": 0, "backLeft": 0, "backRight": 0 },
                    "trunkOpen": false,
                    "hoodOpen": false
                  }
                }
              }
            }
        """.trimIndent()

        val paths = mutableListOf<String>()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                paths += path
                return when (path) {
                    "/api/v1/spa/vehicles/veh-nx4/ccs2/carstatus/latest" ->
                        MockResponse().setResponseCode(200).setBody("""{"retCode":"S","resCode":"0000","resMsg":{}}""")
                    "/api/v1/spa/vehicles/veh-nx4/status/latest" ->
                        MockResponse().setResponseCode(200).setBody(legacyVehicleStatusInfoPayload)
                    "/api/v1/spa/vehicles/veh-nx4/location/park" ->
                        MockResponse().setResponseCode(200)
                            .setBody("""{"retCode":"S","resCode":"0000","resMsg":{"coord":{"lat":45.6579,"lon":25.6012},"time":"20261201210000"}}""")
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        val baseUrl = server.url("").toString().trimEnd('/')
        val oauth = EuOAuthManager(credentialStore, OkHttpClient(), baseUrl, baseUrl, baseUrl, fixedClock)
        val client = DirectEuApiClient(
            credentialStore = credentialStore,
            oAuthManager = oauth,
            snapshotCache = snapshotCache,
            rateLimitGuard = rateLimitGuard,
            httpClient = OkHttpClient(),
            spaBaseUrl = baseUrl,
            cciBaseUrl = baseUrl,
            clock = fixedClock,
        )

        val snap = client.getCachedStatus()
        assertEquals(true, snap.doors.locked)
        assertEquals(72.0, snap.powertrain.fuelLevelPercent)
        assertEquals(515.0, snap.powertrain.fuelRangeKm)
        assertEquals(24150.2, snap.powertrain.odometerKm)
        assertNull(snap.powertrain.evBatteryPercent)
        assertEquals(89, snap.battery12V.socPercent)
        assertEquals(45.6579, snap.location.latitude)
        assertTrue(paths.contains("/api/v1/spa/vehicles/veh-nx4/ccs2/carstatus/latest"))
        assertTrue(paths.contains("/api/v1/spa/vehicles/veh-nx4/status/latest"))
    }

    @Test
    fun `forceLegacySpa bypasses CCS2 endpoint directly to status_latest`() = runTest {
        credentialStore.setVehicleId("veh-nx4")
        credentialStore.setCcuCcs2Support(1)
        credentialStore.setForceLegacySpa(true)

        val paths = mutableListOf<String>()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                paths += path
                return when (path) {
                    "/api/v1/spa/vehicles/veh-nx4/status/latest" ->
                        MockResponse().setResponseCode(200)
                            .setBody("""{"retCode":"S","resCode":"0000","resMsg":{"doorLock":false,"fuelLevel":60,"battery":{"batSoc":84}}}""")
                    "/api/v1/spa/vehicles/veh-nx4/location/park" ->
                        MockResponse().setResponseCode(404)
                    else -> MockResponse().setResponseCode(500)
                }
            }
        }

        val baseUrl = server.url("").toString().trimEnd('/')
        val oauth = EuOAuthManager(credentialStore, OkHttpClient(), baseUrl, baseUrl, baseUrl, fixedClock)
        val client = DirectEuApiClient(
            credentialStore = credentialStore,
            oAuthManager = oauth,
            snapshotCache = snapshotCache,
            rateLimitGuard = rateLimitGuard,
            httpClient = OkHttpClient(),
            spaBaseUrl = baseUrl,
            cciBaseUrl = baseUrl,
            clock = fixedClock,
        )

        val snap = client.getCachedStatus()
        assertEquals(false, snap.doors.locked)
        assertEquals(60.0, snap.powertrain.fuelLevelPercent)
        assertFalse(paths.contains("/api/v1/spa/vehicles/veh-nx4/ccs2/carstatus/latest"))
        assertTrue(paths.contains("/api/v1/spa/vehicles/veh-nx4/status/latest"))
    }

    @Test
    fun `CCS2 HTTP 403 auto-pins forceLegacySpa and forceRefresh uses legacy status endpoint`() = runTest {
        credentialStore.setVehicleId("veh-nx4")
        credentialStore.setCcuCcs2Support(1)
        assertFalse(credentialStore.isForceLegacySpa())

        val paths = mutableListOf<String>()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                paths += path
                return when (path) {
                    "/api/v1/spa/vehicles/veh-nx4/ccs2/carstatus/latest" ->
                        MockResponse().setResponseCode(403).setBody("""{"error":"Forbidden"}""")
                    "/api/v1/spa/vehicles/veh-nx4/status/latest" ->
                        MockResponse().setResponseCode(200)
                            .setBody("""{"retCode":"S","resCode":"0000","resMsg":{"vehicleStatusInfo":{"odometer":{"value":19500.0,"unit":1},"vehicleStatus":{"doorLock":true,"fuelLevel":71,"battery":{"batSoc":82}}}}}""")
                    "/api/v1/spa/vehicles/veh-nx4/status" ->
                        MockResponse().setResponseCode(200)
                            .setBody("""{"retCode":"S","resCode":"0000","resMsg":{"vehicleStatusInfo":{"odometer":{"value":19502.5,"unit":1},"vehicleStatus":{"doorLock":true,"fuelLevel":70,"battery":{"batSoc":85}}}}}""")
                    "/api/v1/spa/vehicles/veh-nx4/location/park" ->
                        MockResponse().setResponseCode(404)
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        val baseUrl = server.url("").toString().trimEnd('/')
        val oauth = EuOAuthManager(credentialStore, OkHttpClient(), baseUrl, baseUrl, baseUrl, fixedClock)
        val client = DirectEuApiClient(
            credentialStore = credentialStore,
            oAuthManager = oauth,
            snapshotCache = snapshotCache,
            rateLimitGuard = rateLimitGuard,
            httpClient = OkHttpClient(),
            spaBaseUrl = baseUrl,
            cciBaseUrl = baseUrl,
            clock = fixedClock,
            ccs2WakePollDelayMs = 0L,
        )

        // First cached sync gets 403 on CCS2 -> auto-pins forceLegacySpa=true and falls back
        val cachedSnap = client.getCachedStatus()
        assertTrue(credentialStore.isForceLegacySpa())
        assertEquals(19500.0, cachedSnap.powertrain.odometerKm)

        // Live forceRefresh checks forceLegacySpa=true -> calls /status directly (without /latest)
        paths.clear()
        val liveSnap = client.forceRefresh()
        assertFalse(liveSnap.isCached)
        assertEquals(19502.5, liveSnap.powertrain.odometerKm)
        assertTrue(paths.contains("/api/v1/spa/vehicles/veh-nx4/status"))
        assertFalse(paths.contains("/api/v1/spa/vehicles/veh-nx4/ccs2/carstatus"))
        assertEquals(1, rateLimitGuard.currentQuota().wakeupsUsedToday)
    }

    @Test
    fun `CCS2 unlockDoors posts command open to v2 ccs2 control endpoint with control headers`() = runTest {
        credentialStore.setVehicleId("veh-nx4")
        credentialStore.setCcuCcs2Support(1)
        credentialStore.setForceLegacySpa(false)

        var capturedPath: String? = null
        var capturedBody: String? = null
        var capturedAuth: String? = null
        var capturedAuthCcsp: String? = null
        var capturedCcs2Header: String? = null
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                if (path == "/api/v2/spa/vehicles/veh-nx4/ccs2/control/door") {
                    capturedPath = path
                    capturedBody = request.body.readUtf8()
                    capturedAuth = request.getHeader("Authorization")
                    capturedAuthCcsp = request.getHeader("AuthorizationCCSP")
                    capturedCcs2Header = request.getHeader("Ccuccs2protocolsupport")
                    return MockResponse().setResponseCode(200)
                        .setBody("""{"retCode":"S","resCode":"0000","msgId":"ccs2-msg-42"}""")
                }
                return MockResponse().setResponseCode(404)
            }
        }

        val baseUrl = server.url("").toString().trimEnd('/')
        val oauth = EuOAuthManager(credentialStore, OkHttpClient(), baseUrl, baseUrl, baseUrl, fixedClock)
        val client = DirectEuApiClient(
            credentialStore = credentialStore,
            oAuthManager = oauth,
            snapshotCache = snapshotCache,
            rateLimitGuard = rateLimitGuard,
            httpClient = OkHttpClient(),
            spaBaseUrl = baseUrl,
            cciBaseUrl = baseUrl,
            clock = fixedClock,
        )

        val msgId = client.unlockDoors("ctrl-token-99")
        assertEquals("ccs2-msg-42", msgId)
        assertEquals("/api/v2/spa/vehicles/veh-nx4/ccs2/control/door", capturedPath)
        assertEquals("""{"command":"open"}""", capturedBody)
        assertEquals("Bearer ctrl-token-99", capturedAuth)
        assertEquals("Bearer ctrl-token-99", capturedAuthCcsp)
        assertEquals("1", capturedCcs2Header)
    }

    @Test
    fun `pollCommandStatus handles JSON null result, nested records object, and case-insensitive IDs`() = runTest {
        credentialStore.setVehicleId("veh-nx4")
        credentialStore.setForceLegacySpa(true)

        var pollStep = 0
        val dispatchedPaths = mutableListOf<String>()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                dispatchedPaths += path
                return when (path) {
                    "/api/v1/spa/vehicles/veh-nx4/control/door" ->
                        MockResponse().setResponseCode(200)
                            .setBody("""{"retCode":"S","resCode":"0000","msgId":"ABC-123"}""")
                    "/api/v1/spa/notifications/veh-nx4/records" -> {
                        pollStep++
                        val body = when (pollStep) {
                            1 -> """{"retCode":"S","resCode":"0000","resMsg":[{"recordId":"abc-123","result":null}]}"""
                            2 -> """{"retCode":"S","resCode":"0000","resMsg":{"records":[{"msgId":"abc-123","result":"success"}]}}"""
                            else -> """{"retCode":"S","resCode":"0000","resMsg":[{"sid":"abc-123","status":"non-response"}]}"""
                        }
                        MockResponse().setResponseCode(200).setBody(body)
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        val baseUrl = server.url("").toString().trimEnd('/')
        val oauth = EuOAuthManager(credentialStore, OkHttpClient(), baseUrl, baseUrl, baseUrl, fixedClock)
        val client = DirectEuApiClient(
            credentialStore = credentialStore,
            oAuthManager = oauth,
            snapshotCache = snapshotCache,
            rateLimitGuard = rateLimitGuard,
            httpClient = OkHttpClient(),
            spaBaseUrl = baseUrl,
            cciBaseUrl = baseUrl,
            clock = fixedClock,
        )

        val actionId = client.unlockDoors("ctrl-1")
        assertEquals("ABC-123", actionId)
        assertFalse(dispatchedPaths.contains("/api/v2/spa/vehicles/veh-nx4/control/door"))
        assertEquals(CommandPollResult.PENDING, client.pollCommandStatus(actionId))
        assertEquals(CommandPollResult.SUCCESS, client.pollCommandStatus(actionId))
        assertEquals(CommandPollResult.TIMEOUT, client.pollCommandStatus(actionId))
    }

    @Test
    fun `CCS2 startDefrost and stopClimate send configured climate payload and control headers`() = runTest {
        credentialStore.setVehicleId("veh-nx4")
        credentialStore.setCcuCcs2Support(1)
        credentialStore.setForceLegacySpa(false)
        credentialStore.setClimateTargetTempC(23.5f)
        credentialStore.setClimateFrontDefrostEnabled(true)
        credentialStore.setClimateMirrorHeatingEnabled(true)

        val requests = mutableListOf<Triple<String, String, Pair<String?, String?>>>()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                if (path == "/api/v2/spa/vehicles/veh-nx4/ccs2/control/temperature") {
                    requests += Triple(
                        path,
                        request.body.readUtf8(),
                        request.getHeader("Authorization") to request.getHeader("AuthorizationCCSP"),
                    )
                    return MockResponse().setResponseCode(200)
                        .setBody("""{"retCode":"S","resCode":"0000","msgId":"temp-msg-${requests.size}"}""")
                }
                return MockResponse().setResponseCode(404)
            }
        }

        val baseUrl = server.url("").toString().trimEnd('/')
        val oauth = EuOAuthManager(credentialStore, OkHttpClient(), baseUrl, baseUrl, baseUrl, fixedClock)
        val client = DirectEuApiClient(
            credentialStore = credentialStore,
            oAuthManager = oauth,
            snapshotCache = snapshotCache,
            rateLimitGuard = rateLimitGuard,
            httpClient = OkHttpClient(),
            spaBaseUrl = baseUrl,
            cciBaseUrl = baseUrl,
            clock = fixedClock,
        )

        val startId = client.startDefrost("ctrl-temp-1")
        assertEquals("temp-msg-1", startId)
        val stopId = client.stopClimate("ctrl-temp-1")
        assertEquals("temp-msg-2", stopId)

        assertEquals(2, requests.size)
        val startJson = JSONObject(requests[0].second)
        assertEquals("start", startJson.getString("command"))
        assertEquals(23.5, startJson.getDouble("hvacTemp"), 0.01)
        assertEquals(1, startJson.getInt("sideRearMirrorHeating"))
        assertEquals(true, startJson.getBoolean("windshieldFrontDefogState"))
        assertEquals("Bearer ctrl-temp-1", requests[0].third.first)
        assertEquals("Bearer ctrl-temp-1", requests[0].third.second)

        val stopJson = JSONObject(requests[1].second)
        assertEquals("off", stopJson.getString("command"))
    }

    @Test
    fun `CCS2 vehicle or tier rejection throws SubscriptionEntitlementException preserving server resMsg`() = runTest {
        credentialStore.setVehicleId("veh-nx4")
        credentialStore.setCcuCcs2Support(1)
        credentialStore.setForceLegacySpa(false)

        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                if (request.path == "/api/v2/spa/vehicles/veh-nx4/ccs2/control/temperature") {
                    return MockResponse().setResponseCode(400)
                        .setBody("""{"retCode":"F","resCode":"403-001","resMsg":"Remote climate not supported for ICE vehicle"}""")
                }
                return MockResponse().setResponseCode(404)
            }
        }

        val baseUrl = server.url("").toString().trimEnd('/')
        val oauth = EuOAuthManager(credentialStore, OkHttpClient(), baseUrl, baseUrl, baseUrl, fixedClock)
        val client = DirectEuApiClient(
            credentialStore = credentialStore,
            oAuthManager = oauth,
            snapshotCache = snapshotCache,
            rateLimitGuard = rateLimitGuard,
            httpClient = OkHttpClient(),
            spaBaseUrl = baseUrl,
            cciBaseUrl = baseUrl,
            clock = fixedClock,
        )

        val thrown = runCatching { client.startDefrost("ctrl-temp-1") }.exceptionOrNull()
        assertTrue(thrown is SubscriptionEntitlementException)
        val sub = thrown as SubscriptionEntitlementException
        assertEquals("403-001", sub.resCode)
        assertEquals("Remote climate not supported for ICE vehicle", sub.message)
    }

    @Test
    fun `CCS2 flashHornAndLights posts horn_light and falls back to command on if 400`() = runTest {
        credentialStore.setVehicleId("veh-nx4")
        credentialStore.setCcuCcs2Support(1)
        credentialStore.setForceLegacySpa(false)

        val bodies = mutableListOf<String>()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                if (request.path == "/api/v2/spa/vehicles/veh-nx4/ccs2/control/light") {
                    val body = request.body.readUtf8()
                    bodies += body
                    return if (body.contains("horn_light")) {
                        MockResponse().setResponseCode(400).setBody("""{"retCode":"F","resCode":"4000"}""")
                    } else {
                        MockResponse().setResponseCode(200)
                            .setBody("""{"retCode":"S","resCode":"0000","msgId":"light-fallback-1"}""")
                    }
                }
                return MockResponse().setResponseCode(404)
            }
        }

        val baseUrl = server.url("").toString().trimEnd('/')
        val oauth = EuOAuthManager(credentialStore, OkHttpClient(), baseUrl, baseUrl, baseUrl, fixedClock)
        val client = DirectEuApiClient(
            credentialStore = credentialStore,
            oAuthManager = oauth,
            snapshotCache = snapshotCache,
            rateLimitGuard = rateLimitGuard,
            httpClient = OkHttpClient(),
            spaBaseUrl = baseUrl,
            cciBaseUrl = baseUrl,
            clock = fixedClock,
        )

        val actionId = client.flashHornAndLights("ctrl-light-1")
        assertEquals("light-fallback-1", actionId)
        assertEquals(2, bodies.size)
        assertEquals("""{"command":"horn_light"}""", bodies[0])
        assertEquals("""{"command":"on"}""", bodies[1])
    }

    @Test
    fun `controlWindows posts VENT 2 and CLOSE 0 with Bearer and AuthorizationCCSP headers`() = runTest {
        credentialStore.setVehicleId("veh-nx4")
        credentialStore.setCcuCcs2Support(2)
        credentialStore.setForceLegacySpa(false)

        val recorded = mutableListOf<Pair<String, String>>()
        val authHeaders = mutableListOf<Pair<String?, String?>>()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                if (request.path == "/api/v2/spa/vehicles/veh-nx4/ccs2/control/window") {
                    recorded += request.method.orEmpty() to request.body.readUtf8()
                    authHeaders += request.getHeader("Authorization") to request.getHeader("AuthorizationCCSP")
                    return MockResponse().setResponseCode(200)
                        .setBody("""{"retCode":"S","resCode":"0000","msgId":"win-ok-1"}""")
                }
                return MockResponse().setResponseCode(404)
            }
        }

        val baseUrl = server.url("").toString().trimEnd('/')
        val oauth = EuOAuthManager(credentialStore, OkHttpClient(), baseUrl, baseUrl, baseUrl, fixedClock)
        val client = DirectEuApiClient(
            credentialStore = credentialStore,
            oAuthManager = oauth,
            snapshotCache = snapshotCache,
            rateLimitGuard = rateLimitGuard,
            httpClient = OkHttpClient(),
            spaBaseUrl = baseUrl,
            cciBaseUrl = baseUrl,
            clock = fixedClock,
        )

        assertEquals("win-ok-1", client.controlWindows("ctrl-win-token", WindowAction.VENT))
        assertEquals("win-ok-1", client.controlWindows("ctrl-win-token", WindowAction.CLOSE))

        assertEquals(2, recorded.size)
        assertEquals("POST", recorded[0].first)
        val ventJson = JSONObject(recorded[0].second)
        assertEquals(2, ventJson.getInt("frontLeft"))
        assertEquals(2, ventJson.getInt("frontRight"))
        assertEquals(2, ventJson.getInt("rearLeft"))
        assertEquals(2, ventJson.getInt("rearRight"))

        val closeJson = JSONObject(recorded[1].second)
        assertEquals(0, closeJson.getInt("frontLeft"))
        assertEquals(0, closeJson.getInt("frontRight"))
        assertEquals(0, closeJson.getInt("rearLeft"))
        assertEquals(0, closeJson.getInt("rearRight"))

        assertEquals("Bearer ctrl-win-token" to "Bearer ctrl-win-token", authHeaders[0])
        assertEquals("Bearer ctrl-win-token" to "Bearer ctrl-win-token", authHeaders[1])
    }

    @Test
    fun `fetchCcncSoftwareVersion parses GSPA software-version payload`() = runTest {
        credentialStore.setVehicleId("veh-nx4")
        credentialStore.setCcuCcs2Support(2)

        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                if (request.path == "/gspa/v1/device-info/vehicles/veh-nx4/software-version") {
                    return MockResponse().setResponseCode(200).setBody(
                        """
                        {
                          "retCode": "S",
                          "resCode": "0000",
                          "resMsg": {
                            "swVersion": "NX4e_P.EUR.ccNC.001.002.250601",
                            "mapVersion": "EUR.18.43.67.013.631.0",
                            "softwareUpdateRequired": "1"
                          }
                        }
                        """.trimIndent()
                    )
                }
                return MockResponse().setResponseCode(404)
            }
        }

        val baseUrl = server.url("").toString().trimEnd('/')
        val oauth = EuOAuthManager(credentialStore, OkHttpClient(), baseUrl, baseUrl, baseUrl, fixedClock)
        val client = DirectEuApiClient(
            credentialStore = credentialStore,
            oAuthManager = oauth,
            snapshotCache = snapshotCache,
            rateLimitGuard = rateLimitGuard,
            httpClient = OkHttpClient(),
            spaBaseUrl = baseUrl,
            cciBaseUrl = baseUrl,
            clock = fixedClock,
        )

        val info = client.fetchCcncSoftwareVersion()
        assertNotNull(info)
        assertEquals("NX4e_P.EUR.ccNC.001.002.250601", info?.firmwareVersion)
        assertEquals("EUR.18.43.67.013.631.0", info?.mapVersion)
        assertTrue(info?.otaAvailable == true)
    }

    @Test
    fun `GspaCipher matches Python reference X-Stamp output and dispatches window-curtain`() = runTest {
        val paramsFile = listOf(
            java.io.File("src/main/assets/hyundai_cipher_params.json"),
            java.io.File("app/src/main/assets/hyundai_cipher_params.json"),
        ).first { it.exists() }
        val cipher = paramsFile.inputStream().use {
            com.custom.hyundai.data.auth.GspaCipher.fromStream(it)
        }

        val encHex = cipher.encryptBlock("0123456789abcdef".toByteArray())
            .joinToString("") { "%02x".format(it) }
        assertEquals("072936739c809aa3f9e2a9a7fb5fdb05", encHex)
        assertEquals(
            "EB47Evu8RDZXdERcUJBq+NUMbyPpgaTZoB3wtxm40HOBeg==",
            cipher.computeXStamp(tsid = "TESTTSID123456", epochSeconds = 1700000000L, userId = "user-123"),
        )

        credentialStore.setVehicleId("veh-nx4")
        credentialStore.setCcuCcs2Support(2)
        val bodies = mutableListOf<String>()
        var capturedStamp: String? = null
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                if (request.path == "/gspa/v1/remote/vehicles/veh-nx4/window-curtain") {
                    capturedStamp = request.getHeader("X-Stamp")
                    bodies += request.body.readUtf8()
                    return MockResponse().setResponseCode(202)
                        .setBody("""{"metaInfo":{"retCode":"S","resCode":"202-000"},"data":{"SID":"sid-win-1"}}""")
                }
                if (request.path == "/gspa/v1/status/vehicles/veh-nx4/update-status") {
                    return MockResponse().setResponseCode(202)
                        .setBody("""{"metaInfo":{"retCode":"S","resCode":"202-000"},"data":{"pollingState":"SUCCESS"}}""")
                }
                return MockResponse().setResponseCode(404)
            }
        }

        val baseUrl = server.url("").toString().trimEnd('/')
        val oauth = EuOAuthManager(credentialStore, OkHttpClient(), baseUrl, baseUrl, baseUrl, fixedClock)
        val client = DirectEuApiClient(
            credentialStore = credentialStore,
            oAuthManager = oauth,
            snapshotCache = snapshotCache,
            rateLimitGuard = rateLimitGuard,
            httpClient = OkHttpClient(),
            spaBaseUrl = baseUrl,
            cciBaseUrl = baseUrl,
            gspaBaseUrl = baseUrl,
            gspaCipherProvider = { cipher },
            clock = fixedClock,
        )

        val actionId = client.controlWindows("ctrl-gspa-1", WindowAction.VENT)
        assertEquals("gspa:sid-win-1", actionId)
        assertNotNull(capturedStamp)
        val ventBody = JSONObject(bodies.single())
        assertEquals("vent", ventBody.getString("command"))
        assertEquals("L", ventBody.getString("drvSeatLoc"))
        assertEquals(2, ventBody.getInt("drvSeatWindow"))
        assertEquals(2, ventBody.getInt("psgSeatWindow"))
        assertEquals(CommandPollResult.SUCCESS, client.pollCommandStatus(actionId))
    }
}

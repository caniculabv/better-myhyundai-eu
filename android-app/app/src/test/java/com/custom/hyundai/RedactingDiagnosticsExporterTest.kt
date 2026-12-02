package com.custom.hyundai

import com.custom.hyundai.data.auth.AuthFlow
import com.custom.hyundai.data.auth.CredentialStore
import com.custom.hyundai.data.auth.StoredTokens
import com.custom.hyundai.data.local.SnapshotCache
import com.custom.hyundai.domain.Battery12VStatus
import com.custom.hyundai.domain.ClimateStatus
import com.custom.hyundai.domain.DoorsStatus
import com.custom.hyundai.domain.LocationStatus
import com.custom.hyundai.domain.PowertrainStatus
import com.custom.hyundai.domain.QuotaStatus
import com.custom.hyundai.domain.RateLimitGuard
import com.custom.hyundai.domain.RedactingDiagnosticsExporter
import com.custom.hyundai.domain.TiresStatus
import com.custom.hyundai.domain.VehicleSnapshot
import com.custom.hyundai.domain.WindowsStatus
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset

class RedactingDiagnosticsExporterTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun `exported diagnostics bundle redacts tokens, PIN, email, UUIDs, BT MAC, and GPS coordinates`() {
        val store = InMemoryKeyValueStore()
        val creds = CredentialStore(store).apply {
            setAccountEmail("secret.driver@example.com")
            setPin("9876")
            setDeviceId("device-secret-uuid-999")
            setVehicleId("vehicle-secret-uuid-888")
            setStampSeed("U2VjcmV0U3RhbXBTZWVk")
            setAutoLockEnabled(true)
            setAutoLockBtName("TUCSON")
            setAutoLockBtAddress("AA:BB:CC:11:22:33")
            setAutoLockDelaySeconds(60)
            saveTokensAtomically(
                StoredTokens(
                    accessToken = "super-secret-access-token",
                    refreshToken = "super-secret-refresh-token",
                    tokenExpiryEpochMs = 9999999L,
                    authFlow = AuthFlow.LEGACY_OAUTH,
                )
            )
        }
        val clock = Clock.fixed(Instant.parse("2026-12-01T21:30:00Z"), ZoneOffset.UTC)
        val guard = RateLimitGuard(store, clock = clock)
        val cache = SnapshotCache(File(tempFolder.root, "snapshot.json")).apply {
            writeSync(
                VehicleSnapshot(
                    vehicleId = "vehicle-secret-uuid-888",
                    nickname = "Hyundai Tucson",
                    lastUpdatedAt = "2026-12-01T21:20:00Z",
                    fetchedAt = "2026-12-01T21:25:00Z",
                    isCached = true,
                    doors = DoorsStatus(locked = true),
                    windows = WindowsStatus(),
                    powertrain = PowertrainStatus(fuelLevelPercent = 72.0, fuelRangeKm = 380.0, odometerKm = 10768.5),
                    battery12V = Battery12VStatus(socPercent = 74),
                    tires = TiresStatus(),
                    climate = ClimateStatus(),
                    location = LocationStatus(latitude = 45.65791, longitude = 25.60123, updatedAt = "2026-12-01T21:10:00Z"),
                    quota = QuotaStatus(0, 15, null),
                )
            )
        }

        val jsonText = RedactingDiagnosticsExporter.buildRedactedReport(
            credentialStore = creds,
            rateLimitGuard = guard,
            snapshotCache = cache,
            clock = clock,
        )

        // Secrets & PII must NEVER appear in exported text
        assertFalse(jsonText.contains("super-secret-access-token"))
        assertFalse(jsonText.contains("super-secret-refresh-token"))
        assertFalse(jsonText.contains("9876"))
        assertFalse(jsonText.contains("secret.driver@example.com"))
        assertFalse(jsonText.contains("device-secret-uuid-999"))
        assertFalse(jsonText.contains("vehicle-secret-uuid-888"))
        assertFalse(jsonText.contains("AA:BB:CC:11:22:33"))
        assertFalse(jsonText.contains("45.65791"))
        assertFalse(jsonText.contains("25.60123"))

        // Non-sensitive fields remain intact for debugging
        val root = JSONObject(jsonText)
        assertEquals("[REDACTED]", root.getJSONObject("identity").getString("accessToken"))
        assertEquals("[REDACTED]", root.getJSONObject("identity").getString("refreshToken"))
        assertTrue(root.getJSONObject("identity").getBoolean("pinConfigured"))
        assertEquals(60, root.getJSONObject("securityAndPreferences").getInt("autoLockDelaySeconds"))
        assertEquals("TUCSON", root.getJSONObject("securityAndPreferences").getString("autoLockBtName"))
        assertEquals(10768.5, root.getJSONObject("cachedSnapshot").getDouble("odometerKm"), 0.01)
    }
}

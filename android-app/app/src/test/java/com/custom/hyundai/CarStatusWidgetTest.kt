package com.custom.hyundai

import com.custom.hyundai.data.local.SnapshotCache
import com.custom.hyundai.domain.Battery12VStatus
import com.custom.hyundai.domain.ClimateStatus
import com.custom.hyundai.domain.DoorsStatus
import com.custom.hyundai.domain.LocationStatus
import com.custom.hyundai.domain.PowertrainStatus
import com.custom.hyundai.domain.QuotaStatus
import com.custom.hyundai.domain.TiresStatus
import com.custom.hyundai.domain.VehicleSnapshot
import com.custom.hyundai.domain.WindowsStatus
import com.custom.hyundai.domain.shouldShowClimateControls
import com.custom.hyundai.widget.BatterySeverity
import com.custom.hyundai.widget.WidgetLockState
import com.custom.hyundai.widget.WidgetSnapshotFormatter
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset

class CarStatusWidgetTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private val fixedClock = Clock.fixed(Instant.parse("2026-12-01T20:30:00Z"), ZoneOffset.UTC)

    private fun sampleSnapshot(
        locked: Boolean? = true,
        socPercent: Int? = 82,
        lastUpdatedAt: String? = "2026-12-01T20:25:00Z",
        evBatteryPercent: Int? = null,
    ) = VehicleSnapshot(
        vehicleId = "veh-nx4",
        nickname = "Hyundai Tucson",
        lastUpdatedAt = lastUpdatedAt,
        fetchedAt = "2026-12-01T20:30:00Z",
        isCached = true,
        doors = DoorsStatus(locked = locked),
        windows = WindowsStatus(),
        powertrain = PowertrainStatus(
            fuelLevelPercent = 72.4,
            fuelRangeKm = 383.2,
            evBatteryPercent = evBatteryPercent,
        ),
        battery12V = Battery12VStatus(socPercent = socPercent),
        tires = TiresStatus(),
        climate = ClimateStatus(),
        location = LocationStatus(),
        quota = QuotaStatus(wakeupsUsedToday = 0, wakeupsDailyLimit = 15),
    )

    @Test
    fun `WidgetSnapshotFormatter formats lock pill, fuel range, lights label, relative age, and 12V battery severity tiers`() {
        val normal = WidgetSnapshotFormatter.format(sampleSnapshot(locked = true, socPercent = 75), fixedClock)
        assertEquals("Hyundai Tucson", normal.nickname)
        assertEquals("LOCKED", normal.lockLabel)
        assertEquals(WidgetLockState.LOCKED, normal.lockState)
        assertEquals("Lights", normal.lightsButtonLabel)
        assertEquals("Fuel 72% • 383 km", normal.fuelText)
        assertEquals("12V 75%", normal.batteryText)
        assertEquals(BatterySeverity.NORMAL, normal.batterySeverity)
        assertEquals("Updated 5m ago", normal.relativeUpdatedText)

        val amber = WidgetSnapshotFormatter.format(sampleSnapshot(locked = false, socPercent = 74), fixedClock)
        assertEquals("UNLOCKED", amber.lockLabel)
        assertEquals(WidgetLockState.UNLOCKED, amber.lockState)
        assertEquals(BatterySeverity.AMBER, amber.batterySeverity)

        val red = WidgetSnapshotFormatter.format(sampleSnapshot(locked = false, socPercent = 69), fixedClock)
        assertEquals("12V 69%", red.batteryText)
        assertEquals(BatterySeverity.RED, red.batterySeverity)
    }

    @Test
    fun `WidgetSnapshotFormatter handles null snapshot gracefully`() {
        val formatted = WidgetSnapshotFormatter.format(null, fixedClock)
        assertEquals("Hyundai Tucson", formatted.nickname)
        assertEquals("UNKNOWN", formatted.lockLabel)
        assertEquals(WidgetLockState.UNKNOWN, formatted.lockState)
        assertEquals("Lights", formatted.lightsButtonLabel)
        assertEquals("12V --%", formatted.batteryText)
        assertEquals(BatterySeverity.UNKNOWN, formatted.batterySeverity)
    }

    @Test
    fun `climate controls hidden on ICE_MHEV unless override enabled, and visible on EV_PHEV`() {
        val iceSnapshot = sampleSnapshot(evBatteryPercent = null)
        val evSnapshot = sampleSnapshot(evBatteryPercent = 64)

        assertEquals(false, null.shouldShowClimateControls(showOverride = false))
        assertEquals(false, iceSnapshot.shouldShowClimateControls(showOverride = false))
        assertEquals(true, iceSnapshot.shouldShowClimateControls(showOverride = true))
        assertEquals(true, evSnapshot.shouldShowClimateControls(showOverride = false))
    }

    @Test
    fun `SnapshotCache write invokes update listener cleanly`() = runTest {
        val file = File(tempFolder.root, "snapshot_cache.json")
        var notifiedSnapshot: VehicleSnapshot? = null
        val cache = SnapshotCache(file) { updated -> notifiedSnapshot = updated }
        val expected = sampleSnapshot(locked = true, socPercent = 74)

        cache.write(expected)

        assertSame(expected, notifiedSnapshot)
        assertEquals(expected, cache.readSync())
    }
}

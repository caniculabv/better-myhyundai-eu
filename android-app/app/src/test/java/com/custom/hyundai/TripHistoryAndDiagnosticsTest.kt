package com.custom.hyundai

import com.custom.hyundai.domain.RateLimitGuard
import com.custom.hyundai.domain.TelemetryParser
import com.custom.hyundai.domain.TripHistoryParser
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset

class TripHistoryAndDiagnosticsTest {

    @Test
    fun `TripHistoryParser parses monthly totals and daily trip entries`() {
        val monthly = JSONObject().put(
            "resMsg",
            JSONObject()
                .put("tripDist", 412.6)
                .put("tripDrvTime", 390)
                .put("tripAvgSpeed", 63.4)
                .put("tripMaxSpeed", 128.0),
        )
        val daily = JSONObject().put(
            "resMsg",
            JSONObject().put(
                "dayTripList",
                JSONArray()
                    .put(
                        JSONObject()
                            .put("tripDay", "20261202")
                            .put("tripStartTime", "081500")
                            .put("tripEndTime", "084200")
                            .put("tripDist", 18.4)
                            .put("tripDrvTime", 27)
                            .put("tripAvgSpeed", 40.8)
                            .put("tripMaxSpeed", 78.0),
                    ),
            ),
        )

        val summary = TripHistoryParser.parseMonthlyAndDaily("202612", monthly, daily)
        assertEquals(412.6, summary.totalDistanceKm, 0.01)
        assertEquals(390, summary.totalDriveMinutes)
        assertEquals(63.4, summary.avgSpeedKmh ?: 0.0, 0.01)
        assertEquals(128.0, summary.maxSpeedKmh ?: 0.0, 0.01)
        assertEquals(1, summary.dailyTrips.size)
        assertEquals("2026-12-02", summary.dailyTrips.first().date)
        assertEquals("08:15", summary.dailyTrips.first().startTime)
        assertEquals("08:42", summary.dailyTrips.first().endTime)
    }

    @Test
    fun `TelemetryParser extracts CCS2 warning lights and maintenance countdown`() {
        val parser = TelemetryParser(
            rateLimitGuard = RateLimitGuard(InMemoryKeyValueStore()),
            clock = Clock.fixed(Instant.parse("2026-12-02T09:00:00Z"), ZoneOffset.UTC),
        )

        val root = JSONObject().put(
            "resMsg",
            JSONObject().put(
                "state",
                JSONObject().put(
                    "Vehicle",
                    JSONObject()
                        .put("Date", "2026-12-02T08:55:00Z")
                        .put(
                            "Drivetrain",
                            JSONObject()
                                .put("EngineWarning", 1)
                                .put("FuelSystem", JSONObject().put("FuelLevel", 10.5).put("LowFuelWarning", 1)),
                        )
                        .put(
                            "Body",
                            JSONObject().put(
                                "Windshield",
                                JSONObject().put(
                                    "Front",
                                    JSONObject().put("WasherFluid", JSONObject().put("LevelLow", 1)),
                                ),
                            ),
                        )
                        .put(
                            "Chassis",
                            JSONObject()
                                .put("Brake", JSONObject().put("ABSWarning", 1).put("FluidLow", 0))
                                .put(
                                    "Axle",
                                    JSONObject().put(
                                        "Row1",
                                        JSONObject().put(
                                            "Left",
                                            JSONObject().put("Tire", JSONObject().put("PressureLow", 1).put("Pressure", 1.9)),
                                        ),
                                    ),
                                ),
                        )
                        .put("Electronics", JSONObject().put("SmartKey", JSONObject().put("BatteryWarning", 1)))
                        .put(
                            "Service",
                            JSONObject().put(
                                "ConnectedCar",
                                JSONObject().put(
                                    "Maintenance",
                                    JSONObject().put("RemainTime", 45).put("RemainDistance", 1250.0),
                                ),
                            ),
                        ),
                ),
            ),
        )

        val snap = parser.parseSnapshot(
            vehicleId = "veh-nx4",
            nickname = "Tucson NX4",
            statusRoot = root,
            parkedLocationRoot = null,
            previousSnapshot = null,
            isCached = true,
        )

        assertTrue(snap.diagnostics.engineWarning)
        assertTrue(snap.diagnostics.absWarning)
        assertTrue(snap.diagnostics.lowWasherFluid)
        assertTrue(snap.diagnostics.smartKeyBatteryWarning)
        assertTrue(snap.diagnostics.fuelLowWarning)
        assertTrue(snap.diagnostics.tirePressureLowFl)
        assertEquals(45, snap.diagnostics.maintenanceRemainingDays)
        assertEquals(1250.0, snap.diagnostics.maintenanceRemainingKm ?: 0.0, 0.01)
    }
}

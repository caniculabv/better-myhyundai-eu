package com.custom.hyundai

import com.custom.hyundai.domain.DoorsStatus
import com.custom.hyundai.domain.QuotaStatus
import com.custom.hyundai.domain.RateLimitGuard
import com.custom.hyundai.domain.TelemetryParser
import com.custom.hyundai.domain.TiresStatus
import com.custom.hyundai.domain.VehicleSnapshot
import com.custom.hyundai.domain.WindowsStatus
import com.custom.hyundai.domain.Battery12VStatus
import com.custom.hyundai.domain.ClimateStatus
import com.custom.hyundai.domain.LocationStatus
import com.custom.hyundai.domain.PowertrainStatus
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset

class TelemetryParserTest {

    private val fixedClock = Clock.fixed(Instant.parse("2026-12-01T19:00:00Z"), ZoneOffset.UTC)
    private val guard = RateLimitGuard(InMemoryKeyValueStore(), clock = fixedClock)
    private val parser = TelemetryParser(guard, fixedClock)

    @Test
    fun `parses CCS2 payload with vented window, 12V reliability, and PSI to bar conversion`() {
        val ccs2Json = JSONObject(
            """
            {
              "retCode": "S",
              "resCode": "0000",
              "resMsg": {
                "state": {
                  "Vehicle": {
                    "Date": "2026-12-01T18:50:00Z",
                    "DrivingReady": false,
                    "Drivetrain": {
                      "Odometer": 18420.5,
                      "FuelSystem": {
                        "FuelLevel": 68,
                        "DTE": { "Total": 540, "Unit": 1 }
                      }
                    },
                    "Electronics": {
                      "Battery": { "Level": 82, "SensorReliability": 0 }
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
                      },
                      "Window": {
                        "Row1": {
                          "Driver": { "Open": 0, "OpenLevel": 2 },
                          "Passenger": { "Open": 0, "OpenLevel": 0 }
                        }
                      },
                      "HVAC": {
                        "Row1": {
                          "Driver": {
                            "Blower": { "SpeedLevel": 0 },
                            "Temperature": { "Value": "21.5", "Unit": 0 }
                          }
                        }
                      }
                    },
                    "Body": {
                      "Trunk": { "Open": false },
                      "Hood": { "Open": false },
                      "Windshield": {
                        "Front": { "Defog": { "State": 0 } },
                        "Rear": { "Defog": { "State": 0 } }
                      }
                    },
                    "Chassis": {
                      "Axle": {
                        "Tire": { "PressureUnit": 0, "PressureLow": 0 },
                        "Row1": {
                          "Left": { "Tire": { "Pressure": 35, "PressureLow": 0 } },
                          "Right": { "Tire": { "Pressure": 35, "PressureLow": 0 } }
                        },
                        "Row2": {
                          "Left": { "Tire": { "Pressure": 34, "PressureLow": 0 } },
                          "Right": { "Tire": { "Pressure": 34, "PressureLow": 0 } }
                        }
                      }
                    }
                  }
                }
              }
            }
            """.trimIndent()
        )

        val snap = parser.parseSnapshot(
            vehicleId = "veh-1",
            nickname = "Tucson NX4",
            statusRoot = ccs2Json,
            parkedLocationRoot = null,
            previousSnapshot = null,
            isCached = true,
        )

        assertEquals(true, snap.doors.locked)
        assertEquals(true, snap.windows.frontLeftOpen) // OpenLevel=2 vented window
        assertEquals(false, snap.windows.frontRightOpen)
        assertEquals(68.0, snap.powertrain.fuelLevelPercent)
        assertEquals(540.0, snap.powertrain.fuelRangeKm)
        assertEquals(18420.5, snap.powertrain.odometerKm)
        assertEquals(82, snap.battery12V.socPercent)
        assertFalse(snap.battery12V.warning)
        assertEquals(21.5, snap.climate.targetTempC)
        // 35 psi * 0.0689476 = 2.41 bar; 34 psi * 0.0689476 = 2.34 bar
        assertEquals(2.41, snap.tires.frontLeftBar)
        assertEquals(2.34, snap.tires.rearLeftBar)
        assertEquals("2026-12-01T18:50:00Z", snap.tires.measuredAt)
    }

    @Test
    fun `converts kPa (both 5-kPa step and direct kPa) to bar and ignores 255 sentinel`() {
        // 5-kPa step encoding: 48 * 5 = 240 kPa = 2.40 bar
        assertEquals(2.4, parser.parseCcs2TirePressureBar(JSONObject("""{"Pressure":48}"""), pressureUnit = 1))
        // Direct kPa encoding: 240 kPa / 100 = 2.40 bar
        assertEquals(2.4, parser.parseCcs2TirePressureBar(JSONObject("""{"Pressure":240}"""), pressureUnit = 1))
        // 255 sentinel -> null
        assertNull(parser.parseCcs2TirePressureBar(JSONObject("""{"Pressure":255}"""), pressureUnit = 1))
        assertNull(parser.parseCcs2TirePressureBar(JSONObject("""{"Pressure":250}"""), pressureUnit = 2))
    }

    @Test
    fun `parses legacy SPA payload and preserves prior tires when legacy lacks per-tire values`() {
        val previous = VehicleSnapshot(
            vehicleId = "veh-legacy",
            nickname = "Tucson",
            lastUpdatedAt = "2026-12-01T16:00:00Z",
            fetchedAt = "2026-12-01T16:05:00Z",
            isCached = true,
            doors = DoorsStatus(locked = true),
            windows = WindowsStatus(),
            powertrain = PowertrainStatus(),
            battery12V = Battery12VStatus(socPercent = 80),
            tires = TiresStatus(2.5, 2.5, 2.4, 2.4, false, "2026-12-01T16:00:00Z"),
            climate = ClimateStatus(),
            location = LocationStatus(),
            quota = QuotaStatus(0, 15, null),
        )

        val legacyJson = JSONObject(
            """
            {
              "retCode": "S",
              "resCode": "0000",
              "resMsg": {
                "vehicleStatusInfo": {
                  "odometer": { "value": 12345.0, "unit": 1 },
                  "vehicleStatus": {
                    "time": "20261201190000",
                    "doorLock": false,
                    "engine": false,
                    "fuelLevel": 42,
                    "dte": { "value": 310, "unit": 1 },
                    "battery": { "batSoc": 65 },
                    "airCtrlOn": true,
                    "defrost": true,
                    "sideBackWindowHeat": 1,
                    "airTemp": { "value": "0FH", "unit": 0 },
                    "doorOpen": { "frontLeft": 1, "frontRight": 0, "backLeft": 0, "backRight": 0 },
                    "windowOpen": { "frontLeft": 0, "frontRight": 0, "backLeft": 0, "backRight": 0 },
                    "trunkOpen": false,
                    "hoodOpen": false,
                    "tirePressureLamp": { "tirePressureLampAll": 0 }
                  }
                }
              }
            }
            """.trimIndent()
        )

        val snap = parser.parseSnapshot(
            vehicleId = "veh-legacy",
            nickname = "Tucson",
            statusRoot = legacyJson,
            parkedLocationRoot = null,
            previousSnapshot = previous,
            isCached = true,
        )

        assertEquals(false, snap.doors.locked)
        assertEquals(true, snap.doors.frontLeftOpen)
        assertEquals(42.0, snap.powertrain.fuelLevelPercent)
        assertEquals(310.0, snap.powertrain.fuelRangeKm)
        assertEquals(12345.0, snap.powertrain.odometerKm)
        assertEquals(65, snap.battery12V.socPercent)
        assertTrue(snap.battery12V.warning) // < 70% triggers warning
        assertEquals(21.5, snap.climate.targetTempC) // 0x0F = 15 -> 14.0 + 7.5 = 21.5
        assertTrue(snap.climate.airCtrlOn)
        assertTrue(snap.climate.defrostOn)
        assertTrue(snap.climate.rearWindowHeatingOn)
        // Preserves prior tire pressures & measuredAt
        assertEquals(2.5, snap.tires.frontLeftBar)
        assertEquals("2026-12-01T16:00:00Z", snap.tires.measuredAt)
    }

    @Test
    fun `unreliable 12V battery sensor (SensorReliability=1) maps socPercent to null`() {
        val json = JSONObject(
            """
            {
              "resMsg": {
                "state": {
                  "Vehicle": {
                    "Date": "2026-12-01T18:50:00Z",
                    "Electronics": { "Battery": { "Level": 255, "SensorReliability": 1 } }
                  }
                }
              }
            }
            """.trimIndent()
        )
        val snap = parser.parseSnapshot("veh-1", "Tucson", json, null, null, isCached = true)
        assertNull(snap.battery12V.socPercent)
    }

    @Test
    fun `parses legacy odometer from resMsg odometer and vehicleStatus odometer`() {
        val resMsgOdo = JSONObject(
            """
            {
              "resMsg": {
                "odometer": { "value": 31200.4, "unit": 1 },
                "doorLock": true,
                "fuelLevel": 50
              }
            }
            """.trimIndent()
        )
        val snap1 = parser.parseSnapshot("veh-1", "Tucson", resMsgOdo, null, null, isCached = true)
        assertEquals(31200.4, snap1.powertrain.odometerKm)

        val directOdo = JSONObject(
            """
            {
              "resMsg": {
                "vehicleStatus": {
                  "odometer": 31250.8,
                  "doorLock": true,
                  "fuelLevel": 49
                }
              }
            }
            """.trimIndent()
        )
        val snap2 = parser.parseSnapshot("veh-1", "Tucson", directOdo, null, null, isCached = true)
        assertEquals(31250.8, snap2.powertrain.odometerKm)
    }

    @Test
    fun `parses Driver 1, Driver 2, Guest, and Valet Mode from CCS2 and GSPA payloads`() {
        val d1Json = JSONObject(
            """
            {
              "resMsg": {
                "drvProfile": 1,
                "state": { "Vehicle": { "Body": { "Windshield": {} }, "Cabin": { "Door": { "Row1": { "Driver": { "Lock": 1 } } } } } }
              }
            }
            """.trimIndent()
        )
        val s1 = parser.parseSnapshot("veh-1", "Tucson", d1Json, null, null, isCached = true)
        assertEquals(com.custom.hyundai.domain.DriverProfileSlot.DRIVER_1, s1.driverProfile.slot)
        assertEquals(false, s1.driverProfile.valetModeActive)

        val d2Json = JSONObject(
            """
            {
              "resMsg": {
                "state": {
                  "Vehicle": {
                    "DriverProfile": { "ActiveProfile": 2, "profileName": "Elena" },
                    "Cabin": { "Door": { "Row1": { "Driver": { "Lock": 1 } } } }
                  }
                }
              }
            }
            """.trimIndent()
        )
        val s2 = parser.parseSnapshot("veh-1", "Tucson", d2Json, null, null, isCached = true)
        assertEquals(com.custom.hyundai.domain.DriverProfileSlot.DRIVER_2, s2.driverProfile.slot)
        assertEquals("Elena", s2.driverProfile.cloudName)

        val guestExtra = JSONObject("""{"resMsg":{"profileId":3}}""")
        val sGuest = parser.parseSnapshot("veh-1", "Tucson", JSONObject("""{"resMsg":{"doorLock":true}}"""), null, null, true, guestExtra)
        assertEquals(com.custom.hyundai.domain.DriverProfileSlot.GUEST, sGuest.driverProfile.slot)

        val valetExtra = JSONObject("""{"resMsg":{"valetMode":true,"speed":108.5}}""")
        val sValet = parser.parseSnapshot("veh-1", "Tucson", JSONObject("""{"resMsg":{"doorLock":false}}"""), null, null, true, valetExtra)
        assertEquals(com.custom.hyundai.domain.DriverProfileSlot.VALET, sValet.driverProfile.slot)
        assertEquals(true, sValet.driverProfile.valetModeActive)
        assertEquals(108.5, sValet.driverProfile.speedKmh)
    }
}

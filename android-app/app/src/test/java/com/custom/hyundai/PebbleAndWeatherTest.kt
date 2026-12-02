package com.custom.hyundai

import com.custom.hyundai.data.auth.CredentialStore
import com.custom.hyundai.data.remote.WeatherService
import com.custom.hyundai.domain.PebbleOrderManager
import com.custom.hyundai.domain.PebbleType
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Before
import org.junit.Test
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset

class PebbleAndWeatherTest {

    private lateinit var server: MockWebServer

    @Before
    fun setup() {
        server = MockWebServer()
        server.start()
    }

    @After
    fun teardown() {
        server.shutdown()
    }

    @Test
    fun `PebbleOrderManager returns default order when empty and persists reordered pebbles in CredentialStore`() {
        val creds = CredentialStore(InMemoryKeyValueStore())
        assertEquals(PebbleType.DEFAULT_ORDER, creds.getPebbleOrder())

        val custom = listOf(
            PebbleType.LOCATION_WEATHER,
            PebbleType.BATTERY_12V,
            PebbleType.FUEL_RANGE,
            PebbleType.TIRE_PRESSURES,
            PebbleType.DOORS_WINDOWS,
            PebbleType.ODOMETER,
        )
        creds.setPebbleOrder(custom)
        assertEquals(custom, creds.getPebbleOrder())

        // Partial/corrupted CSV appends missing pebble cards rather than dropping them
        val recovered = PebbleOrderManager.parseOrder("battery_12v,invalid_card,battery_12v")
        assertEquals(6, recovered.size)
        assertEquals(PebbleType.BATTERY_12V, recovered.first())
    }

    @Test
    fun `WeatherService fetches Open-Meteo current_weather and caches for 15 minutes`() = runTest {
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody("""{"current_weather":{"temperature":6.4,"weathercode":2}}""")
        )

        val baseUrl = server.url("").toString().trimEnd('/')
        val service = WeatherService(
            httpClient = OkHttpClient(),
            baseUrl = baseUrl,
            clock = Clock.fixed(Instant.parse("2026-12-01T21:00:00Z"), ZoneOffset.UTC),
        )

        val first = service.getWeatherAt(45.6579, 25.6012)
        assertNotNull(first)
        assertEquals(6.4, first!!.tempC, 0.01)
        assertEquals("Partly cloudy", first.summary)
        assertEquals("⛅", first.icon)

        // Second call within TTL hits in-memory cache (1 request total)
        val second = service.getWeatherAt(45.6579, 25.6012)
        assertEquals(first, second)
        assertEquals(1, server.requestCount)
    }
}

package com.custom.hyundai.data.remote

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.time.Clock
import java.util.Locale
import kotlin.math.roundToInt

data class LocalWeather(
    val tempC: Double,
    val weatherCode: Int,
    val icon: String,
    val summary: String,
)

/**
 * Fetches lightweight current weather at parked GPS coordinates from Open-Meteo
 * (`https://api.open-meteo.com/v1/forecast?...&current_weather=true`, no API key required),
 * with a 15-minute in-memory cache keyed on rounded coordinates.
 */
class WeatherService(
    private val httpClient: OkHttpClient = OkHttpClient(),
    private val baseUrl: String = DEFAULT_OPEN_METEO_URL,
    private val clock: Clock = Clock.systemUTC(),
) {
    private data class CacheEntry(
        val key: String,
        val fetchedAtMs: Long,
        val weather: LocalWeather,
    )

    private val lock = Any()
    private var cached: CacheEntry? = null

    suspend fun getWeatherAt(lat: Double, lon: Double): LocalWeather? = withContext(Dispatchers.IO) {
        val key = String.format(Locale.US, "%.2f,%.2f", lat, lon)
        val nowMs = clock.instant().toEpochMilli()
        synchronized(lock) {
            val hit = cached
            if (hit != null && hit.key == key && nowMs - hit.fetchedAtMs < CACHE_TTL_MS) {
                return@withContext hit.weather
            }
        }

        val url = String.format(
            Locale.US,
            "%s/v1/forecast?latitude=%.4f&longitude=%.4f&current_weather=true",
            baseUrl.trimEnd('/'),
            lat,
            lon,
        )
        val request = Request.Builder().url(url).get().build()
        val parsed = runCatching {
            httpClient.newCall(request).execute().use { resp ->
                if (!resp.isSuccessful) return@use null
                val raw = resp.body?.string().orEmpty()
                parseOpenMeteoJson(raw)
            }
        }.getOrNull()

        if (parsed != null) {
            synchronized(lock) {
                cached = CacheEntry(key = key, fetchedAtMs = nowMs, weather = parsed)
            }
        }
        parsed
    }

    internal fun parseOpenMeteoJson(rawBody: String): LocalWeather? {
        val root = runCatching { JSONObject(rawBody) }.getOrNull() ?: return null
        val current = root.optJSONObject("current_weather") ?: return null
        val temp = current.optDouble("temperature")
        if (temp.isNaN()) return null
        val code = current.optInt("weathercode", -1)
        val (icon, summary) = mapWmoCode(code)
        return LocalWeather(
            tempC = (temp * 10.0).roundToInt() / 10.0,
            weatherCode = code,
            icon = icon,
            summary = summary,
        )
    }

    companion object {
        const val DEFAULT_OPEN_METEO_URL = "https://api.open-meteo.com"
        private const val CACHE_TTL_MS = 15 * 60 * 1000L

        fun mapWmoCode(code: Int): Pair<String, String> = when (code) {
            0 -> "☀️" to "Clear"
            1, 2 -> "⛅" to "Partly cloudy"
            3 -> "☁️" to "Overcast"
            45, 48 -> "🌫️" to "Fog"
            51, 53, 55, 56, 57 -> "🌦️" to "Drizzle"
            61, 63, 65, 66, 67, 80, 81, 82 -> "🌧️" to "Rain"
            71, 73, 75, 77, 85, 86 -> "❄️" to "Snow"
            95, 96, 99 -> "⛈️" to "Thunderstorm"
            else -> "🌡️" to "Local weather"
        }
    }
}

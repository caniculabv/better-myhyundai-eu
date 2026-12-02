package com.custom.hyundai.v2

import android.content.Context
import android.location.Geocoder
import android.net.Uri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.Locale

data class ResolvedDestination(
    val name: String,
    val latitude: Double,
    val longitude: Double,
    val address: String? = null,
)

/**
 * Extracts coordinates and place names from `geo:` URIs, Google Maps links (including
 * `maps.app.goo.gl` redirects), Waze URLs, or plain shared address strings.
 */
class SharedLocationResolver(
    private val httpClient: OkHttpClient = OkHttpClient.Builder().followRedirects(true).build(),
) {

    suspend fun resolve(context: Context, rawTextOrUri: String, rawSubject: String?): ResolvedDestination? =
        withContext(Dispatchers.IO) {
            val trimmed = rawTextOrUri.trim()
            if (trimmed.isEmpty()) return@withContext null

            parseDirectCoords(trimmed, rawSubject)?.let { return@withContext it }

            val urlRegex = Regex("https?://\\S+")
            val urlMatch = urlRegex.find(trimmed)?.value
            if (urlMatch != null) {
                val expanded = followRedirects(urlMatch) ?: urlMatch
                parseDirectCoords(expanded, rawSubject)?.let { return@withContext it }
            }

            if (Geocoder.isPresent()) {
                val query = trimmed.replace(urlRegex, "").trim().ifBlank { rawSubject.orEmpty().trim() }
                if (query.isNotBlank()) {
                    @Suppress("DEPRECATION")
                    val hit = runCatching {
                        Geocoder(context, Locale.getDefault()).getFromLocationName(query, 1)?.firstOrNull()
                    }.getOrNull()
                    if (hit != null) {
                        val addrLine = hit.getAddressLine(0) ?: query
                        return@withContext ResolvedDestination(
                            name = rawSubject?.takeIf { it.isNotBlank() } ?: query,
                            latitude = hit.latitude,
                            longitude = hit.longitude,
                            address = addrLine,
                        )
                    }
                }
            }
            null
        }

    private fun parseDirectCoords(text: String, rawSubject: String?): ResolvedDestination? {
        // 1. geo:lat,lon?q=lat,lon(Label)
        if (text.startsWith("geo:", ignoreCase = true)) {
            val uri = runCatching { Uri.parse(text) }.getOrNull()
            val q = uri?.getQueryParameter("q")
            val parenLabel = Regex("\\(([^)]+)\\)").find(text)?.groupValues?.getOrNull(1)
            val ssp = text.substringAfter("geo:", "").substringBefore("?")
            val pair = extractLatLon(q ?: ssp) ?: extractLatLon(ssp)
            if (pair != null) {
                return ResolvedDestination(
                    name = parenLabel?.ifBlank { null } ?: rawSubject?.ifBlank { null } ?: "Shared Destination",
                    latitude = pair.first,
                    longitude = pair.second,
                )
            }
        }

        // 2. Google Maps !3dLAT!4dLON or @LAT,LON or q=LAT,LON or Waze ll=LAT,LON
        val patterns = listOf(
            Regex("!3d(-?\\d+\\.\\d+)!4d(-?\\d+\\.\\d+)"),
            Regex("@(-?\\d+\\.\\d+),(-?\\d+\\.\\d+)"),
            Regex("[?&](?:q|ll|destination|center)=(-?\\d+\\.\\d+)(?:,|%2C)(-?\\d+\\.\\d+)"),
        )
        for (regex in patterns) {
            val m = regex.find(text) ?: continue
            val lat = m.groupValues[1].toDoubleOrNull() ?: continue
            val lon = m.groupValues[2].toDoubleOrNull() ?: continue
            if (lat in -90.0..90.0 && lon in -180.0..180.0) {
                val placeName = rawSubject?.ifBlank { null }
                    ?: text.lines().firstOrNull { !it.startsWith("http") && it.isNotBlank() }?.trim()
                    ?: "Shared Location"
                return ResolvedDestination(name = placeName, latitude = lat, longitude = lon)
            }
        }
        return null
    }

    private fun extractLatLon(raw: String?): Pair<Double, Double>? {
        if (raw.isNullOrBlank()) return null
        val m = Regex("(-?\\d+\\.\\d+)\\s*,\\s*(-?\\d+\\.\\d+)").find(raw) ?: return null
        val lat = m.groupValues[1].toDoubleOrNull() ?: return null
        val lon = m.groupValues[2].toDoubleOrNull() ?: return null
        return if (lat in -90.0..90.0 && lon in -180.0..180.0) lat to lon else null
    }

    private fun followRedirects(url: String): String? = runCatching {
        val req = Request.Builder()
            .url(url)
            .header("User-Agent", "Mozilla/5.0")
            .get()
            .build()
        httpClient.newCall(req).execute().use { resp ->
            resp.request.url.toString()
        }
    }.getOrNull()
}

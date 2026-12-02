package com.custom.hyundai.domain

import kotlinx.serialization.Serializable
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.roundToInt

@Serializable
data class TripEntry(
    val date: String,
    val startTime: String? = null,
    val endTime: String? = null,
    val distanceKm: Double,
    val durationMin: Int,
    val idleMin: Int? = null,
    val avgSpeedKmh: Double? = null,
    val maxSpeedKmh: Double? = null,
)

@Serializable
data class MonthlyTripSummary(
    val yearMonth: String,
    val totalDistanceKm: Double,
    val totalDriveMinutes: Int,
    val avgSpeedKmh: Double? = null,
    val maxSpeedKmh: Double? = null,
    val tripCount: Int = 0,
    val dailyTrips: List<TripEntry> = emptyList(),
)

object TripHistoryParser {

    fun parseMonthlyAndDaily(
        yearMonth: String,
        monthlyRoot: JSONObject,
        dailyRoot: JSONObject? = null,
    ): MonthlyTripSummary {
        val mMsg = monthlyRoot.optJSONObject("resMsg") ?: monthlyRoot
        val monthObj = mMsg.optJSONObject("monthTripInfo")
            ?: mMsg.optJSONObject("summary")
            ?: mMsg

        val totalDist = monthObj.optFirstDouble("tripDist", "distance", "totalDist", "totDist") ?: 0.0
        val totalDrvTime = monthObj.optFirstInt("tripDrvTime", "driveTime", "totalDriveTime", "totDrvTime") ?: 0
        val avgSpd = monthObj.optFirstDouble("tripAvgSpeed", "avgSpeed", "averageSpeed")
        val maxSpd = monthObj.optFirstDouble("tripMaxSpeed", "maxSpeed", "topSpeed")

        val entries = mutableListOf<TripEntry>()
        val dayArrays = listOfNotNull(
            dailyRoot?.let { (it.optJSONObject("resMsg") ?: it).optJSONArray("dayTripList") },
            dailyRoot?.let { (it.optJSONObject("resMsg") ?: it).optJSONArray("tripList") },
            dailyRoot?.let { (it.optJSONObject("resMsg") ?: it).optJSONArray("trips") },
            mMsg.optJSONArray("tripDayList"),
            mMsg.optJSONArray("dayTripList"),
            mMsg.optJSONArray("tripList"),
            mMsg.optJSONArray("list"),
        )
        val seenKeys = HashSet<String>()
        for (arr in dayArrays) {
            parseTripArray(arr, fallbackDate = yearMonth, into = entries, seen = seenKeys)
        }

        val computedDist = if (totalDist > 0.0) round1(totalDist) else round1(entries.sumOf { it.distanceKm })
        val computedMin = if (totalDrvTime > 0) totalDrvTime else entries.sumOf { it.durationMin }
        val computedAvg = avgSpd?.let(::round1) ?: entries.mapNotNull { it.avgSpeedKmh }.takeIf { it.isNotEmpty() }?.average()?.let(::round1)
        val computedMax = maxSpd?.let(::round1) ?: entries.mapNotNull { it.maxSpeedKmh }.maxOrNull()?.let(::round1)

        return MonthlyTripSummary(
            yearMonth = yearMonth,
            totalDistanceKm = computedDist,
            totalDriveMinutes = computedMin,
            avgSpeedKmh = computedAvg,
            maxSpeedKmh = computedMax,
            tripCount = entries.size,
            dailyTrips = entries.sortedByDescending { "${it.date} ${it.startTime.orEmpty()}" },
        )
    }

    private fun parseTripArray(
        arr: JSONArray,
        fallbackDate: String,
        into: MutableList<TripEntry>,
        seen: MutableSet<String>,
    ) {
        for (i in 0 until arr.length()) {
            val item = arr.optJSONObject(i) ?: continue
            val rawDate = item.optFirstString("tripDay", "date", "drvDate", "startDate") ?: fallbackDate
            val formattedDate = formatCompactDate(rawDate)
            val startTime = formatCompactTime(item.optFirstString("tripStartTime", "startTime", "strtTime"))
            val endTime = formatCompactTime(item.optFirstString("tripEndTime", "endTime"))
            val dist = item.optFirstDouble("tripDist", "distance", "drvDist") ?: 0.0
            val drvMin = item.optFirstInt("tripDrvTime", "driveTime", "duration", "drvTime") ?: 0
            val idleMin = item.optFirstInt("tripIdleTime", "idleTime")
            val avgSpd = item.optFirstDouble("tripAvgSpeed", "avgSpeed", "averageSpeed")?.let(::round1)
                ?: if (drvMin > 0 && dist > 0.0) round1(dist / (drvMin / 60.0)) else null
            val maxSpd = item.optFirstDouble("tripMaxSpeed", "maxSpeed", "topSpeed")?.let(::round1)

            val dedupKey = "$formattedDate|${startTime.orEmpty()}|${round1(dist)}|$drvMin"
            if (seen.add(dedupKey)) {
                into += TripEntry(
                    date = formattedDate,
                    startTime = startTime,
                    endTime = endTime,
                    distanceKm = round1(dist),
                    durationMin = drvMin,
                    idleMin = idleMin,
                    avgSpeedKmh = avgSpd,
                    maxSpeedKmh = maxSpd,
                )
            }
        }
    }

    private fun formatCompactDate(raw: String): String {
        val digits = raw.filter { it.isDigit() }
        return if (digits.length >= 8) {
            "${digits.substring(0, 4)}-${digits.substring(4, 6)}-${digits.substring(6, 8)}"
        } else {
            raw
        }
    }

    private fun formatCompactTime(raw: String?): String? {
        if (raw.isNullOrBlank()) return null
        val digits = raw.filter { it.isDigit() }
        return when {
            digits.length >= 4 -> "${digits.substring(0, 2)}:${digits.substring(2, 4)}"
            else -> raw
        }
    }

    private fun JSONObject.optFirstDouble(vararg keys: String): Double? {
        for (k in keys) {
            if (has(k) && !isNull(k)) {
                val v = optDouble(k, Double.NaN)
                if (!v.isNaN()) return v
            }
        }
        return null
    }

    private fun JSONObject.optFirstInt(vararg keys: String): Int? {
        for (k in keys) {
            if (has(k) && !isNull(k)) {
                val v = optInt(k, Int.MIN_VALUE)
                if (v != Int.MIN_VALUE) return v
            }
        }
        return null
    }

    private fun JSONObject.optFirstString(vararg keys: String): String? {
        for (k in keys) {
            if (has(k) && !isNull(k)) {
                val s = optString(k).trim()
                if (s.isNotEmpty() && !s.equals("null", ignoreCase = true)) return s
            }
        }
        return null
    }

    private fun round1(v: Double): Double = (v * 10.0).roundToInt() / 10.0
}

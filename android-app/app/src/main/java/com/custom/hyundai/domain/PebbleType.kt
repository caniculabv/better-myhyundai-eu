package com.custom.hyundai.domain

/**
 * Reorderable telemetry "Pebble" cards on the Material 3 OLED dashboard grid.
 */
enum class PebbleType(val key: String, val title: String) {
    FUEL_RANGE("fuel_range", "Fuel & Range"),
    BATTERY_12V("battery_12v", "12V Battery"),
    DOORS_WINDOWS("doors_windows", "Doors & Windows"),
    ODOMETER("odometer", "Odometer"),
    TIRE_PRESSURES("tire_pressures", "Tire Pressures"),
    LOCATION_WEATHER("location_weather", "Location & Weather"),
    ;

    companion object {
        val DEFAULT_ORDER: List<PebbleType> = entries.toList()

        fun fromKey(key: String): PebbleType? = entries.firstOrNull { it.key == key }
    }
}

object PebbleOrderManager {
    fun parseOrder(rawCsv: String?): List<PebbleType> {
        if (rawCsv.isNullOrBlank()) return PebbleType.DEFAULT_ORDER
        val parsed = rawCsv.split(',')
            .mapNotNull { PebbleType.fromKey(it.trim()) }
            .distinct()
            .toMutableList()
        for (defaultType in PebbleType.DEFAULT_ORDER) {
            if (defaultType !in parsed) {
                parsed += defaultType
            }
        }
        return parsed
    }

    fun serializeOrder(order: List<PebbleType>): String =
        order.distinct().joinToString(",") { it.key }
}

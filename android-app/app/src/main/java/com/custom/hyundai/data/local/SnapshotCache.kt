package com.custom.hyundai.data.local

import android.content.Context
import com.custom.hyundai.domain.VehicleSnapshot
import com.custom.hyundai.tiles.TileStateHelper
import com.custom.hyundai.widget.CarStatusWidgetProvider
import com.custom.hyundai.widget.SlimControlWidgetProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.io.FileOutputStream

/**
 * Atomic JSON file cache for instant (<300ms) cold-start dashboard rendering
 * and retaining last known valid tire pressures while the car is parked (255 sentinel).
 */
class SnapshotCache(
    private val cacheFile: File,
    private val onCacheUpdated: ((VehicleSnapshot) -> Unit)? = null,
) {
    private val lock = Any()
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    suspend fun read(): VehicleSnapshot? = withContext(Dispatchers.IO) {
        readSync()
    }

    fun readSync(): VehicleSnapshot? = synchronized(lock) {
        if (!cacheFile.exists()) return null
        return runCatching {
            val raw = cacheFile.readText(Charsets.UTF_8)
            if (raw.isBlank()) null else json.decodeFromString<VehicleSnapshot>(raw)
        }.getOrNull()
    }

    suspend fun write(snapshot: VehicleSnapshot) = withContext(Dispatchers.IO) {
        writeSync(snapshot)
    }

    fun writeSync(snapshot: VehicleSnapshot) {
        synchronized(lock) {
            val effectiveSnapshot = if ((snapshot.powertrain.odometerKm ?: 0.0) <= 0.0) {
                val existingOdo = if (cacheFile.exists()) {
                    runCatching {
                        val raw = cacheFile.readText(Charsets.UTF_8)
                        if (raw.isBlank()) null else json.decodeFromString<VehicleSnapshot>(raw)
                    }.getOrNull()?.powertrain?.odometerKm?.takeIf { it > 0.0 }
                } else {
                    null
                }
                if (existingOdo != null) {
                    snapshot.copy(powertrain = snapshot.powertrain.copy(odometerKm = existingOdo))
                } else {
                    snapshot
                }
            } else {
                snapshot
            }
            val parent = cacheFile.parentFile
            if (parent != null && !parent.exists()) {
                parent.mkdirs()
            }
            val tmpFile = File(parent, "${cacheFile.name}.tmp")
            val encoded = json.encodeToString(effectiveSnapshot)
            try {
                FileOutputStream(tmpFile).use { fos ->
                    fos.write(encoded.toByteArray(Charsets.UTF_8))
                    fos.flush()
                    fos.fd.sync()
                }
                if (!tmpFile.renameTo(cacheFile)) {
                    if (cacheFile.exists()) {
                        cacheFile.delete()
                    }
                    if (!tmpFile.renameTo(cacheFile)) {
                        cacheFile.writeText(encoded, Charsets.UTF_8)
                        tmpFile.delete()
                    }
                }
            } catch (t: Throwable) {
                if (tmpFile.exists()) {
                    tmpFile.delete()
                }
                throw t
            }
        }
        onCacheUpdated?.invoke(snapshot)
    }

    fun clear() = synchronized(lock) {
        if (cacheFile.exists()) {
            cacheFile.delete()
        }
    }

    companion object {
        private const val CACHE_FILE_NAME = "snapshot_cache.json"

        fun create(context: Context): SnapshotCache {
            val appContext = context.applicationContext
            return SnapshotCache(
                cacheFile = File(appContext.filesDir, CACHE_FILE_NAME),
                onCacheUpdated = {
                    runCatching { CarStatusWidgetProvider.updateAllWidgets(appContext) }
                    runCatching { SlimControlWidgetProvider.updateAllWidgets(appContext) }
                    runCatching { TileStateHelper.requestAllTilesSync(appContext) }
                },
            )
        }
    }
}

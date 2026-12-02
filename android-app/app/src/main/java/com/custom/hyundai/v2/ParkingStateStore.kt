package com.custom.hyundai.v2

import com.custom.hyundai.data.auth.KeyValueStore
import com.custom.hyundai.domain.VehicleSnapshot
import java.time.Instant

/**
 * Tracks when the car was last parked (`engineRunning == false`) and persists
 * any active Parking Meter expiry timestamp inside [KeyValueStore].
 */
class ParkingStateStore(private val store: KeyValueStore) {

    fun updateFromSnapshot(snapshot: VehicleSnapshot) {
        val updatedIso = snapshot.lastUpdatedAt ?: return
        val updatedMs = runCatching { Instant.parse(updatedIso).toEpochMilli() }.getOrNull() ?: return
        if (snapshot.powertrain.engineRunning == false) {
            val prevRecordedStatusIso = store.getString(KEY_LAST_PARKED_STATUS_ISO)
            if (prevRecordedStatusIso != updatedIso) {
                store.putString(KEY_LAST_PARKED_STATUS_ISO, updatedIso)
                store.putLong(KEY_PARKED_SINCE_MS, updatedMs)
            }
        } else if (snapshot.powertrain.engineRunning == true) {
            store.putString(KEY_LAST_PARKED_STATUS_ISO, null)
            store.putLong(KEY_PARKED_SINCE_MS, 0L)
        }
    }

    fun getParkedSinceEpochMs(fallbackSnapshot: VehicleSnapshot?): Long? {
        val saved = store.getLong(KEY_PARKED_SINCE_MS, 0L)
        if (saved > 0L) return saved
        val raw = fallbackSnapshot?.location?.updatedAt ?: fallbackSnapshot?.lastUpdatedAt ?: return null
        return runCatching { Instant.parse(raw).toEpochMilli() }.getOrNull()
    }

    fun getMeterExpiryEpochMs(): Long? {
        val ms = store.getLong(KEY_METER_EXPIRY_MS, 0L)
        return ms.takeIf { it > System.currentTimeMillis() } ?: run {
            if (ms > 0L) store.putLong(KEY_METER_EXPIRY_MS, 0L)
            null
        }
    }

    fun setMeterExpiryEpochMs(epochMs: Long?) {
        store.putLong(KEY_METER_EXPIRY_MS, epochMs ?: 0L)
    }

    companion object {
        private const val KEY_LAST_PARKED_STATUS_ISO = "v2_last_parked_status_iso"
        private const val KEY_PARKED_SINCE_MS = "v2_parked_since_epoch_ms"
        private const val KEY_METER_EXPIRY_MS = "v2_parking_meter_expiry_ms"
    }
}

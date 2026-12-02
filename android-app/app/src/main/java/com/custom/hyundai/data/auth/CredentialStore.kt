package com.custom.hyundai.data.auth

import android.content.Context
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import com.custom.hyundai.domain.EuBackendMode
import com.custom.hyundai.domain.PebbleOrderManager
import com.custom.hyundai.domain.PebbleType
import java.io.File
import java.security.KeyStore
import kotlin.math.roundToInt

data class StoredTokens(
    val accessToken: String?,
    val refreshToken: String?,
    val tokenExpiryEpochMs: Long,
    val authFlow: AuthFlow,
    val cciAccessToken: String? = null,
    val exchangeableToken: String? = null,
    val exchangeableRefreshToken: String? = null,
    val nonCcsToken: String? = null,
    val nonCcsRefreshToken: String? = null,
    val idToken: String? = null,
)

enum class AuthFlow(val wireValue: String) {
    ONEAPP_CCI("ONEAPP_CCI"),
    LEGACY_OAUTH("LEGACY_OAUTH");

    companion object {
        fun fromWire(raw: String?): AuthFlow =
            entries.firstOrNull { it.wireValue == raw } ?: ONEAPP_CCI
    }
}

/**
 * Encrypted local credential and token store backed by Android Keystore
 * (`MasterKey.KeyScheme.AES256_GCM`, `AES256_SIV` keys, `AES256_GCM` values).
 */
class CredentialStore(
    internal val store: KeyValueStore,
) {

    fun getBackendMode(): EuBackendMode =
        EuBackendMode.fromWire(store.getString(KEY_BACKEND_MODE))

    fun setBackendMode(mode: EuBackendMode) {
        store.putString(KEY_BACKEND_MODE, mode.wireValue)
    }

    fun getAccountEmail(): String? = store.getString(KEY_ACCOUNT_EMAIL)

    fun setAccountEmail(email: String?) {
        store.putString(KEY_ACCOUNT_EMAIL, email?.trim()?.ifEmpty { null })
    }

    fun getPin(): String? = store.getString(KEY_BLUELINK_PIN)

    fun setPin(pin: String?) {
        store.putString(KEY_BLUELINK_PIN, pin?.trim()?.ifEmpty { null })
    }

    fun getDeviceId(): String? = store.getString(KEY_CCSP_DEVICE_ID)

    fun setDeviceId(deviceId: String?) {
        store.putString(KEY_CCSP_DEVICE_ID, deviceId)
    }

    fun getVehicleId(): String? = store.getString(KEY_VEHICLE_ID)

    fun setVehicleId(vehicleId: String?) {
        store.putString(KEY_VEHICLE_ID, vehicleId)
    }

    fun getCcuCcs2Support(): Int = store.getInt(KEY_CCU_CCS2_SUPPORT, 0)

    fun setCcuCcs2Support(support: Int) {
        store.putInt(KEY_CCU_CCS2_SUPPORT, support)
    }

    fun getStampSeed(): String? = store.getString(KEY_STAMP_SEED)

    fun setStampSeed(seedBase64: String?) {
        store.putString(KEY_STAMP_SEED, seedBase64?.trim()?.ifEmpty { null })
    }

    fun isBiometricRequiredForLock(): Boolean = store.getBoolean(KEY_REQUIRE_BIOMETRIC_LOCK, false)

    fun setBiometricRequiredForLock(required: Boolean) {
        store.putBoolean(KEY_REQUIRE_BIOMETRIC_LOCK, required)
    }

    fun isBiometricRequiredForUnlock(): Boolean = store.getBoolean(KEY_REQUIRE_BIOMETRIC_UNLOCK, true)

    fun setBiometricRequiredForUnlock(required: Boolean) {
        store.putBoolean(KEY_REQUIRE_BIOMETRIC_UNLOCK, required)
    }

    fun isForceLegacySpa(): Boolean = store.getBoolean(KEY_FORCE_LEGACY_SPA, false)

    fun setForceLegacySpa(force: Boolean) {
        store.putBoolean(KEY_FORCE_LEGACY_SPA, force)
    }

    fun getLastUnlockedAlertTimestamp(): String? = store.getString(KEY_WATCHDOG_LAST_UNLOCKED_AT)

    fun setLastUnlockedAlertTimestamp(timestamp: String?) {
        store.putString(KEY_WATCHDOG_LAST_UNLOCKED_AT, timestamp)
    }

    fun isLowBatteryAlertActive(): Boolean = store.getBoolean(KEY_WATCHDOG_LOW_12V_ACTIVE, false)

    fun setLowBatteryAlertActive(active: Boolean) {
        store.putBoolean(KEY_WATCHDOG_LOW_12V_ACTIVE, active)
    }

    fun getClimateTargetTempC(): Float {
        val raw = store.getString(KEY_CLIMATE_TARGET_TEMP_C)?.toFloatOrNull()
            ?: DEFAULT_CLIMATE_TARGET_TEMP_C
        return ((raw.coerceIn(17.0f, 27.0f) * 2f).roundToInt() / 2f)
    }

    fun setClimateTargetTempC(tempC: Float) {
        val normalized = ((tempC.coerceIn(17.0f, 27.0f) * 2f).roundToInt() / 2f)
        store.putString(KEY_CLIMATE_TARGET_TEMP_C, normalized.toString())
    }

    fun isClimateFrontDefrostEnabled(): Boolean =
        store.getBoolean(KEY_CLIMATE_FRONT_DEFROST, true)

    fun setClimateFrontDefrostEnabled(enabled: Boolean) {
        store.putBoolean(KEY_CLIMATE_FRONT_DEFROST, enabled)
    }

    fun isClimateMirrorHeatingEnabled(): Boolean =
        store.getBoolean(KEY_CLIMATE_MIRROR_HEATING, true)

    fun setClimateMirrorHeatingEnabled(enabled: Boolean) {
        store.putBoolean(KEY_CLIMATE_MIRROR_HEATING, enabled)
    }

    fun isBiometricRequiredForClimate(): Boolean =
        store.getBoolean(KEY_REQUIRE_BIOMETRIC_CLIMATE, true)

    fun setBiometricRequiredForClimate(required: Boolean) {
        store.putBoolean(KEY_REQUIRE_BIOMETRIC_CLIMATE, required)
    }

    fun isClimateControlsVisible(): Boolean =
        store.getBoolean(KEY_SHOW_CLIMATE_CONTROLS, false)

    fun setClimateControlsVisible(show: Boolean) {
        store.putBoolean(KEY_SHOW_CLIMATE_CONTROLS, show)
    }

    fun getPebbleOrder(): List<PebbleType> =
        PebbleOrderManager.parseOrder(store.getString(KEY_PEBBLE_ORDER))

    fun setPebbleOrder(order: List<PebbleType>) {
        store.putString(KEY_PEBBLE_ORDER, PebbleOrderManager.serializeOrder(order))
    }

    fun isAutoLockEnabled(): Boolean =
        store.getBoolean(KEY_AUTOLOCK_ENABLED, false)

    fun setAutoLockEnabled(enabled: Boolean) {
        store.putBoolean(KEY_AUTOLOCK_ENABLED, enabled)
    }

    fun getAutoLockBtAddress(): String? = store.getString(KEY_AUTOLOCK_BT_ADDRESS)

    fun setAutoLockBtAddress(address: String?) {
        store.putString(KEY_AUTOLOCK_BT_ADDRESS, address?.trim()?.ifEmpty { null })
    }

    fun getAutoLockBtName(): String? = store.getString(KEY_AUTOLOCK_BT_NAME)

    fun setAutoLockBtName(name: String?) {
        store.putString(KEY_AUTOLOCK_BT_NAME, name?.trim()?.ifEmpty { null })
    }

    fun getAutoLockDelaySeconds(): Int {
        val raw = store.getInt(KEY_AUTOLOCK_DELAY_SECONDS, DEFAULT_AUTOLOCK_DELAY_SECONDS)
        return if (raw in setOf(15, 30, 60)) raw else DEFAULT_AUTOLOCK_DELAY_SECONDS
    }

    fun setAutoLockDelaySeconds(seconds: Int) {
        val clamped = when (seconds) {
            15, 30, 60 -> seconds
            else -> DEFAULT_AUTOLOCK_DELAY_SECONDS
        }
        store.putInt(KEY_AUTOLOCK_DELAY_SECONDS, clamped)
    }

    fun isCarBluetoothConnected(): Boolean =
        store.getBoolean(KEY_AUTOLOCK_BT_CONNECTED, false)

    fun setCarBluetoothConnected(connected: Boolean) {
        store.putBoolean(KEY_AUTOLOCK_BT_CONNECTED, connected)
    }

    fun isAdvancedSettingsMode(): Boolean =
        store.getBoolean(KEY_ADVANCED_SETTINGS_MODE, false)

    fun setAdvancedSettingsMode(advanced: Boolean) {
        store.putBoolean(KEY_ADVANCED_SETTINGS_MODE, advanced)
    }

    fun getVehicleNickname(): String? = store.getString(KEY_VEHICLE_NICKNAME)

    fun setVehicleNickname(nickname: String?) {
        store.putString(KEY_VEHICLE_NICKNAME, nickname)
    }

    fun getCcncFirmwareVersion(): String? = store.getString(KEY_CCNC_FIRMWARE_VERSION)

    fun setCcncFirmwareVersion(version: String?) {
        store.putString(KEY_CCNC_FIRMWARE_VERSION, version?.trim()?.ifEmpty { null })
    }

    fun getCcncMapVersion(): String? = store.getString(KEY_CCNC_MAP_VERSION)

    fun setCcncMapVersion(version: String?) {
        store.putString(KEY_CCNC_MAP_VERSION, version?.trim()?.ifEmpty { null })
    }

    fun isCcncOtaAvailable(): Boolean = store.getBoolean(KEY_CCNC_OTA_AVAILABLE, false)

    fun setCcncOtaAvailable(available: Boolean) {
        store.putBoolean(KEY_CCNC_OTA_AVAILABLE, available)
    }

    fun getDriver1Name(): String = store.getString(KEY_DRIVER_1_NAME)?.takeIf { it.isNotBlank() } ?: "Driver 1"

    fun setDriver1Name(name: String?) {
        store.putString(KEY_DRIVER_1_NAME, name?.trim()?.ifEmpty { null })
    }

    fun getDriver2Name(): String = store.getString(KEY_DRIVER_2_NAME)?.takeIf { it.isNotBlank() } ?: "Driver 2"

    fun setDriver2Name(name: String?) {
        store.putString(KEY_DRIVER_2_NAME, name?.trim()?.ifEmpty { null })
    }

    fun isValetAlertEnabled(): Boolean = store.getBoolean(KEY_VALET_ALERT_ENABLED, true)

    fun setValetAlertEnabled(enabled: Boolean) {
        store.putBoolean(KEY_VALET_ALERT_ENABLED, enabled)
    }

    fun getValetGeofenceRadiusMeters(): Int {
        val raw = store.getInt(KEY_VALET_GEOFENCE_METERS, 0)
        return if (raw in setOf(0, 500, 2000, 10000)) raw else 0
    }

    fun setValetGeofenceRadiusMeters(meters: Int) {
        val clamped = if (meters in setOf(0, 500, 2000, 10000)) meters else 0
        store.putInt(KEY_VALET_GEOFENCE_METERS, clamped)
    }

    fun getValetMaxSpeedKmh(): Int {
        val raw = store.getInt(KEY_VALET_MAX_SPEED_KMH, 0)
        return if (raw in setOf(0, 90, 130)) raw else 0
    }

    fun setValetMaxSpeedKmh(speedKmh: Int) {
        val clamped = if (speedKmh in setOf(0, 90, 130)) speedKmh else 0
        store.putInt(KEY_VALET_MAX_SPEED_KMH, clamped)
    }

    fun getValetAnchorLat(): Double? = store.getString(KEY_VALET_ANCHOR_LAT)?.toDoubleOrNull()

    fun getValetAnchorLon(): Double? = store.getString(KEY_VALET_ANCHOR_LON)?.toDoubleOrNull()

    fun setValetAnchor(lat: Double?, lon: Double?) {
        store.putString(KEY_VALET_ANCHOR_LAT, lat?.toString())
        store.putString(KEY_VALET_ANCHOR_LON, lon?.toString())
    }

    fun getLastValetAlertSignature(): String? = store.getString(KEY_VALET_LAST_ALERT_SIG)

    fun setLastValetAlertSignature(sig: String?) {
        store.putString(KEY_VALET_LAST_ALERT_SIG, sig)
    }

    fun getTokens(): StoredTokens = StoredTokens(
        accessToken = store.getString(KEY_ACCESS_TOKEN),
        refreshToken = store.getString(KEY_REFRESH_TOKEN),
        tokenExpiryEpochMs = store.getLong(KEY_TOKEN_EXPIRY_EPOCH_MS, 0L),
        authFlow = AuthFlow.fromWire(store.getString(KEY_AUTH_FLOW)),
        cciAccessToken = store.getString(KEY_CCI_ACCESS_TOKEN),
        exchangeableToken = store.getString(KEY_EXCHANGEABLE_TOKEN),
        exchangeableRefreshToken = store.getString(KEY_EXCHANGEABLE_REFRESH_TOKEN),
        nonCcsToken = store.getString(KEY_NON_CCS_TOKEN),
        nonCcsRefreshToken = store.getString(KEY_NON_CCS_REFRESH_TOKEN),
        idToken = store.getString(KEY_ID_TOKEN),
    )

    fun saveTokensAtomically(tokens: StoredTokens) {
        store.editAtomic {
            putString(KEY_ACCESS_TOKEN, tokens.accessToken)
            putString(KEY_REFRESH_TOKEN, tokens.refreshToken)
            putLong(KEY_TOKEN_EXPIRY_EPOCH_MS, tokens.tokenExpiryEpochMs)
            putString(KEY_AUTH_FLOW, tokens.authFlow.wireValue)
            putString(KEY_CCI_ACCESS_TOKEN, tokens.cciAccessToken)
            putString(KEY_EXCHANGEABLE_TOKEN, tokens.exchangeableToken)
            putString(KEY_EXCHANGEABLE_REFRESH_TOKEN, tokens.exchangeableRefreshToken)
            putString(KEY_NON_CCS_TOKEN, tokens.nonCcsToken)
            putString(KEY_NON_CCS_REFRESH_TOKEN, tokens.nonCcsRefreshToken)
            putString(KEY_ID_TOKEN, tokens.idToken)
        }
    }

    fun hasValidSession(): Boolean {
        val tokens = getTokens()
        return !tokens.accessToken.isNullOrBlank() && !tokens.refreshToken.isNullOrBlank()
    }

    fun hasRefreshToken(): Boolean = !getTokens().refreshToken.isNullOrBlank()

    fun clearSession() {
        store.editAtomic {
            remove(KEY_ACCESS_TOKEN)
            remove(KEY_REFRESH_TOKEN)
            remove(KEY_TOKEN_EXPIRY_EPOCH_MS)
            remove(KEY_AUTH_FLOW)
            remove(KEY_CCI_ACCESS_TOKEN)
            remove(KEY_EXCHANGEABLE_TOKEN)
            remove(KEY_EXCHANGEABLE_REFRESH_TOKEN)
            remove(KEY_NON_CCS_TOKEN)
            remove(KEY_NON_CCS_REFRESH_TOKEN)
            remove(KEY_ID_TOKEN)
            remove(KEY_CCSP_DEVICE_ID)
            remove(KEY_VEHICLE_ID)
            remove(KEY_VEHICLE_NICKNAME)
            remove(KEY_CCU_CCS2_SUPPORT)
            remove(KEY_FORCE_LEGACY_SPA)
            remove("force_legacy_spa")
            remove(KEY_WATCHDOG_LAST_UNLOCKED_AT)
            remove(KEY_WATCHDOG_LOW_12V_ACTIVE)
        }
    }

    fun clearAll() {
        store.clear()
    }

    companion object {
        private const val PREFS_FILE_NAME = "better_hyundai_secure_prefs"

        private const val KEY_BACKEND_MODE = "auth_mode"
        private const val KEY_ACCOUNT_EMAIL = "account_email"
        private const val KEY_ACCESS_TOKEN = "access_token"
        private const val KEY_REFRESH_TOKEN = "refresh_token"
        private const val KEY_TOKEN_EXPIRY_EPOCH_MS = "token_expiry_epoch"
        private const val KEY_AUTH_FLOW = "auth_flow"
        private const val KEY_CCI_ACCESS_TOKEN = "cci_access_token"
        private const val KEY_EXCHANGEABLE_TOKEN = "exchangeable_token"
        private const val KEY_EXCHANGEABLE_REFRESH_TOKEN = "exchangeable_refresh_token"
        private const val KEY_NON_CCS_TOKEN = "non_ccs_token"
        private const val KEY_NON_CCS_REFRESH_TOKEN = "non_ccs_refresh_token"
        private const val KEY_ID_TOKEN = "id_token"
        private const val KEY_CCSP_DEVICE_ID = "ccsp_device_id"
        private const val KEY_VEHICLE_ID = "vehicle_id"
        private const val KEY_VEHICLE_NICKNAME = "vehicle_nickname"
        private const val KEY_CCU_CCS2_SUPPORT = "vehicle_ccs2_support"
        private const val KEY_BLUELINK_PIN = "bluelink_pin"
        private const val KEY_STAMP_SEED = "stamp_seed"
        private const val KEY_REQUIRE_BIOMETRIC_LOCK = "require_biometric_lock"
        private const val KEY_REQUIRE_BIOMETRIC_UNLOCK = "require_biometric_unlock"
        private const val KEY_FORCE_LEGACY_SPA = "force_legacy_spa_ccs2_v1"
        private const val KEY_WATCHDOG_LAST_UNLOCKED_AT = "watchdog_last_unlocked_at"
        private const val KEY_WATCHDOG_LOW_12V_ACTIVE = "watchdog_low_12v_active"
        private const val KEY_CLIMATE_TARGET_TEMP_C = "climate_target_temp_c"
        private const val KEY_CLIMATE_FRONT_DEFROST = "climate_front_defrost"
        private const val KEY_CLIMATE_MIRROR_HEATING = "climate_mirror_heating"
        private const val KEY_REQUIRE_BIOMETRIC_CLIMATE = "require_biometric_climate"
        private const val KEY_SHOW_CLIMATE_CONTROLS = "show_climate_controls"
        private const val KEY_PEBBLE_ORDER = "pebble_order"
        private const val KEY_AUTOLOCK_ENABLED = "autolock_enabled"
        private const val KEY_AUTOLOCK_BT_ADDRESS = "autolock_bt_address"
        private const val KEY_AUTOLOCK_BT_NAME = "autolock_bt_name"
        private const val KEY_AUTOLOCK_DELAY_SECONDS = "autolock_delay_seconds"
        private const val KEY_AUTOLOCK_BT_CONNECTED = "autolock_bt_connected"
        private const val KEY_ADVANCED_SETTINGS_MODE = "advanced_settings_mode"
        private const val KEY_CCNC_FIRMWARE_VERSION = "ccnc_firmware_version"
        private const val KEY_CCNC_MAP_VERSION = "ccnc_map_version"
        private const val KEY_CCNC_OTA_AVAILABLE = "ccnc_ota_available"
        private const val KEY_DRIVER_1_NAME = "driver_1_name"
        private const val KEY_DRIVER_2_NAME = "driver_2_name"
        private const val KEY_VALET_ALERT_ENABLED = "valet_alert_enabled"
        private const val KEY_VALET_GEOFENCE_METERS = "valet_geofence_meters"
        private const val KEY_VALET_MAX_SPEED_KMH = "valet_max_speed_kmh"
        private const val KEY_VALET_ANCHOR_LAT = "valet_anchor_lat"
        private const val KEY_VALET_ANCHOR_LON = "valet_anchor_lon"
        private const val KEY_VALET_LAST_ALERT_SIG = "valet_last_alert_sig"
        const val DEFAULT_CLIMATE_TARGET_TEMP_C = 22.0f
        const val DEFAULT_AUTOLOCK_DELAY_SECONDS = 30

        fun create(context: Context): CredentialStore {
            val appContext = context.applicationContext
            val prefs = try {
                createEncryptedPrefs(appContext)
            } catch (_: Exception) {
                // Recover from corrupted Android Keystore / AEADBadTagException (e.g. after backup restore)
                deleteCorruptedStore(appContext)
                createEncryptedPrefs(appContext)
            }
            return CredentialStore(SharedPreferencesKeyValueStore(prefs))
        }

        private fun createEncryptedPrefs(appContext: Context) = EncryptedSharedPreferences.create(
            appContext,
            PREFS_FILE_NAME,
            MasterKey.Builder(appContext)
                .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
                .build(),
            EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
            EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM,
        )

        private fun deleteCorruptedStore(appContext: Context) {
            runCatching { appContext.deleteSharedPreferences(PREFS_FILE_NAME) }
            runCatching {
                val prefsFile = File(appContext.applicationInfo.dataDir, "shared_prefs/$PREFS_FILE_NAME.xml")
                if (prefsFile.exists()) {
                    prefsFile.delete()
                }
            }
            runCatching {
                val keyStore = KeyStore.getInstance("AndroidKeyStore")
                keyStore.load(null)
                if (keyStore.containsAlias(MasterKey.DEFAULT_MASTER_KEY_ALIAS)) {
                    keyStore.deleteEntry(MasterKey.DEFAULT_MASTER_KEY_ALIAS)
                }
            }
        }
    }
}

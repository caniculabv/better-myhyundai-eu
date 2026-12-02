package com.custom.hyundai.ui

import android.Manifest
import android.annotation.SuppressLint
import android.app.AlarmManager
import android.app.PendingIntent
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Color
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.location.Geocoder
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.net.Uri
import android.os.Bundle
import android.view.View
import android.widget.EditText
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.core.view.updatePadding
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.custom.hyundai.BetterHyundaiApp
import com.custom.hyundai.data.auth.SharedPreferencesKeyValueStore
import com.custom.hyundai.databinding.ActivityParkingAssistantBinding
import com.custom.hyundai.v2.ParkingMeterReceiver
import com.custom.hyundai.v2.ParkingStateStore
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.roundToInt

/**
 * Smart Parking Assistant featuring automatic Geocoder street address resolution,
 * automatic "Parked since..." timer, Parking Meter expiry alarm, and live walk-back
 * compass arrow + distance counter.
 */
class ParkingAssistantActivity : AppCompatActivity(), SensorEventListener {

    private lateinit var binding: ActivityParkingAssistantBinding
    private val app by lazy { application as BetterHyundaiApp }
    private val parkingStore by lazy {
        ParkingStateStore(
            SharedPreferencesKeyValueStore(getSharedPreferences("v2_parking_prefs", Context.MODE_PRIVATE))
        )
    }

    private val sensorManager by lazy { getSystemService(SensorManager::class.java) }
    private val locationManager by lazy { getSystemService(LocationManager::class.java) }

    private var carLat: Double? = null
    private var carLon: Double? = null
    private var phoneLocation: Location? = null
    private var phoneAzimuthDeg: Float = 0f

    private val locationPermLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        val granted = results[Manifest.permission.ACCESS_FINE_LOCATION] == true ||
            results[Manifest.permission.ACCESS_COARSE_LOCATION] == true
        if (granted) {
            startLocationUpdates()
        } else {
            Toast.makeText(this, "Location permission needed for walk-back distance.", Toast.LENGTH_SHORT).show()
        }
    }

    private val gpsListener = LocationListener { loc ->
        phoneLocation = loc
        updateCompassUi()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        window.statusBarColor = Color.TRANSPARENT
        window.navigationBarColor = Color.TRANSPARENT
        val isNight = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES
        WindowInsetsControllerCompat(window, window.decorView).apply {
            isAppearanceLightStatusBars = !isNight
            isAppearanceLightNavigationBars = !isNight
        }
        super.onCreate(savedInstanceState)
        binding = ActivityParkingAssistantBinding.inflate(layoutInflater)
        setContentView(binding.root)

        val dp8 = (8 * resources.displayMetrics.density).roundToInt()
        val dp14 = (14 * resources.displayMetrics.density).roundToInt()
        val dp18 = (18 * resources.displayMetrics.density).roundToInt()
        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { _, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            binding.parkingRootContent.updatePadding(
                left = bars.left + dp18,
                top = bars.top + dp8,
                right = bars.right + dp18,
                bottom = bars.bottom + dp14,
            )
            insets
        }

        binding.btnBack.setOnClickListener { finish() }
        binding.btnOpenGoogleMaps.setOnClickListener { openGoogleMaps() }
        binding.btnEnableCompassGps.setOnClickListener {
            locationPermLauncher.launch(
                arrayOf(
                    Manifest.permission.ACCESS_FINE_LOCATION,
                    Manifest.permission.ACCESS_COARSE_LOCATION,
                )
            )
        }
        binding.btnMeter1h.setOnClickListener { scheduleMeterAlarm(60) }
        binding.btnMeter2h.setOnClickListener { scheduleMeterAlarm(120) }
        binding.btnMeterCustom.setOnClickListener { promptCustomMeterMinutes() }
        binding.btnMeterClear.setOnClickListener { clearMeterAlarm() }

        loadParkedData()
        startTimers()
    }

    override fun onResume() {
        super.onResume()
        val rotSensor = sensorManager?.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR)
        if (rotSensor != null) {
            sensorManager?.registerListener(this, rotSensor, SensorManager.SENSOR_DELAY_UI)
        }
        if (hasLocationPermission()) {
            startLocationUpdates()
        } else {
            binding.btnEnableCompassGps.visibility = View.VISIBLE
        }
    }

    override fun onPause() {
        super.onPause()
        sensorManager?.unregisterListener(this)
        runCatching { locationManager?.removeUpdates(gpsListener) }
    }

    override fun onSensorChanged(event: SensorEvent) {
        if (event.sensor.type == Sensor.TYPE_ROTATION_VECTOR) {
            val rotMatrix = FloatArray(9)
            val orientation = FloatArray(3)
            SensorManager.getRotationMatrixFromVector(rotMatrix, event.values)
            SensorManager.getOrientation(rotMatrix, orientation)
            phoneAzimuthDeg = Math.toDegrees(orientation[0].toDouble()).toFloat()
            updateCompassUi()
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit

    private fun loadParkedData() {
        val snap = app.snapshotCache.readSync()
        if (snap != null) {
            parkingStore.updateFromSnapshot(snap)
            carLat = snap.location.latitude
            carLon = snap.location.longitude
        }

        val lat = carLat
        val lon = carLon
        if (lat != null && lon != null) {
            binding.tvParkingCoords.text = String.format(Locale.US, "%.5f, %.5f", lat, lon)
            binding.btnOpenGoogleMaps.isEnabled = true
            resolveAddress(lat, lon)
        } else {
            binding.tvParkingAddress.text = "No parked GPS location yet"
            binding.tvParkingCoords.text = "--"
            binding.btnOpenGoogleMaps.isEnabled = false
        }
        updateParkedSinceText()
        updateMeterText()
    }

    @Suppress("DEPRECATION")
    private fun resolveAddress(lat: Double, lon: Double) {
        if (!Geocoder.isPresent()) {
            binding.tvParkingAddress.text = "Parked location"
            return
        }
        lifecycleScope.launch {
            val resolved = withContext(Dispatchers.IO) {
                runCatching {
                    val addr = Geocoder(this@ParkingAssistantActivity, Locale.getDefault())
                        .getFromLocation(lat, lon, 1)
                        ?.firstOrNull()
                    addr?.getAddressLine(0)
                }.getOrNull()
            }
            binding.tvParkingAddress.text = resolved ?: "Parked location"
        }
    }

    private fun startTimers() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                while (isActive) {
                    updateParkedSinceText()
                    updateMeterText()
                    delay(1_000L)
                }
            }
        }
    }

    private fun updateParkedSinceText() {
        val snap = app.snapshotCache.readSync()
        val parkedMs = parkingStore.getParkedSinceEpochMs(snap)
        if (parkedMs == null) {
            binding.tvParkedSince.text = "Parked time unavailable"
            return
        }
        val elapsedMin = ((System.currentTimeMillis() - parkedMs) / 60_000L).coerceAtLeast(0L)
        val clockStr = Instant.ofEpochMilli(parkedMs)
            .atZone(ZoneId.systemDefault())
            .format(DateTimeFormatter.ofPattern("HH:mm", Locale.getDefault()))
        val hrs = elapsedMin / 60
        val mins = elapsedMin % 60
        val dur = if (hrs > 0) "${hrs}h ${mins}m ago" else "${mins}m ago"
        binding.tvParkedSince.text = "Parked since $clockStr ($dur)"
    }

    private fun updateMeterText() {
        val expiryMs = parkingStore.getMeterExpiryEpochMs()
        if (expiryMs == null) {
            binding.tvMeterCountdown.text = "No active parking timer"
            return
        }
        val remSec = ((expiryMs - System.currentTimeMillis()) / 1000L).coerceAtLeast(0L)
        val h = remSec / 3600
        val m = (remSec % 3600) / 60
        val s = remSec % 60
        binding.tvMeterCountdown.text = String.format(Locale.US, "Meter expires in %02d:%02d:%02d", h, m, s)
    }

    private fun scheduleMeterAlarm(minutes: Int) {
        val expiryMs = System.currentTimeMillis() + minutes * 60_000L
        parkingStore.setMeterExpiryEpochMs(expiryMs)
        val alarmMgr = getSystemService(AlarmManager::class.java)
        val pi = meterPendingIntent("Your ${minutes}m parking timer has expired.")
        alarmMgr?.set(AlarmManager.RTC_WAKEUP, expiryMs, pi)
        updateMeterText()
        Toast.makeText(this, "Parking timer set for $minutes min", Toast.LENGTH_SHORT).show()
    }

    private fun promptCustomMeterMinutes() {
        val input = EditText(this).apply {
            hint = "Minutes (e.g. 90)"
            inputType = android.text.InputType.TYPE_CLASS_NUMBER
        }
        MaterialAlertDialogBuilder(this)
            .setTitle("Custom Parking Timer")
            .setView(input)
            .setPositiveButton("Start") { _, _ ->
                val mins = input.text?.toString()?.toIntOrNull()?.coerceIn(1, 1440)
                if (mins != null) {
                    scheduleMeterAlarm(mins)
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun clearMeterAlarm() {
        parkingStore.setMeterExpiryEpochMs(null)
        getSystemService(AlarmManager::class.java)?.cancel(meterPendingIntent(""))
        updateMeterText()
    }

    private fun meterPendingIntent(note: String): PendingIntent {
        val intent = Intent(this, ParkingMeterReceiver::class.java).apply {
            putExtra(ParkingMeterReceiver.EXTRA_NOTE, note)
        }
        return PendingIntent.getBroadcast(
            this,
            5102,
            intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
    }

    private fun hasLocationPermission(): Boolean =
        ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED ||
            ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_COARSE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED

    @SuppressLint("MissingPermission")
    private fun startLocationUpdates() {
        binding.btnEnableCompassGps.visibility = View.GONE
        val lm = locationManager ?: return
        val last = lm.getLastKnownLocation(LocationManager.GPS_PROVIDER)
            ?: lm.getLastKnownLocation(LocationManager.NETWORK_PROVIDER)
        if (last != null) {
            phoneLocation = last
            updateCompassUi()
        }
        runCatching {
            if (lm.isProviderEnabled(LocationManager.GPS_PROVIDER)) {
                lm.requestLocationUpdates(LocationManager.GPS_PROVIDER, 2_000L, 1f, gpsListener)
            }
            if (lm.isProviderEnabled(LocationManager.NETWORK_PROVIDER)) {
                lm.requestLocationUpdates(LocationManager.NETWORK_PROVIDER, 4_000L, 5f, gpsListener)
            }
        }
    }

    private fun updateCompassUi() {
        val lat = carLat
        val lon = carLon
        val phoneLoc = phoneLocation
        if (lat == null || lon == null || phoneLoc == null) {
            binding.tvCompassDistance.text = if (lat == null) "No car GPS" else "Waiting for phone GPS"
            return
        }
        val carLoc = Location("tucson").apply {
            latitude = lat
            longitude = lon
        }
        val distMeters = phoneLoc.distanceTo(carLoc).roundToInt()
        val bearingToCar = (phoneLoc.bearingTo(carLoc) + 360f) % 360f
        val cardinal = bearingToCardinal(bearingToCar)
        binding.tvCompassDistance.text = if (distMeters >= 1000) {
            String.format(Locale.US, "%.2f km • %s", distMeters / 1000f, cardinal)
        } else {
            "$distMeters m • $cardinal"
        }
        val arrowAngle = ((bearingToCar - phoneAzimuthDeg) + 360f) % 360f
        binding.ivCompassArrow.rotation = arrowAngle
    }

    private fun bearingToCardinal(deg: Float): String {
        val dirs = arrayOf("N", "NNE", "NE", "ENE", "E", "ESE", "SE", "SSE", "S", "SSW", "SW", "WSW", "W", "WNW", "NW", "NNW")
        val idx = (((deg + 11.25f) % 360f) / 22.5f).toInt().coerceIn(0, 15)
        return dirs[idx]
    }

    private fun openGoogleMaps() {
        val lat = carLat ?: return
        val lon = carLon ?: return
        val geoUri = Uri.parse("geo:$lat,$lon?q=$lat,$lon(Hyundai+Tucson)")
        val gm = Intent(Intent.ACTION_VIEW, geoUri).apply { setPackage("com.google.android.apps.maps") }
        try {
            startActivity(gm)
        } catch (_: ActivityNotFoundException) {
            runCatching { startActivity(Intent(Intent.ACTION_VIEW, geoUri)) }
        }
    }
}

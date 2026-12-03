package com.custom.hyundai.ui

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.bluetooth.BluetoothManager
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Outline
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.view.View
import android.view.ViewOutlineProvider
import android.widget.ImageView
import android.widget.Toast
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.core.view.updatePadding
import kotlin.math.roundToInt
import androidx.lifecycle.lifecycleScope
import com.custom.hyundai.BetterHyundaiApp
import com.custom.hyundai.R
import com.custom.hyundai.databinding.ActivitySettingsBinding
import com.custom.hyundai.domain.ConsentRequiredException
import com.custom.hyundai.domain.EuBackendMode
import com.custom.hyundai.domain.RedactingDiagnosticsExporter
import com.custom.hyundai.domain.WafOrCaptchaRequiredException
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.launch
import java.io.FileOutputStream
import java.util.Locale

/**
 * Configures Hyundai EU authentication, encrypted PIN/biometric preferences,
 * vehicle hero photo, Bluetooth walk-away AutoLock, Simple/Advanced mode,
 * and redacted diagnostics export.
 */
class SettingsActivity : AppCompatActivity() {

    private lateinit var binding: ActivitySettingsBinding
    private val app by lazy { application as BetterHyundaiApp }
    private var authChanged = false
    private var pendingDriverSlotForPhoto = 1

    private val photoPickerLauncher = registerForActivityResult(
        ActivityResultContracts.PickVisualMedia()
    ) { uri ->
        if (uri != null) {
            saveHeroPhotoFromUri(uri)
        }
    }

    private val driverAvatarLauncher = registerForActivityResult(
        ActivityResultContracts.PickVisualMedia()
    ) { uri ->
        if (uri != null) {
            saveDriverAvatarFromUri(pendingDriverSlotForPhoto, uri)
        }
    }

    private val btPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            showPairedBluetoothDialog()
        } else {
            Toast.makeText(
                this,
                "Bluetooth permission needed to list paired car devices.",
                Toast.LENGTH_SHORT,
            ).show()
        }
    }

    private val webViewAuthLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            val code = result.data?.getStringExtra(OAuthWebViewActivity.EXTRA_AUTH_CODE)
            val isLegacy = result.data?.getBooleanExtra(
                OAuthWebViewActivity.EXTRA_IS_LEGACY_OAUTH,
                false,
            ) ?: false
            if (!code.isNullOrBlank()) {
                completeWebViewSignIn(code, isLegacy)
            }
        } else {
            val err = result.data?.getStringExtra(OAuthWebViewActivity.EXTRA_ERROR)
            if (!err.isNullOrBlank()) {
                setAuthStatus("Browser sign-in error: $err")
            }
        }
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
        binding = ActivitySettingsBinding.inflate(layoutInflater)
        setContentView(binding.root)

        val dp8 = (8 * resources.displayMetrics.density).roundToInt()
        val dp16 = (16 * resources.displayMetrics.density).roundToInt()
        val dp18 = (18 * resources.displayMetrics.density).roundToInt()
        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { _, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            binding.settingsRootContent.updatePadding(
                left = bars.left + dp16,
                top = bars.top + dp8,
                right = bars.right + dp16,
                bottom = bars.bottom + dp18,
            )
            insets
        }

        binding.btnSettingsBack.setOnClickListener { finish() }

        loadSavedSettings()
        bindListeners()
    }

    private fun loadSavedSettings() {
        val creds = app.credentialStore
        binding.etEmail.setText(creds.getAccountEmail().orEmpty())
        binding.etStampSeed.setText(creds.getStampSeed().orEmpty())
        binding.switchBiometricLock.isChecked = creds.isBiometricRequiredForLock()
        binding.switchBiometricUnlock.isChecked = creds.isBiometricRequiredForUnlock()
        binding.switchBiometricClimate.isChecked = creds.isBiometricRequiredForClimate()
        binding.switchForceLegacySpa.isChecked = creds.isForceLegacySpa()
        binding.switchShowClimateControls.isChecked = creds.isClimateControlsVisible()

        binding.switchAutoLock.isChecked = creds.isAutoLockEnabled()
        when (creds.getAutoLockDelaySeconds()) {
            15 -> binding.rbDelay15.isChecked = true
            60 -> binding.rbDelay60.isChecked = true
            else -> binding.rbDelay30.isChecked = true
        }
        refreshAutoLockBtView()
        refreshHeroPhotoViews()
        refreshDriverProfileViews()
        applyAutoLockDetailsVisibility(binding.switchAutoLock.isChecked)
        applyClimateControlsVisibility(creds.isClimateControlsVisible())

        binding.etDriver1Name.setText(creds.getDriver1Name())
        binding.etDriver2Name.setText(creds.getDriver2Name())
        binding.switchValetAlerts.isChecked = creds.isValetAlertEnabled()
        when (creds.getValetGeofenceRadiusMeters()) {
            500 -> binding.rbGeo500.isChecked = true
            2000 -> binding.rbGeo2k.isChecked = true
            10000 -> binding.rbGeo10k.isChecked = true
            else -> binding.rbGeoOff.isChecked = true
        }
        when (creds.getValetMaxSpeedKmh()) {
            90 -> binding.rbSpeed90.isChecked = true
            130 -> binding.rbSpeed130.isChecked = true
            else -> binding.rbSpeedOff.isChecked = true
        }

        val tempC = creds.getClimateTargetTempC()
        binding.sliderClimateTemp.value = tempC
        binding.tvClimateTempLabel.text = String.format(Locale.US, "Target Cabin Temp: %.1f°C", tempC)
        binding.switchFrontDefrost.isChecked = creds.isClimateFrontDefrostEnabled()
        binding.switchMirrorHeating.isChecked = creds.isClimateMirrorHeatingEnabled()

        when (creds.getBackendMode()) {
            EuBackendMode.CLASSIC_SPA -> binding.rbClassicSpa.isChecked = true
            EuBackendMode.ONEAPP_CCI -> binding.rbOneAppCci.isChecked = true
        }

        if (!creds.getPin().isNullOrBlank()) {
            binding.tilPin.hint = "4-Digit PIN saved (enter to overwrite)"
        } else {
            binding.tilPin.hint = "4-Digit Bluelink PIN (Encrypted)"
        }

        val showAdvanced = creds.isAdvancedSettingsMode()
        binding.toggleSettingsMode.check(
            if (showAdvanced) R.id.btnModeAdvanced else R.id.btnModeSimple
        )
        applyModeVisibility(showAdvanced)

        refreshIdentityViews()
    }

    private fun applyModeVisibility(advanced: Boolean) {
        val advVis = if (advanced) View.VISIBLE else View.GONE
        binding.authAdvancedGroup.visibility = advVis
        binding.cardVehiclePhoto.visibility = advVis
        binding.cardValetAlerts.visibility = advVis
        binding.cardVehicleIdentity.visibility = advVis
        binding.cardAdvancedBackend.visibility = advVis
        binding.cardCcncOta.visibility = View.GONE
    }

    private fun applyAutoLockDetailsVisibility(enabled: Boolean) {
        binding.autoLockDetailsGroup.visibility = if (enabled) View.VISIBLE else View.GONE
    }

    private fun applyClimateControlsVisibility(visible: Boolean) {
        val vis = if (visible) View.VISIBLE else View.GONE
        binding.switchBiometricClimate.visibility = vis
        binding.climateAdvancedGroup.visibility = vis
    }

    private fun refreshHeroPhotoViews() {
        val exists = app.heroPhotoFile().exists()
        binding.tvHeroPhotoStatus.text = if (exists) {
            "Custom vehicle photo active"
        } else {
            "Using bundled studio Grey Tucson NX4"
        }
        binding.btnClearHeroPhoto.visibility = if (exists) View.VISIBLE else View.GONE
    }

    private fun refreshAutoLockBtView() {
        val name = app.credentialStore.getAutoLockBtName()
        val addr = app.credentialStore.getAutoLockBtAddress()
        binding.tvAutoLockBtDevice.text = when {
            !name.isNullOrBlank() && !addr.isNullOrBlank() -> "Car Bluetooth: $name ($addr)"
            !addr.isNullOrBlank() -> "Car Bluetooth: $addr"
            else -> "Car Bluetooth: None selected"
        }
    }

    private fun refreshIdentityViews() {
        val creds = app.credentialStore
        binding.tvDeviceId.text = "deviceId: ${creds.getDeviceId() ?: "--"}"
        binding.tvVehicleId.text = "vehicleId: ${creds.getVehicleId() ?: "--"}"
        binding.tvAuthStatus.text = if (creds.hasRefreshToken()) {
            "Session: Active (${creds.getBackendMode().wireValue})"
        } else {
            "Session: Not signed in"
        }

        val quota = app.rateLimitGuard.currentQuota()
        val nextLabel = quota.nextWakeupAllowedAt ?: "Ready"
        binding.tvQuotaSettingsSummary.text =
            "Wakeups today: ${quota.wakeupsUsedToday}/${quota.wakeupsDailyLimit} • Next allowed: $nextLabel"
    }

    private fun bindListeners() {
        binding.toggleSettingsMode.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked) return@addOnButtonCheckedListener
            val isAdv = checkedId == R.id.btnModeAdvanced
            app.credentialStore.setAdvancedSettingsMode(isAdv)
            applyModeVisibility(isAdv)
        }

        binding.btnPickHeroPhoto.setOnClickListener {
            photoPickerLauncher.launch(
                PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)
            )
        }

        binding.btnClearHeroPhoto.setOnClickListener {
            app.heroPhotoFile().delete()
            setResult(Activity.RESULT_OK)
            refreshHeroPhotoViews()
            Toast.makeText(this, "Reset to default Grey Tucson", Toast.LENGTH_SHORT).show()
        }

        binding.btnPickAutoLockBt.setOnClickListener {
            requestBtPermissionOrShowPicker()
        }

        binding.btnPickDriver1Avatar.setOnClickListener {
            pendingDriverSlotForPhoto = 1
            driverAvatarLauncher.launch(
                PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)
            )
        }
        binding.btnPickDriver2Avatar.setOnClickListener {
            pendingDriverSlotForPhoto = 2
            driverAvatarLauncher.launch(
                PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)
            )
        }

        binding.switchAutoLock.setOnCheckedChangeListener { buttonView, isChecked ->
            applyAutoLockDetailsVisibility(isChecked)
            if (isChecked && buttonView.isPressed) {
                ensureAutoLockPrerequisites()
            }
        }

        binding.switchShowClimateControls.setOnCheckedChangeListener { _, isChecked ->
            applyClimateControlsVisibility(isChecked)
        }

        binding.btnRsaSignIn.setOnClickListener {
            savePreferencesSilently()
            val email = binding.etEmail.text?.toString().orEmpty()
            val password = binding.etPassword.text?.toString().orEmpty()
            runPathARsaSignIn(email, password)
        }

        binding.btnBrowserSignIn.setOnClickListener {
            savePreferencesSilently()
            launchWebViewFallback(useLegacyClient = false)
        }

        binding.btnImportRefreshToken.setOnClickListener {
            savePreferencesSilently()
            val token = binding.etRefreshToken.text?.toString().orEmpty()
            runPathCImportToken(token)
        }

        binding.btnRediscoverVehicle.setOnClickListener {
            rediscoverVehicles()
        }

        binding.btnSaveSettings.setOnClickListener {
            val pinValid = savePreferencesSilently(validatePin = true)
            if (pinValid) {
                setResult(Activity.RESULT_OK)
                Toast.makeText(this, "Settings saved to EncryptedSharedPreferences", Toast.LENGTH_SHORT).show()
                refreshIdentityViews()
            }
        }

        binding.sliderClimateTemp.addOnChangeListener { _, value, _ ->
            binding.tvClimateTempLabel.text =
                String.format(Locale.US, "Target Cabin Temp: %.1f°C", value)
        }

        binding.btnExportDiagnostics.setOnClickListener {
            exportRedactedDiagnostics()
        }

        binding.btnClearStorage.setOnClickListener {
            app.credentialStore.clearAll()
            app.snapshotCache.clear()
            app.heroPhotoFile().delete()
            binding.etPassword.text?.clear()
            binding.etPin.text?.clear()
            binding.etRefreshToken.text?.clear()
            binding.etStampSeed.text?.clear()
            authChanged = true
            setResult(Activity.RESULT_OK)
            loadSavedSettings()
            Toast.makeText(this, "Cleared encrypted credentials & snapshot cache", Toast.LENGTH_SHORT).show()
        }
    }

    private fun saveHeroPhotoFromUri(uri: Uri) {
        runCatching {
            val decoded = contentResolver.openInputStream(uri)?.use { stream ->
                BitmapFactory.decodeStream(stream)
            } ?: error("Unable to read selected image")
            FileOutputStream(app.heroPhotoFile()).use { out ->
                decoded.compress(Bitmap.CompressFormat.JPEG, 88, out)
            }
        }.onSuccess {
            setResult(Activity.RESULT_OK)
            refreshHeroPhotoViews()
            Toast.makeText(this, "Vehicle photo saved", Toast.LENGTH_SHORT).show()
        }.onFailure { err ->
            Toast.makeText(this, "Photo save failed: ${err.message}", Toast.LENGTH_SHORT).show()
        }
    }

    private fun saveDriverAvatarFromUri(slot: Int, uri: Uri) {
        runCatching {
            val decoded = contentResolver.openInputStream(uri)?.use { stream ->
                BitmapFactory.decodeStream(stream)
            } ?: error("Unable to read selected image")
            val side = minOf(decoded.width, decoded.height)
            val x = (decoded.width - side) / 2
            val y = (decoded.height - side) / 2
            val square = Bitmap.createBitmap(decoded, x, y, side, side)
            val scaled = Bitmap.createScaledBitmap(square, 192, 192, true)
            val target = java.io.File(filesDir, "driver_${slot}_avatar.jpg")
            FileOutputStream(target).use { out ->
                scaled.compress(Bitmap.CompressFormat.JPEG, 90, out)
            }
        }.onSuccess {
            setResult(Activity.RESULT_OK)
            refreshDriverProfileViews()
            Toast.makeText(this, "Driver $slot photo saved", Toast.LENGTH_SHORT).show()
        }.onFailure { err ->
            Toast.makeText(this, "Avatar save failed: ${err.message}", Toast.LENGTH_SHORT).show()
        }
    }

    private fun refreshDriverProfileViews() {
        applyCircularClip(binding.ivDriver1Avatar)
        applyCircularClip(binding.ivDriver2Avatar)
        loadDriverAvatar(1, binding.ivDriver1Avatar)
        loadDriverAvatar(2, binding.ivDriver2Avatar)
    }

    private fun applyCircularClip(view: ImageView) {
        view.clipToOutline = true
        view.outlineProvider = object : ViewOutlineProvider() {
            override fun getOutline(v: View, outline: Outline) {
                outline.setOval(0, 0, v.width, v.height)
            }
        }
    }

    private fun loadDriverAvatar(slot: Int, target: ImageView) {
        val file = java.io.File(filesDir, "driver_${slot}_avatar.jpg")
        if (file.exists()) {
            val bmp = BitmapFactory.decodeFile(file.absolutePath)
            if (bmp != null) {
                target.setImageBitmap(bmp)
                target.clearColorFilter()
                return
            }
        }
        target.setImageResource(R.drawable.ic_hud_check)
        target.setColorFilter(ContextCompat.getColor(this, R.color.sky_cyan))
    }

    private fun refreshCcncOtaViews() {
        val creds = app.credentialStore
        val fw = creds.getCcncFirmwareVersion()
        val mapVer = creds.getCcncMapVersion()
        val ota = creds.isCcncOtaAvailable()
        binding.tvCcncFirmware.text = "Firmware: ${fw ?: "Not synced yet"}"
        binding.tvCcncMap.text = "Map: ${mapVer ?: "--"}"
        if (ota) {
            binding.tvCcncOtaStatus.text = "Update pending"
            binding.tvCcncOtaStatus.setTextColor(Color.parseColor("#F59E0B"))
        } else {
            binding.tvCcncOtaStatus.text = "Up to date"
            binding.tvCcncOtaStatus.setTextColor(ContextCompat.getColor(this, R.color.sky_cyan))
        }
    }

    private fun ensureAutoLockPrerequisites() {
        val hasBtPermission = Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
            ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.BLUETOOTH_CONNECT,
            ) == PackageManager.PERMISSION_GRANTED
        if (!hasBtPermission) {
            btPermissionLauncher.launch(Manifest.permission.BLUETOOTH_CONNECT)
        } else if (app.credentialStore.getAutoLockBtAddress().isNullOrBlank()) {
            showPairedBluetoothDialog()
        }

        val pm = getSystemService(PowerManager::class.java)
        if (pm != null && !pm.isIgnoringBatteryOptimizations(packageName)) {
            MaterialAlertDialogBuilder(this)
                .setTitle("Allow Background Auto-Lock")
                .setMessage(
                    "For Walk-away Auto-Lock to trigger reliably with the screen off on Samsung One UI, " +
                        "open App info → Battery → Unrestricted."
                )
                .setPositiveButton("Open App Info") { _, _ ->
                    val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                        data = Uri.fromParts("package", packageName, null)
                    }
                    startActivity(intent)
                }
                .setNegativeButton("Later", null)
                .show()
        }
    }

    private fun requestBtPermissionOrShowPicker() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.BLUETOOTH_CONNECT,
            ) != PackageManager.PERMISSION_GRANTED
        ) {
            btPermissionLauncher.launch(Manifest.permission.BLUETOOTH_CONNECT)
            return
        }
        showPairedBluetoothDialog()
    }

    @SuppressLint("MissingPermission")
    private fun showPairedBluetoothDialog() {
        val btManager = getSystemService(BluetoothManager::class.java)
        val adapter = btManager?.adapter
        val paired = runCatching { adapter?.bondedDevices?.toList().orEmpty() }.getOrElse { emptyList() }
        if (paired.isEmpty()) {
            Toast.makeText(this, "No paired Bluetooth devices found.", Toast.LENGTH_SHORT).show()
            return
        }

        val labels = paired.map { dev ->
            val name = runCatching { dev.name }.getOrNull()?.ifBlank { "Bluetooth Device" } ?: "Bluetooth Device"
            "$name\n${dev.address}"
        }.toTypedArray()

        MaterialAlertDialogBuilder(this)
            .setTitle("Select Hyundai Tucson Bluetooth")
            .setItems(labels) { _, which ->
                val chosen = paired[which]
                val chosenName = runCatching { chosen.name }.getOrNull()?.ifBlank { chosen.address } ?: chosen.address
                app.credentialStore.setAutoLockBtName(chosenName)
                app.credentialStore.setAutoLockBtAddress(chosen.address)
                refreshAutoLockBtView()
                setResult(Activity.RESULT_OK)
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun exportRedactedDiagnostics() {
        savePreferencesSilently(validatePin = false)
        val report = RedactingDiagnosticsExporter.buildRedactedReport(
            credentialStore = app.credentialStore,
            rateLimitGuard = app.rateLimitGuard,
            snapshotCache = app.snapshotCache,
        )
        val shareIntent = Intent(Intent.ACTION_SEND).apply {
            type = "application/json"
            putExtra(Intent.EXTRA_SUBJECT, "Better Hyundai Redacted Diagnostics")
            putExtra(Intent.EXTRA_TEXT, report)
        }
        startActivity(Intent.createChooser(shareIntent, "Export Redacted Diagnostics"))
    }

    private fun savePreferencesSilently(validatePin: Boolean = false): Boolean {
        val creds = app.credentialStore
        val mode = if (binding.rbOneAppCci.isChecked) {
            EuBackendMode.ONEAPP_CCI
        } else {
            EuBackendMode.CLASSIC_SPA
        }
        creds.setBackendMode(mode)
        creds.setAccountEmail(binding.etEmail.text?.toString())
        creds.setStampSeed(binding.etStampSeed.text?.toString())
        creds.setBiometricRequiredForLock(binding.switchBiometricLock.isChecked)
        creds.setBiometricRequiredForUnlock(binding.switchBiometricUnlock.isChecked)
        creds.setBiometricRequiredForClimate(binding.switchBiometricClimate.isChecked)
        creds.setForceLegacySpa(binding.switchForceLegacySpa.isChecked)
        creds.setClimateTargetTempC(binding.sliderClimateTemp.value)
        creds.setClimateFrontDefrostEnabled(binding.switchFrontDefrost.isChecked)
        creds.setClimateMirrorHeatingEnabled(binding.switchMirrorHeating.isChecked)
        creds.setClimateControlsVisible(binding.switchShowClimateControls.isChecked)

        creds.setAutoLockEnabled(binding.switchAutoLock.isChecked)
        val delaySec = when {
            binding.rbDelay15.isChecked -> 15
            binding.rbDelay60.isChecked -> 60
            else -> 30
        }
        creds.setAutoLockDelaySeconds(delaySec)

        creds.setDriver1Name(binding.etDriver1Name.text?.toString())
        creds.setDriver2Name(binding.etDriver2Name.text?.toString())
        creds.setValetAlertEnabled(binding.switchValetAlerts.isChecked)
        val geoMeters = when {
            binding.rbGeo500.isChecked -> 500
            binding.rbGeo2k.isChecked -> 2000
            binding.rbGeo10k.isChecked -> 10000
            else -> 0
        }
        creds.setValetGeofenceRadiusMeters(geoMeters)
        if (geoMeters > 0 && (creds.getValetAnchorLat() == null || creds.getValetAnchorLon() == null)) {
            val snap = app.snapshotCache.readSync()
            if (snap?.location?.latitude != null && snap.location.longitude != null) {
                creds.setValetAnchor(snap.location.latitude, snap.location.longitude)
            }
        }
        val maxSpeed = when {
            binding.rbSpeed90.isChecked -> 90
            binding.rbSpeed130.isChecked -> 130
            else -> 0
        }
        creds.setValetMaxSpeedKmh(maxSpeed)

        val rawPin = binding.etPin.text?.toString()?.trim().orEmpty()
        if (rawPin.isNotEmpty()) {
            if (rawPin.length != 4 || !rawPin.all { it.isDigit() }) {
                if (validatePin) {
                    binding.etPin.error = "PIN must be exactly 4 digits"
                }
                return false
            }
            creds.setPin(rawPin)
            binding.etPin.text?.clear()
            binding.tilPin.hint = "4-Digit PIN saved (enter to overwrite)"
        }
        return true
    }

    private fun runPathARsaSignIn(email: String, password: String) {
        setAuthStatus("Signing in via Path A (RSA)...")
        setAuthButtonsEnabled(false)
        lifecycleScope.launch {
            runCatching {
                app.oAuthManager.signInWithPassword(email, password)
                app.telematicsRepository.discoverVehicles()
            }.onSuccess { vehicles ->
                binding.etPassword.text?.clear()
                authChanged = true
                setResult(Activity.RESULT_OK)
                refreshIdentityViews()
                setAuthStatus("Signed in! Discovered: ${vehicles.firstOrNull()?.nickname ?: "Vehicle"}")
            }.onFailure { err ->
                when (err) {
                    is WafOrCaptchaRequiredException, is ConsentRequiredException -> {
                        setAuthStatus("WAF/CAPTCHA/consent challenge detected — opening browser fallback...")
                        launchWebViewFallback(useLegacyClient = false)
                    }

                    else -> setAuthStatus("RSA Sign-In failed: ${err.message}")
                }
            }
            setAuthButtonsEnabled(true)
        }
    }

    private fun launchWebViewFallback(useLegacyClient: Boolean) {
        val url = app.oAuthManager.buildAuthorizeUrl(useLegacyClient = useLegacyClient)
        webViewAuthLauncher.launch(OAuthWebViewActivity.createIntent(this, url))
    }

    private fun completeWebViewSignIn(authCode: String, isLegacyOAuth: Boolean) {
        setAuthStatus("Exchanging browser OAuth code...")
        setAuthButtonsEnabled(false)
        lifecycleScope.launch {
            runCatching {
                app.oAuthManager.completeWebViewLogin(authCode, isLegacyOAuth)
                app.telematicsRepository.discoverVehicles()
            }.onSuccess { vehicles ->
                authChanged = true
                setResult(Activity.RESULT_OK)
                refreshIdentityViews()
                setAuthStatus("Browser sign-in complete (${vehicles.firstOrNull()?.nickname ?: "Ready"})")
            }.onFailure { err ->
                setAuthStatus("Token exchange failed: ${err.message}")
            }
            setAuthButtonsEnabled(true)
        }
    }

    private fun runPathCImportToken(refreshToken: String) {
        setAuthStatus("Exchanging imported refresh_token...")
        setAuthButtonsEnabled(false)
        lifecycleScope.launch {
            runCatching {
                app.oAuthManager.importRefreshToken(refreshToken)
                app.telematicsRepository.discoverVehicles()
            }.onSuccess { vehicles ->
                binding.etRefreshToken.text?.clear()
                authChanged = true
                setResult(Activity.RESULT_OK)
                refreshIdentityViews()
                setAuthStatus("Refresh token imported (${vehicles.firstOrNull()?.nickname ?: "Ready"})")
            }.onFailure { err ->
                setAuthStatus("Import failed: ${err.message}")
            }
            setAuthButtonsEnabled(true)
        }
    }

    private fun rediscoverVehicles() {
        if (!app.credentialStore.hasRefreshToken()) {
            setAuthStatus("Sign in first before discovering vehicles.")
            return
        }
        setAuthStatus("Discovering vehicles...")
        lifecycleScope.launch {
            runCatching {
                app.telematicsRepository.discoverVehicles()
            }.onSuccess { vehicles ->
                authChanged = true
                setResult(Activity.RESULT_OK)
                refreshIdentityViews()
                setAuthStatus("Discovered ${vehicles.size} vehicle(s): ${vehicles.first().nickname}")
            }.onFailure { err ->
                setAuthStatus("Discovery failed: ${err.message}")
            }
        }
    }

    private fun setAuthButtonsEnabled(enabled: Boolean) {
        binding.btnRsaSignIn.isEnabled = enabled
        binding.btnBrowserSignIn.isEnabled = enabled
        binding.btnImportRefreshToken.isEnabled = enabled
    }

    private fun setAuthStatus(msg: String) {
        binding.tvAuthStatus.text = msg
    }
}

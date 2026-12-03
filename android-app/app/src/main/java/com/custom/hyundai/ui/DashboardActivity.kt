package com.custom.hyundai.ui

import android.Manifest
import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Outline
import android.graphics.drawable.GradientDrawable
import android.location.Geocoder
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewOutlineProvider
import android.view.animation.OvershootInterpolator
import android.widget.ImageView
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
import com.custom.hyundai.BuildConfig
import com.custom.hyundai.R
import com.custom.hyundai.data.auth.SharedPreferencesKeyValueStore
import com.custom.hyundai.data.remote.DirectEuApiClient
import com.custom.hyundai.data.remote.LocalWeather
import com.custom.hyundai.data.remote.MapPreviewLoader
import com.custom.hyundai.databinding.ActivityDashboardBinding
import com.custom.hyundai.domain.CommandUiState
import com.custom.hyundai.domain.DriverProfileSlot
import com.custom.hyundai.domain.RateLimitExceededException
import com.custom.hyundai.domain.VehicleCommand
import com.custom.hyundai.domain.VehicleDeepSleepException
import com.custom.hyundai.domain.VehicleSnapshot
import com.custom.hyundai.domain.shouldShowClimateControls
import com.custom.hyundai.notifications.NotificationHelper
import com.custom.hyundai.security.BiometricPinAuthorizer
import com.custom.hyundai.v2.ParkingStateStore
import com.custom.hyundai.worker.CredentialWatchdogAlertStore
import com.custom.hyundai.worker.WatchdogEvaluator
import com.custom.hyundai.worker.WatchdogNotifier
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.time.Duration
import java.time.Instant
import java.util.Locale
import kotlin.math.roundToInt

/**
 * Midnight navy-slate dashboard featuring the floating studio grey Hyundai Tucson NX4 hero,
 * centered lock/aperture status, 2-column Lock/Unlock cards, Wake & Refresh bar,
 * Horn & Flash utility pills, and 2x2 Vehicle status summary cards.
 */
class DashboardActivity : AppCompatActivity() {

    private lateinit var binding: ActivityDashboardBinding
    private val app by lazy { application as BetterHyundaiApp }
    private val authorizer by lazy {
        BiometricPinAuthorizer(
            credentialStore = app.credentialStore,
            repository = app.telematicsRepository,
            activityProvider = { this },
        )
    }

    private var latestSnapshot: VehicleSnapshot? = null
    private var latestWeather: LocalWeather? = null
    private var latestLatitude: Double? = null
    private var latestLongitude: Double? = null
    private var latestAddressLabel: String? = null
    private var lastGeocodedCoords: Pair<Double, Double>? = null
    private val mapPreviewLoader = MapPreviewLoader()
    private val parkingStore by lazy {
        ParkingStateStore(
            SharedPreferencesKeyValueStore(getSharedPreferences("v2_parking_prefs", Context.MODE_PRIVATE))
        )
    }
    private var lastMapPreviewKey: String? = null
    private var lastBannerFullMessage: String? = null
    private var lastHapticCommandRef: CommandUiState.CONFIRMED_SUCCESS? = null
    private var lastKnownOdometerKm: Double? = null
    private var delayedRefreshJob: kotlinx.coroutines.Job? = null

    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { /* Notifications remain safely gated by NotificationHelper.hasNotificationPermission */ }

    private val settingsLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        loadHeroPhoto()
        renderDriverBadge(latestSnapshot)
        updateClimateButtonVisibility(app.snapshotCache.readSync())

        if (result.resultCode == Activity.RESULT_OK && app.credentialStore.hasRefreshToken()) {
            hideBanner()
            syncCachedStatus()
        } else if (!app.credentialStore.hasRefreshToken()) {
            showBanner(
                "Account not connected. Tap ••• to sign in.",
                bannerColorRes = R.color.status_unlocked,
                showSpinner = false,
            )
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
        binding = ActivityDashboardBinding.inflate(layoutInflater)
        setContentView(binding.root)

        val dp8 = (8 * resources.displayMetrics.density).roundToInt()
        val dp14 = (14 * resources.displayMetrics.density).roundToInt()
        val dp18 = (18 * resources.displayMetrics.density).roundToInt()
        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { _, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            binding.headerContainer.updatePadding(top = bars.top + dp8)
            binding.dashboardRootContent.updatePadding(
                left = bars.left + dp18,
                right = bars.right + dp18,
                bottom = bars.bottom + dp14,
            )
            insets
        }

        binding.heroOverlayView.heroImageView = binding.ivHeroPhoto
        loadHeroPhoto()
        bindControls()

        // 1. Instant <300ms cold-start render from SnapshotCache (offline-capable)
        val cached = app.snapshotCache.readSync()
        if (cached != null) {
            renderSnapshot(cached)
        } else {
            updateClimateButtonVisibility(null)
            updateQuotaAndRefreshButton()
        }

        observeCommandState()
        startCooldownTicker()
        requestPostNotificationsIfNeeded()

        // 2. Route to SettingsActivity on first launch when no refresh_token exists
        if (!app.credentialStore.hasRefreshToken()) {
            settingsLauncher.launch(Intent(this, SettingsActivity::class.java))
            return
        }

        // 3. Background cached-only sync (never calls /status wake-up on launch)
        syncCachedStatus()

        if (BuildConfig.DEBUG && intent.getBooleanExtra("diagnose_records", false)) {
            lifecycleScope.launch {
                val client = app.telematicsRepository as? DirectEuApiClient ?: return@launch
                runCatching { client.inspectNotificationRecordsRedacted() }
            }
        }
        if (BuildConfig.DEBUG && intent.getBooleanExtra("preview_hud", false)) {
            binding.heroOverlayView.postDelayed({
                if (!isFinishing && !isDestroyed) {
                    showBanner(
                        "Hazard Lights confirmed.",
                        bannerColorRes = R.color.sky_cyan,
                        showSpinner = false,
                    )
                    binding.heroOverlayView.animateFlashLights()
                }
            }, 1400L)
        }
    }

    private fun bindControls() {
        binding.btnSettings.setOnClickListener {
            settingsLauncher.launch(Intent(this, SettingsActivity::class.java))
        }
        binding.btnSyncCached.setOnClickListener { syncCachedStatus() }
        binding.swipeRefresh.setOnRefreshListener {
            if (app.commandStateMachine.state.value is CommandUiState.IDLE) {
                syncCachedStatus()
            } else {
                binding.swipeRefresh.isRefreshing = false
            }
        }
        binding.cardActionLock.setOnClickListener { submitVehicleCommand(VehicleCommand.LOCK) }
        binding.cardActionUnlock.setOnClickListener { submitVehicleCommand(VehicleCommand.UNLOCK) }
        binding.cardWakeRefresh.setOnClickListener { confirmAndWakeVehicle() }
        binding.cardActionHornLights.setOnClickListener {
            binding.heroOverlayView.animateFlashLights()
            submitVehicleCommand(VehicleCommand.HORN_LIGHTS)
        }
        binding.cardActionFlashLights.setOnClickListener {
            binding.heroOverlayView.animateFlashLights()
            submitVehicleCommand(VehicleCommand.HAZARD_LIGHTS)
        }
        binding.cardActionWindowsVent.setOnClickListener {
            binding.heroOverlayView.animateWindowsVent()
            submitVehicleCommand(VehicleCommand.VENT_WINDOWS)
        }
        binding.cardActionWindowsOpen.setOnClickListener {
            binding.heroOverlayView.animateWindowsRoll(down = true)
            submitVehicleCommand(VehicleCommand.OPEN_WINDOWS)
        }
        binding.cardActionWindowsClose.setOnClickListener {
            binding.heroOverlayView.animateWindowsRoll(down = false)
            submitVehicleCommand(VehicleCommand.CLOSE_WINDOWS)
        }
        binding.cardDriverBadge.setOnClickListener {
            settingsLauncher.launch(Intent(this, SettingsActivity::class.java))
        }
        binding.ivDriverAvatar.clipToOutline = true
        binding.ivDriverAvatar.outlineProvider = object : ViewOutlineProvider() {
            override fun getOutline(view: View, outline: Outline) {
                outline.setOval(0, 0, view.width, view.height)
            }
        }
        renderDriverBadge(latestSnapshot)
        binding.btnDefrost.setOnClickListener { submitVehicleCommand(VehicleCommand.DEFROST) }
        binding.cardStatusPill.setOnClickListener {
            startActivity(Intent(this, VehicleHealthActivity::class.java))
        }
        binding.tvHealthBadge.setOnClickListener {
            startActivity(Intent(this, VehicleHealthActivity::class.java))
        }
        binding.tvOdometerSummary.setOnClickListener {
            startActivity(Intent(this, TripsActivity::class.java))
        }
        binding.cardStatusBanner.setOnClickListener {
            val full = lastBannerFullMessage
            if (!full.isNullOrBlank() && full.length > 40) {
                MaterialAlertDialogBuilder(this)
                    .setTitle("Command Status")
                    .setMessage(full)
                    .setPositiveButton("Dismiss") { _, _ -> hideBanner() }
                    .show()
            } else {
                hideBanner()
            }
        }
        binding.cardStatLocation.setOnClickListener {
            startActivity(Intent(this, ParkingAssistantActivity::class.java))
        }
        binding.cardBottomMapPill.setOnClickListener {
            startActivity(Intent(this, ParkingAssistantActivity::class.java))
        }
        binding.tvBottomMapBadge.setOnClickListener { openNavigationIntent() }

        attachTouchFeedback(
            binding.btnSyncCached,
            binding.btnSettings,
            binding.cardActionLock,
            binding.cardActionUnlock,
            binding.cardWakeRefresh,
            binding.cardActionHornLights,
            binding.cardActionFlashLights,
            binding.cardActionWindowsVent,
            binding.cardActionWindowsOpen,
            binding.cardActionWindowsClose,
            binding.tvHealthBadge,
            binding.tvOdometerSummary,
            binding.cardStatusPill,
            binding.cardStatLocation,
            binding.cardBottomMapPill,
        )
    }

    private fun attachTouchFeedback(vararg views: View) {
        for (v in views) {
            v.setOnTouchListener { target, event ->
                if (!target.isEnabled) return@setOnTouchListener false
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        target.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                        target.animate().cancel()
                        target.animate()
                            .scaleX(0.965f)
                            .scaleY(0.965f)
                            .alpha(0.86f)
                            .setDuration(65L)
                            .start()
                    }

                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        target.animate().cancel()
                        target.animate()
                            .scaleX(1f)
                            .scaleY(1f)
                            .alpha(1f)
                            .setDuration(110L)
                            .start()
                    }
                }
                false
            }
        }
    }

    private fun showStatusBreakdownDialog() {
        val snap = latestSnapshot
        val msg = if (snap == null) {
            "Syncing cached vehicle status..."
        } else {
            val lockLabel = when (snap.doors.locked) {
                true -> "Locked"
                false -> "Unlocked"
                null -> "Unknown"
            }
            val openItems = collectOpenApertures(snap)
            val apertures = if (openItems.isEmpty()) "All doors, windows, trunk & hood closed" else openItems.joinToString("\n• ", prefix = "• ")
            "Lock: $lockLabel\n$apertures"
        }
        MaterialAlertDialogBuilder(this)
            .setTitle("Vehicle Status")
            .setMessage(msg)
            .setPositiveButton("Close", null)
            .show()
    }

    private fun confirmAndWakeVehicle() {
        if (!app.rateLimitGuard.canWake()) {
            val quota = app.rateLimitGuard.currentQuota()
            Toast.makeText(
                this,
                "12V protection cooldown active (${quota.wakeupsUsedToday}/${quota.wakeupsDailyLimit} used)",
                Toast.LENGTH_SHORT,
            ).show()
            syncCachedStatus()
            return
        }
        val quota = app.rateLimitGuard.currentQuota()
        val remaining = (quota.wakeupsDailyLimit - quota.wakeupsUsedToday).coerceAtLeast(0)
        MaterialAlertDialogBuilder(this)
            .setTitle("Wake Car Modem?")
            .setMessage(
                "This wakes the Tucson's 12V telematics modem ($remaining/${quota.wakeupsDailyLimit} daily wakes remaining). Continue?"
            )
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Wake & refresh") { _, _ ->
                submitVehicleCommand(VehicleCommand.FORCE_REFRESH)
            }
            .show()
    }

    private fun loadHeroPhoto() {
        val photoFile = app.heroPhotoFile()
        if (!photoFile.exists()) {
            binding.ivHeroPhoto.scaleType = ImageView.ScaleType.FIT_CENTER
            binding.ivHeroPhoto.setImageResource(R.drawable.tucson_nx4_grey)
            binding.heroOverlayView.overlayEnabled = true
            return
        }
        val bitmap = decodeSampledBitmap(photoFile, maxWidth = 1080, maxHeight = 640)
        if (bitmap != null) {
            binding.ivHeroPhoto.scaleType = ImageView.ScaleType.FIT_CENTER
            binding.ivHeroPhoto.setImageBitmap(bitmap)
            binding.heroOverlayView.overlayEnabled = false
        } else {
            binding.ivHeroPhoto.scaleType = ImageView.ScaleType.FIT_CENTER
            binding.ivHeroPhoto.setImageResource(R.drawable.tucson_nx4_grey)
            binding.heroOverlayView.overlayEnabled = true
        }
    }

    private fun decodeSampledBitmap(file: File, maxWidth: Int, maxHeight: Int): Bitmap? =
        runCatching {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(file.absolutePath, bounds)
            var sampleSize = 1
            while (bounds.outWidth / sampleSize > maxWidth || bounds.outHeight / sampleSize > maxHeight) {
                sampleSize *= 2
            }
            val opts = BitmapFactory.Options().apply { inSampleSize = sampleSize }
            BitmapFactory.decodeFile(file.absolutePath, opts)
        }.getOrNull()

    private fun requestPostNotificationsIfNeeded() {
        NotificationHelper.ensureChannel(this)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.POST_NOTIFICATIONS,
            ) != PackageManager.PERMISSION_GRANTED
        ) {
            notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    private fun submitVehicleCommand(command: VehicleCommand) {
        if (!app.credentialStore.hasRefreshToken()) {
            showBanner(
                "Sign in via Settings (•••) first.",
                bannerColorRes = R.color.status_unlocked,
                showSpinner = false,
            )
            return
        }
        setActionButtonsEnabled(false)
        app.commandStateMachine.submitCommand(command, authorizer)
    }

    private fun observeCommandState() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                app.commandStateMachine.state.collect { uiState ->
                    val isIdle = uiState is CommandUiState.IDLE
                    setActionButtonsEnabled(isIdle)

                    when (uiState) {
                        is CommandUiState.IDLE -> updateQuotaAndRefreshButton()

                        is CommandUiState.AWAITING_BIOMETRIC -> showBanner(
                            "Confirm ${uiState.command.label} with biometrics...",
                            bannerColorRes = R.color.sky_cyan,
                            showSpinner = true,
                        )

                        is CommandUiState.VERIFYING_PIN -> showBanner(
                            "Verifying PIN...",
                            bannerColorRes = R.color.sky_cyan,
                            showSpinner = true,
                        )

                        is CommandUiState.DISPATCHING_COMMAND -> showBanner(
                            "Waking car...",
                            bannerColorRes = R.color.sky_cyan,
                            showSpinner = true,
                        )

                        is CommandUiState.POLLING_CONFIRMATION -> showBanner(
                            "Confirming... (${uiState.attempt}/${uiState.maxAttempts})",
                            bannerColorRes = R.color.sky_cyan,
                            showSpinner = true,
                        )

                        is CommandUiState.CONFIRMED_SUCCESS -> {
                            showBanner(
                                uiState.message,
                                bannerColorRes = R.color.sky_cyan,
                                showSpinner = false,
                            )
                            if (lastHapticCommandRef !== uiState) {
                                lastHapticCommandRef = uiState
                                val feedback = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                                    HapticFeedbackConstants.CONFIRM
                                } else {
                                    HapticFeedbackConstants.LONG_PRESS
                                }
                                binding.root.performHapticFeedback(feedback)
                            }
                            applyOptimisticCommandSuccess(uiState.command, uiState.snapshot)
                            scheduleDelayedCachedRefresh()
                            updateQuotaAndRefreshButton()
                        }

                        is CommandUiState.FAILED -> {
                            showBanner(
                                "${uiState.command.label} failed (${uiState.code}): ${uiState.userMessage}",
                                bannerColorRes = R.color.status_danger,
                                showSpinner = false,
                            )
                            updateQuotaAndRefreshButton()
                        }
                    }
                }
            }
        }
    }

    private fun startCooldownTicker() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                while (isActive) {
                    updateQuotaAndRefreshButton()
                    refreshUpdatedSubtitle()
                    delay(1_000L)
                }
            }
        }
    }

    private fun updateClimateButtonVisibility(snapshot: VehicleSnapshot?) {
        val visible = snapshot.shouldShowClimateControls(app.credentialStore.isClimateControlsVisible())
        binding.btnDefrost.visibility = if (visible) View.VISIBLE else View.GONE
    }

    private fun setActionButtonsEnabled(enabled: Boolean) {
        val alpha = if (enabled) 1.0f else 0.55f
        binding.cardActionLock.isEnabled = enabled
        binding.cardActionLock.alpha = alpha
        binding.cardActionUnlock.isEnabled = enabled
        binding.cardActionUnlock.alpha = alpha
        binding.cardWakeRefresh.isEnabled = enabled
        binding.cardWakeRefresh.alpha = alpha
        binding.cardActionHornLights.isEnabled = enabled
        binding.cardActionHornLights.alpha = alpha
        binding.cardActionFlashLights.isEnabled = enabled
        binding.cardActionFlashLights.alpha = alpha
        binding.cardActionWindowsVent.isEnabled = enabled
        binding.cardActionWindowsVent.alpha = alpha
        binding.cardActionWindowsOpen.isEnabled = enabled
        binding.cardActionWindowsOpen.alpha = alpha
        binding.cardActionWindowsClose.isEnabled = enabled
        binding.cardActionWindowsClose.alpha = alpha
        binding.btnDefrost.isEnabled = enabled
        binding.btnSyncCached.isEnabled = enabled
    }

    private fun syncCachedStatus() {
        if (!app.credentialStore.hasRefreshToken()) {
            binding.swipeRefresh.isRefreshing = false
            showBanner(
                "Not signed in. Tap ••• to configure your Hyundai EU account.",
                bannerColorRes = R.color.status_unlocked,
                showSpinner = false,
            )
            return
        }
        binding.btnSyncCached.isEnabled = false
        lifecycleScope.launch {
            runCatching {
                val baseSnapshot = app.telematicsRepository.getCachedStatus()
                val mergedSnapshot = if (baseSnapshot.driverProfile.slot == DriverProfileSlot.UNKNOWN &&
                    !baseSnapshot.driverProfile.valetModeActive
                ) {
                    val extraProfile = runCatching {
                        app.telematicsRepository.fetchValetAndProfileState()
                    }.getOrNull()
                    if (extraProfile != null) baseSnapshot.copy(driverProfile = extraProfile) else baseSnapshot
                } else {
                    baseSnapshot
                }
                val ccncInfo = runCatching {
                    app.telematicsRepository.fetchCcncSoftwareVersion()
                }.getOrNull()
                val evaluator = WatchdogEvaluator(
                    repository = app.telematicsRepository,
                    alertStore = CredentialWatchdogAlertStore(app.credentialStore),
                    notifier = WatchdogNotifier { id, title, msg ->
                        NotificationHelper.showAlert(this@DashboardActivity, id, title, msg)
                    },
                )
                evaluator.evaluateValetAndGuestAlerts(mergedSnapshot)
                if (ccncInfo != null) {
                    evaluator.evaluateCcncSoftware(ccncInfo)
                }
                mergedSnapshot
            }.onSuccess { snapshot ->
                if (app.commandStateMachine.state.value is CommandUiState.IDLE) {
                    hideBanner()
                }
                renderSnapshot(snapshot)
            }.onFailure { err ->
                when (err) {
                    is VehicleDeepSleepException -> showBanner(
                        "Vehicle in Deep Sleep — start engine to re-enable remote commands.",
                        bannerColorRes = R.color.status_unlocked,
                        showSpinner = false,
                    )

                    is RateLimitExceededException -> {
                        updateQuotaAndRefreshButton()
                        showBanner(
                            "Hyundai daily API quota reached (5091). Cached data remains available until 00:00 UTC.",
                            bannerColorRes = R.color.status_danger,
                            showSpinner = false,
                        )
                    }

                    else -> showBanner(
                        "Telemetry error (${err::class.java.simpleName}): ${err.message ?: "Unknown error"}",
                        bannerColorRes = R.color.status_danger,
                        showSpinner = false,
                    )
                }
            }
            binding.swipeRefresh.isRefreshing = false
            if (app.commandStateMachine.state.value is CommandUiState.IDLE) {
                binding.btnSyncCached.isEnabled = true
            }
        }
    }

    private fun applyOptimisticCommandSuccess(
        command: VehicleCommand,
        commandSnapshot: VehicleSnapshot?,
    ) {
        val base = commandSnapshot ?: latestSnapshot ?: return
        val optimistic = when (command) {
            VehicleCommand.CLOSE_WINDOWS, VehicleCommand.WINDOWS_UP -> base.copy(
                windows = base.windows.copy(
                    frontLeftOpen = false,
                    frontRightOpen = false,
                    rearLeftOpen = false,
                    rearRightOpen = false,
                ),
            )

            VehicleCommand.VENT_WINDOWS, VehicleCommand.WINDOWS_DOWN, VehicleCommand.OPEN_WINDOWS -> base.copy(
                windows = base.windows.copy(
                    frontLeftOpen = true,
                    frontRightOpen = true,
                    rearLeftOpen = true,
                    rearRightOpen = true,
                ),
            )

            VehicleCommand.LOCK -> base.copy(
                doors = base.doors.copy(locked = true),
            )

            VehicleCommand.UNLOCK -> base.copy(
                doors = base.doors.copy(locked = false),
            )

            else -> base
        }
        renderSnapshot(optimistic)
        when (command) {
            VehicleCommand.VENT_WINDOWS, VehicleCommand.WINDOWS_DOWN -> {
                binding.tvAperturesSummary.text = "Windows vented"
                binding.heroOverlayView.animateWindowsVent()
            }
            VehicleCommand.OPEN_WINDOWS -> {
                binding.tvAperturesSummary.text = "Windows open"
            }
            else -> Unit
        }
    }

    private fun scheduleDelayedCachedRefresh() {
        delayedRefreshJob?.cancel()
        delayedRefreshJob = lifecycleScope.launch {
            delay(8_000L)
            runCatching {
                app.telematicsRepository.getCachedStatus()
            }.onSuccess { cached ->
                renderSnapshot(cached)
            }
        }
    }

    private fun renderSnapshot(rawSnapshot: VehicleSnapshot) {
        val incomingOdo = rawSnapshot.powertrain.odometerKm?.takeIf { it > 0.0 }
        val preservedOdo = incomingOdo
            ?: lastKnownOdometerKm
            ?: latestSnapshot?.powertrain?.odometerKm?.takeIf { it > 0.0 }
        if (preservedOdo != null) {
            lastKnownOdometerKm = preservedOdo
        }
        val snapshot = if (preservedOdo != null && incomingOdo == null) {
            rawSnapshot.copy(powertrain = rawSnapshot.powertrain.copy(odometerKm = preservedOdo))
        } else {
            rawSnapshot
        }
        latestSnapshot = snapshot
        updateClimateButtonVisibility(snapshot)

        binding.tvNickname.text = snapshot.nickname.ifBlank { "Hyundai Tucson" }
        binding.tvModelBadge.text = if (!snapshot.isCached) "Live" else "NX4"
        binding.tvModelBadge.setTextColor(
            ContextCompat.getColor(
                this,
                if (!snapshot.isCached) R.color.sky_cyan else R.color.text_secondary,
            )
        )
        renderDriverBadge(snapshot)
        refreshUpdatedSubtitle()

        // Lock Hero & 2-Column Lock/Unlock Card Highlights
        val locked = snapshot.doors.locked
        when (locked) {
            true -> {
                binding.ivLockHeroIcon.setImageResource(R.drawable.ic_tile_lock)
                binding.ivLockHeroIcon.setColorFilter(ContextCompat.getColor(this, R.color.sky_cyan))
                binding.tvLockHeroStatus.text = "Locked"
                binding.tvLockHeroStatus.setTextColor(ContextCompat.getColor(this, R.color.sky_cyan))

                binding.cardActionLock.setBackgroundResource(R.drawable.bg_navy_card_active)
                binding.ivActionLockIcon.setColorFilter(ContextCompat.getColor(this, R.color.sky_cyan))
                binding.cardActionUnlock.setBackgroundResource(R.drawable.bg_navy_card)
                binding.ivActionUnlockIcon.setColorFilter(ContextCompat.getColor(this, R.color.text_primary))
            }

            false -> {
                binding.ivLockHeroIcon.setImageResource(R.drawable.ic_tile_unlock)
                binding.ivLockHeroIcon.setColorFilter(ContextCompat.getColor(this, R.color.status_unlocked))
                binding.tvLockHeroStatus.text = "Unlocked"
                binding.tvLockHeroStatus.setTextColor(ContextCompat.getColor(this, R.color.status_unlocked))

                binding.cardActionLock.setBackgroundResource(R.drawable.bg_navy_card)
                binding.ivActionLockIcon.setColorFilter(ContextCompat.getColor(this, R.color.text_primary))
                binding.cardActionUnlock.setBackgroundResource(R.drawable.bg_navy_card_unlocked)
                binding.ivActionUnlockIcon.setColorFilter(ContextCompat.getColor(this, R.color.status_unlocked))
            }

            null -> {
                binding.ivLockHeroIcon.setImageResource(R.drawable.ic_tile_lock)
                binding.ivLockHeroIcon.setColorFilter(ContextCompat.getColor(this, R.color.text_secondary))
                binding.tvLockHeroStatus.text = "Unknown"
                binding.tvLockHeroStatus.setTextColor(ContextCompat.getColor(this, R.color.text_secondary))

                binding.cardActionLock.setBackgroundResource(R.drawable.bg_navy_card)
                binding.ivActionLockIcon.setColorFilter(ContextCompat.getColor(this, R.color.text_primary))
                binding.cardActionUnlock.setBackgroundResource(R.drawable.bg_navy_card)
                binding.ivActionUnlockIcon.setColorFilter(ContextCompat.getColor(this, R.color.text_primary))
            }
        }

        // Doors / Trunk / Hood / Windows aperture summary on status pill + window graphic sync
        val openList = collectOpenApertures(snapshot)
        val anyWindowOpen = snapshot.windows.frontLeftOpen == true ||
            snapshot.windows.frontRightOpen == true ||
            snapshot.windows.rearLeftOpen == true ||
            snapshot.windows.rearRightOpen == true
        binding.heroOverlayView.setWindowsOpenImmediate(anyWindowOpen)

        binding.tvAperturesSummary.text = if (openList.isEmpty()) {
            "All closed"
        } else {
            openList.joinToString(" • ")
        }
        binding.tvAperturesSummary.setTextColor(
            ContextCompat.getColor(
                this,
                if (openList.isEmpty()) R.color.text_secondary else R.color.status_unlocked,
            )
        )
        binding.cardStatusPill.setBackgroundResource(
            if (locked == false || openList.isNotEmpty()) {
                R.drawable.bg_navy_card_unlocked
            } else {
                R.drawable.bg_badge_pill
            }
        )

        // Odometer header metric (tap for Trip History)
        binding.tvOdometerSummary.text = snapshot.powertrain.odometerKm?.let {
            String.format(Locale.US, "%,d km ›", it.roundToInt())
        } ?: "-- km ›"

        // Track parked-since timestamp when engine is off
        parkingStore.updateFromSnapshot(snapshot)

        // Diagnostics & Vehicle Health badge
        val warnings = snapshot.diagnostics.activeWarnings(
            battery12VWarning = snapshot.battery12V.warning,
            tiresLowWarning = snapshot.tires.lowPressureWarning,
        )
        if (warnings.isEmpty()) {
            binding.tvHealthBadge.text = "All systems OK"
            binding.tvHealthBadge.setTextColor(Color.parseColor("#22C55E"))
        } else {
            binding.tvHealthBadge.text = if (warnings.size == 1) "1 Alert" else "${warnings.size} Alerts"
            binding.tvHealthBadge.setTextColor(ContextCompat.getColor(this, R.color.status_danger))
            if (app.commandStateMachine.state.value is CommandUiState.IDLE &&
                !intent.getBooleanExtra("preview_hud", false)
            ) {
                showBanner(warnings.first(), R.color.status_danger, showSpinner = false)
            }
        }

        // Card 1: Fuel
        val fuelPct = snapshot.powertrain.fuelLevelPercent
        binding.tvStatFuelValue.text = fuelPct?.let { "${it.roundToInt()}%" } ?: "--%"
        binding.tvStatFuelSub.text = snapshot.powertrain.fuelRangeKm?.let {
            "${it.roundToInt()} km range"
        } ?: "-- km range"

        // Card 2: 12V Battery
        val soc = snapshot.battery12V.socPercent
        binding.tvStatBatteryValue.text = soc?.let { "$it%" } ?: "--%"
        val batColor = when {
            soc == null -> R.color.text_primary
            soc >= 80 -> R.color.sky_cyan
            soc >= 70 -> R.color.status_unlocked
            else -> R.color.status_danger
        }
        binding.tvStatBatteryValue.setTextColor(ContextCompat.getColor(this, batColor))
        binding.tvStatBatterySub.text = when {
            soc == null -> "Unavailable"
            snapshot.battery12V.warning || soc < 70 -> "Low warning"
            soc < 80 -> "Monitor charge"
            else -> "Healthy"
        }

        // Card 3: Tires (255 parked sentinel already filtered by TelemetryParser)
        val pressures = listOfNotNull(
            snapshot.tires.frontLeftBar,
            snapshot.tires.frontRightBar,
            snapshot.tires.rearLeftBar,
            snapshot.tires.rearRightBar,
        )
        binding.tvStatTiresValue.text = when {
            snapshot.tires.lowPressureWarning -> "Low warning"
            pressures.isNotEmpty() -> String.format(Locale.US, "%.1f bar", pressures.average())
            else -> "All OK"
        }
        binding.tvStatTiresValue.setTextColor(
            ContextCompat.getColor(
                this,
                if (snapshot.tires.lowPressureWarning) R.color.status_danger else R.color.text_primary,
            )
        )
        binding.tvStatTiresSub.text = if (snapshot.tires.lowPressureWarning) {
            "Check tires"
        } else {
            "Last drive"
        }

        // Card 4: Location + Open-Meteo weather
        val lat = snapshot.location.latitude
        val lon = snapshot.location.longitude
        latestLatitude = lat
        latestLongitude = lon
        renderLocationCard()

        if (lat != null && lon != null) {
            val coords = lat to lon
            if (coords != lastGeocodedCoords) {
                lastGeocodedCoords = coords
                reverseGeocodeLocation(lat, lon)
            }
            loadMapPreview(lat, lon)
            lifecycleScope.launch {
                val fetched = app.weatherService.getWeatherAt(lat, lon)
                if (fetched != null && fetched != latestWeather) {
                    latestWeather = fetched
                    renderLocationCard()
                }
            }
        }

        updateQuotaAndRefreshButton()
    }

    private fun renderDriverBadge(snapshot: VehicleSnapshot?) {
        val profile = snapshot?.driverProfile
        val slot = profile?.slot ?: DriverProfileSlot.DRIVER_1
        val isValet = profile?.valetModeActive == true || slot == DriverProfileSlot.VALET
        val isGuest = slot == DriverProfileSlot.GUEST

        if (isValet || isGuest) {
            binding.tvDriverName.text = if (isValet) "Valet Mode" else "Guest"
            binding.tvDriverName.setTextColor(Color.parseColor("#F59E0B"))
            binding.ivDriverAvatar.visibility = View.GONE
            return
        }

        val effectiveSlot = if (slot == DriverProfileSlot.DRIVER_2) DriverProfileSlot.DRIVER_2 else DriverProfileSlot.DRIVER_1
        val localName = if (effectiveSlot == DriverProfileSlot.DRIVER_2) {
            app.credentialStore.getDriver2Name()
        } else {
            app.credentialStore.getDriver1Name()
        }
        val displayName = profile?.cloudName?.takeIf { it.isNotBlank() } ?: localName
        binding.tvDriverName.text = displayName
        binding.tvDriverName.setTextColor(ContextCompat.getColor(this, R.color.text_badge))

        val avatarFile = File(
            filesDir,
            if (effectiveSlot == DriverProfileSlot.DRIVER_2) "driver_2_avatar.jpg" else "driver_1_avatar.jpg",
        )
        if (avatarFile.exists()) {
            val bmp = BitmapFactory.decodeFile(avatarFile.absolutePath)
            if (bmp != null) {
                binding.ivDriverAvatar.setImageBitmap(bmp)
                binding.ivDriverAvatar.clearColorFilter()
                binding.ivDriverAvatar.visibility = View.VISIBLE
                return
            }
        }
        binding.ivDriverAvatar.setImageResource(R.drawable.ic_hud_check)
        binding.ivDriverAvatar.setColorFilter(ContextCompat.getColor(this, R.color.sky_cyan))
        binding.ivDriverAvatar.visibility = View.VISIBLE
    }

    private fun loadMapPreview(lat: Double, lon: Double) {
        val isNight = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES
        val key = String.format(Locale.US, "%.4f,%.4f,%b", lat, lon, isNight)
        if (key == lastMapPreviewKey) return
        lastMapPreviewKey = key

        lifecycleScope.launch {
            val bmp = mapPreviewLoader.loadPreview(
                lat = lat,
                lon = lon,
                isNight = isNight,
                widthPx = 760,
                heightPx = 216,
            )
            if (bmp != null) {
                binding.ivMapPreview.setImageBitmap(bmp)
            }
        }
    }

    private fun collectOpenApertures(snapshot: VehicleSnapshot): List<String> = buildList {
        if (snapshot.doors.frontLeftOpen == true) add("Front left door open")
        if (snapshot.doors.frontRightOpen == true) add("Front right door open")
        if (snapshot.doors.rearLeftOpen == true) add("Rear left door open")
        if (snapshot.doors.rearRightOpen == true) add("Rear right door open")
        if (snapshot.doors.trunkOpen == true) add("Trunk open")
        if (snapshot.doors.hoodOpen == true) add("Hood open")
        if (snapshot.windows.frontLeftOpen == true) add("Front left window open")
        if (snapshot.windows.frontRightOpen == true) add("Front right window open")
        if (snapshot.windows.rearLeftOpen == true) add("Rear left window open")
        if (snapshot.windows.rearRightOpen == true) add("Rear right window open")
    }

    @Suppress("DEPRECATION")
    private fun reverseGeocodeLocation(lat: Double, lon: Double) {
        if (!Geocoder.isPresent()) return
        lifecycleScope.launch {
            val label = withContext(Dispatchers.IO) {
                runCatching {
                    val addresses = Geocoder(this@DashboardActivity, Locale.getDefault())
                        .getFromLocation(lat, lon, 1)
                    val addr = addresses?.firstOrNull() ?: return@runCatching null
                    val street = listOfNotNull(
                        addr.thoroughfare?.takeIf { it.isNotBlank() },
                        addr.subThoroughfare?.takeIf { it.isNotBlank() },
                    ).joinToString(" ").trim()
                    val city = addr.locality?.takeIf { it.isNotBlank() }
                        ?: addr.subAdminArea?.takeIf { it.isNotBlank() }
                    listOfNotNull(
                        street.takeIf { it.isNotBlank() },
                        city,
                    ).joinToString(", ").takeIf { it.isNotBlank() }
                }.getOrNull()
            }
            if (label != null && label != latestAddressLabel) {
                latestAddressLabel = label
                renderLocationCard()
            }
        }
    }

    private fun renderLocationCard() {
        val hasGps = latestLatitude != null && latestLongitude != null
        val w = latestWeather
        binding.ivStatWeatherIcon.setImageResource(weatherIconResForWmoCode(w?.weatherCode))
        binding.tvStatLocationValue.text = when {
            w != null -> "${w.tempC.roundToInt()}°C"
            hasGps -> "Parked"
            else -> "--°C"
        }
        binding.tvStatLocationSub.text = when {
            w != null -> w.summary
            hasGps -> "Local weather"
            else -> "No GPS lock"
        }
        binding.cardStatLocation.isEnabled = hasGps

        binding.cardBottomMapPill.isEnabled = hasGps
        binding.tvBottomMapTitle.text = when {
            !latestAddressLabel.isNullOrBlank() -> latestAddressLabel
            hasGps -> "Parked car location"
            else -> "Car location unavailable"
        }
        binding.tvBottomMapSub.text = if (hasGps) {
            String.format(Locale.US, "%.4f, %.4f", latestLatitude, latestLongitude)
        } else {
            "Waiting for parked GPS"
        }
        binding.tvBottomMapBadge.alpha = if (hasGps) 1.0f else 0.45f
    }

    private fun weatherIconResForWmoCode(code: Int?): Int = when (code) {
        0 -> R.drawable.ic_weather_clear
        1, 2 -> R.drawable.ic_weather_partly_cloudy
        3 -> R.drawable.ic_weather_cloudy
        45, 48 -> R.drawable.ic_weather_fog
        51, 53, 55, 56, 57 -> R.drawable.ic_weather_drizzle
        61, 63, 65, 66, 67, 80, 81, 82 -> R.drawable.ic_weather_rain
        71, 73, 75, 77, 85, 86 -> R.drawable.ic_weather_snow
        95, 96, 99 -> R.drawable.ic_weather_thunder
        else -> R.drawable.ic_weather_default
    }

    private fun refreshUpdatedSubtitle() {
        val snap = latestSnapshot ?: return
        binding.tvUpdatedAge.text = formatUpdatedLabel(snap.lastUpdatedAt)
    }

    private fun updateQuotaAndRefreshButton() {
        val quota = app.rateLimitGuard.currentQuota()
        val remaining = (quota.wakeupsDailyLimit - quota.wakeupsUsedToday).coerceAtLeast(0)

        val nextAllowedIso = quota.nextWakeupAllowedAt
        val remainingSec = if (!nextAllowedIso.isNullOrBlank()) {
            runCatching {
                Duration.between(Instant.now(), Instant.parse(nextAllowedIso)).seconds
            }.getOrDefault(0L)
        } else {
            0L
        }

        binding.tvWakeSubtitle.text = when {
            remaining <= 0 -> "Daily limit reached • 0/${quota.wakeupsDailyLimit} left"
            remainingSec > 0 -> {
                val mins = ((remainingSec + 59) / 60).coerceAtLeast(1)
                "Cooldown • ${mins}m remaining"
            }

            else -> "Live modem sync • $remaining/${quota.wakeupsDailyLimit} left"
        }
    }

    private fun openNavigationIntent() {
        val lat = latestLatitude ?: return
        val lon = latestLongitude ?: return
        val geoUri = Uri.parse("geo:$lat,$lon?q=$lat,$lon(Hyundai+Tucson)")
        val googleMapsIntent = Intent(Intent.ACTION_VIEW, geoUri).apply {
            setPackage("com.google.android.apps.maps")
        }
        try {
            startActivity(googleMapsIntent)
        } catch (_: ActivityNotFoundException) {
            try {
                startActivity(Intent(Intent.ACTION_VIEW, geoUri))
            } catch (_: ActivityNotFoundException) {
                val webUri = Uri.parse("https://maps.google.com/?q=$lat,$lon")
                runCatching { startActivity(Intent(Intent.ACTION_VIEW, webUri)) }
                    .onFailure {
                        Toast.makeText(this, "No maps app installed", Toast.LENGTH_SHORT).show()
                    }
            }
        }
    }

    private fun showBanner(message: String, bannerColorRes: Int, showSpinner: Boolean) {
        val banner = binding.cardStatusBanner
        val wasHidden = banner.visibility != View.VISIBLE
        lastBannerFullMessage = message

        val tintColor = ContextCompat.getColor(this, bannerColorRes)
        val strokePx = (1.1f * resources.displayMetrics.density).roundToInt().coerceAtLeast(1)
        val bg = (banner.background?.mutate() as? GradientDrawable)
        bg?.setStroke(strokePx, tintColor)

        binding.progressCommand.visibility = if (showSpinner) View.VISIBLE else View.GONE
        binding.ivHudBadgeIcon.visibility = if (showSpinner) View.GONE else View.VISIBLE
        binding.ivHudBadgeIcon.setColorFilter(tintColor)
        binding.tvStatusBanner.text = message
        binding.tvStatusBanner.setTextColor(ContextCompat.getColor(this, R.color.text_primary))

        if (wasHidden) {
            banner.animate().cancel()
            banner.alpha = 0f
            banner.scaleX = 0.88f
            banner.scaleY = 0.88f
            banner.visibility = View.VISIBLE
            banner.animate()
                .alpha(1f)
                .scaleX(1f)
                .scaleY(1f)
                .setDuration(220L)
                .setInterpolator(OvershootInterpolator(1.25f))
                .start()
        }
    }

    private fun hideBanner() {
        val banner = binding.cardStatusBanner
        if (banner.visibility != View.VISIBLE) return
        banner.animate().cancel()
        banner.animate()
            .alpha(0f)
            .scaleX(0.92f)
            .scaleY(0.92f)
            .setDuration(150L)
            .withEndAction {
                banner.visibility = View.GONE
                binding.progressCommand.visibility = View.GONE
                binding.ivHudBadgeIcon.visibility = View.GONE
                banner.alpha = 1f
                banner.scaleX = 1f
                banner.scaleY = 1f
            }
            .start()
    }

    private fun formatUpdatedLabel(isoTimestamp: String?): String {
        if (isoTimestamp.isNullOrBlank()) return "Updated --"
        return runCatching {
            val mins = Duration.between(Instant.parse(isoTimestamp), Instant.now()).toMinutes()
            when {
                mins < 1 -> "Updated just now"
                mins < 60 -> "Updated $mins min ago"
                mins < 1440 -> "Updated ${mins / 60}h ago"
                else -> "Updated ${mins / 1440}d ago"
            }
        }.getOrDefault("Updated --")
    }
}

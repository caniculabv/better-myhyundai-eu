package com.custom.hyundai.ui

import android.content.Intent
import android.content.res.Configuration
import android.graphics.Color
import android.os.Bundle
import android.view.View
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.core.view.updatePadding
import androidx.lifecycle.lifecycleScope
import com.custom.hyundai.BetterHyundaiApp
import com.custom.hyundai.R
import com.custom.hyundai.databinding.ActivityShareToCarBinding
import com.custom.hyundai.v2.ResolvedDestination
import com.custom.hyundai.v2.SharedLocationResolver
import kotlinx.coroutines.launch
import java.util.Locale
import kotlin.math.roundToInt

/**
 * Receives shared places / `geo:` links from Google Maps, Waze, or browsers and pushes
 * the resolved destination POI to the Hyundai Tucson head unit (`sendpoi`).
 */
class ShareToCarActivity : AppCompatActivity() {

    private lateinit var binding: ActivityShareToCarBinding
    private val app by lazy { application as BetterHyundaiApp }
    private val resolver = SharedLocationResolver()
    private var resolved: ResolvedDestination? = null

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
        binding = ActivityShareToCarBinding.inflate(layoutInflater)
        setContentView(binding.root)

        val dp14 = (14 * resources.displayMetrics.density).roundToInt()
        val dp18 = (18 * resources.displayMetrics.density).roundToInt()
        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { _, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            binding.shareRootContent.updatePadding(
                left = bars.left + dp18,
                top = bars.top + dp14,
                right = bars.right + dp18,
                bottom = bars.bottom + dp14,
            )
            insets
        }

        binding.btnBack.setOnClickListener { finish() }
        binding.btnSendToCar.setOnClickListener { sendResolvedPoi() }

        parseIncomingIntent(intent)
    }

    private fun parseIncomingIntent(incoming: Intent?) {
        if (incoming == null) {
            showError("No shared location provided.")
            return
        }
        val rawInput = when (incoming.action) {
            Intent.ACTION_VIEW -> incoming.dataString.orEmpty()
            Intent.ACTION_SEND -> incoming.getStringExtra(Intent.EXTRA_TEXT).orEmpty()
            else -> incoming.dataString ?: incoming.getStringExtra(Intent.EXTRA_TEXT).orEmpty()
        }
        val subject = incoming.getStringExtra(Intent.EXTRA_SUBJECT)

        binding.progressShare.visibility = View.VISIBLE
        lifecycleScope.launch {
            val dest = resolver.resolve(this@ShareToCarActivity, rawInput, subject)
            binding.progressShare.visibility = View.GONE
            if (dest == null) {
                binding.tvSharePlaceName.text = "Unable to extract coordinates"
                binding.tvShareCoords.text = rawInput.take(120)
                showError("Share a Google Maps pin, Waze link, or address.")
                return@launch
            }
            resolved = dest
            binding.tvSharePlaceName.text = dest.name
            binding.tvShareCoords.text = String.format(
                Locale.US,
                "%.5f, %.5f%s",
                dest.latitude,
                dest.longitude,
                dest.address?.let { "\n$it" }.orEmpty(),
            )
            binding.btnSendToCar.isEnabled = app.credentialStore.hasRefreshToken()
            if (!app.credentialStore.hasRefreshToken()) {
                showError("Sign in inside Better Hyundai Settings first.")
            }
        }
    }

    private fun sendResolvedPoi() {
        val dest = resolved ?: return
        binding.btnSendToCar.isEnabled = false
        binding.progressShare.visibility = View.VISIBLE
        binding.tvShareStatus.visibility = View.VISIBLE
        binding.tvShareStatus.setTextColor(ContextCompat.getColor(this, R.color.sky_cyan))
        binding.tvShareStatus.text = "Sending destination to Tucson..."

        lifecycleScope.launch {
            runCatching {
                app.telematicsRepository.sendPoiToVehicle(
                    name = dest.name,
                    latitude = dest.latitude,
                    longitude = dest.longitude,
                    address = dest.address,
                )
            }.onSuccess {
                binding.progressShare.visibility = View.GONE
                binding.tvShareStatus.setTextColor(ContextCompat.getColor(this@ShareToCarActivity, R.color.sky_cyan))
                binding.tvShareStatus.text = "Destination queued for Tucson navigation."
                binding.btnSendToCar.isEnabled = true
            }.onFailure { err ->
                binding.progressShare.visibility = View.GONE
                binding.btnSendToCar.isEnabled = true
                showError("Send failed: ${err.message}")
            }
        }
    }

    private fun showError(msg: String) {
        binding.tvShareStatus.visibility = View.VISIBLE
        binding.tvShareStatus.setTextColor(ContextCompat.getColor(this, R.color.status_danger))
        binding.tvShareStatus.text = msg
    }
}

package com.custom.hyundai.ui

import android.content.res.Configuration
import android.graphics.Color
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.core.view.updatePadding
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.custom.hyundai.BetterHyundaiApp
import com.custom.hyundai.R
import com.custom.hyundai.databinding.ActivityTripsBinding
import com.custom.hyundai.domain.TripEntry
import kotlinx.coroutines.launch
import java.time.LocalDate
import java.time.YearMonth
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.roundToInt

/**
 * Displays cached daily and monthly trip statistics from `/ccs2/drivinghistory` (or `/tripinfo`)
 * with zero vehicle wake-ups.
 */
class TripsActivity : AppCompatActivity() {

    private lateinit var binding: ActivityTripsBinding
    private val app by lazy { application as BetterHyundaiApp }
    private var selectedMonth: YearMonth = YearMonth.now()
    private val adapter = TripsAdapter()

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
        binding = ActivityTripsBinding.inflate(layoutInflater)
        setContentView(binding.root)

        val dp8 = (8 * resources.displayMetrics.density).roundToInt()
        val dp14 = (14 * resources.displayMetrics.density).roundToInt()
        val dp18 = (18 * resources.displayMetrics.density).roundToInt()
        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { _, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            binding.tripsHeader.updatePadding(top = bars.top + dp8)
            binding.tripsRootContent.updatePadding(
                left = bars.left + dp18,
                right = bars.right + dp18,
                bottom = bars.bottom + dp14,
            )
            insets
        }

        binding.btnBack.setOnClickListener { finish() }
        binding.rvTrips.layoutManager = LinearLayoutManager(this)
        binding.rvTrips.adapter = adapter

        binding.btnPrevMonth.setOnClickListener {
            selectedMonth = selectedMonth.minusMonths(1)
            loadTrips()
        }
        binding.btnNextMonth.setOnClickListener {
            val next = selectedMonth.plusMonths(1)
            if (!next.isAfter(YearMonth.now())) {
                selectedMonth = next
                loadTrips()
            }
        }

        loadTrips()
    }

    private fun loadTrips() {
        val monthFormatter = DateTimeFormatter.ofPattern("MMMM yyyy", Locale.getDefault())
        binding.tvMonthLabel.text = selectedMonth.format(monthFormatter)
        binding.btnNextMonth.isEnabled = selectedMonth.isBefore(YearMonth.now())

        if (!app.credentialStore.hasRefreshToken()) {
            binding.tvTripsEmpty.visibility = View.VISIBLE
            binding.tvTripsEmpty.text = "Sign in inside Settings to load cached trip history."
            return
        }

        val ymWire = selectedMonth.format(DateTimeFormatter.ofPattern("yyyyMM", Locale.US))
        val dayWire = if (selectedMonth == YearMonth.now()) {
            LocalDate.now().format(DateTimeFormatter.ofPattern("yyyyMMdd", Locale.US))
        } else {
            selectedMonth.atEndOfMonth().format(DateTimeFormatter.ofPattern("yyyyMMdd", Locale.US))
        }

        binding.progressTrips.visibility = View.VISIBLE
        binding.tvTripsEmpty.visibility = View.GONE

        lifecycleScope.launch {
            runCatching {
                app.telematicsRepository.getDrivingHistory(
                    yearMonth = ymWire,
                    dayYyyyMmDd = dayWire,
                )
            }.onSuccess { summary ->
                binding.progressTrips.visibility = View.GONE
                binding.tvMonthlyKm.text = String.format(Locale.US, "%.1f km", summary.totalDistanceKm)
                val hrs = summary.totalDriveMinutes / 60
                val mins = summary.totalDriveMinutes % 60
                binding.tvMonthlyTime.text = if (hrs > 0) "${hrs}h ${mins}m" else "${mins}m"
                val avgStr = summary.avgSpeedKmh?.let { "${it.roundToInt()}" } ?: "--"
                val maxStr = summary.maxSpeedKmh?.let { "${it.roundToInt()}" } ?: "--"
                binding.tvMonthlyAvgSpeed.text = "$avgStr / $maxStr km/h"

                adapter.submit(summary.dailyTrips)
                binding.tvTripsEmpty.visibility = if (summary.dailyTrips.isEmpty()) View.VISIBLE else View.GONE
            }.onFailure { err ->
                binding.progressTrips.visibility = View.GONE
                binding.tvTripsEmpty.visibility = View.VISIBLE
                binding.tvTripsEmpty.text = "Unable to load cached driving history: ${err.message}"
                adapter.submit(emptyList())
            }
        }
    }

    private class TripsAdapter : RecyclerView.Adapter<TripsAdapter.VH>() {
        private var items: List<TripEntry> = emptyList()

        fun submit(list: List<TripEntry>) {
            items = list
            notifyDataSetChanged()
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val view = LayoutInflater.from(parent.context)
                .inflate(R.layout.item_trip_entry, parent, false)
            return VH(view)
        }

        override fun onBindViewHolder(holder: VH, position: Int) = holder.bind(items[position])
        override fun getItemCount(): Int = items.size

        class VH(itemView: View) : RecyclerView.ViewHolder(itemView) {
            private val tvDate: TextView = itemView.findViewById(R.id.tvTripDate)
            private val tvSub: TextView = itemView.findViewById(R.id.tvTripSub)
            private val tvDist: TextView = itemView.findViewById(R.id.tvTripDist)

            fun bind(item: TripEntry) {
                val timeRange = listOfNotNull(item.startTime, item.endTime)
                    .joinToString("–")
                    .takeIf { it.isNotBlank() }
                tvDate.text = if (timeRange != null) "${item.date} • $timeRange" else item.date
                val avg = item.avgSpeedKmh?.let { "Avg ${it.roundToInt()} km/h" }
                val max = item.maxSpeedKmh?.let { "Max ${it.roundToInt()} km/h" }
                tvSub.text = listOfNotNull("${item.durationMin} min", avg, max).joinToString(" • ")
                tvDist.text = String.format(Locale.US, "%.1f km", item.distanceKm)
            }
        }
    }
}

package com.tracker.app

import android.Manifest
import android.animation.AnimatorSet
import android.animation.ObjectAnimator
import android.app.AlertDialog
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.text.InputType
import android.view.View
import android.view.animation.DecelerateInterpolator
import android.widget.EditText
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.google.android.material.button.MaterialButton

class MainActivity : AppCompatActivity() {

    private var totalRangeKm = DEFAULT_RANGE_KM
    private var trackingService: TrackingService? = null
    private var serviceBound = false
    private var lastProgress = 100
    private lateinit var sharedPreferences: SharedPreferences

    private lateinit var heroPanel: View
    private lateinit var tvDistance: TextView
    private lateinit var tvPercent: TextView
    private lateinit var tvTime: TextView
    private lateinit var tvSpeed: TextView
    private lateinit var tvAvgSpeed: TextView
    private lateinit var tvStatus: TextView
    private lateinit var tvDriven: TextView
    private lateinit var tvRange: TextView
    private lateinit var tvGps: TextView
    private lateinit var tvAccuracy: TextView
    private lateinit var progressBattery: ProgressBar
    private lateinit var btnStart: MaterialButton
    private lateinit var btnPause: MaterialButton
    private lateinit var btnStop: MaterialButton

    private val uiHandler = Handler(Looper.getMainLooper())
    private val tickRunnable = object : Runnable {
        override fun run() {
            trackingService?.let { renderStats(it.getStats()) }
            uiHandler.postDelayed(this, 1000L)
        }
    }

    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            try {
                val binder = service as TrackingService.LocalBinder
                trackingService = binder.getService()
                serviceBound = true
                trackingService?.onUpdated = { stats ->
                    runOnUiThread { renderStats(stats) }
                }
                renderStats(trackingService!!.getStats())
                uiHandler.post(tickRunnable)
            } catch (e: Exception) {
                Toast.makeText(this@MainActivity, "Ошибка подключения: ${e.message}", Toast.LENGTH_LONG).show()
            }
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            serviceBound = false
            trackingService = null
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContentView(R.layout.activity_main)

        ViewCompat.setOnApplyWindowInsetsListener(findViewById(android.R.id.content)) { view, insets ->
            val systemBars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            view.setPadding(systemBars.left, systemBars.top, systemBars.right, systemBars.bottom)
            insets
        }

        sharedPreferences = getSharedPreferences(TrackingService.PREFS_NAME, MODE_PRIVATE)
        totalRangeKm = sharedPreferences.getFloat(KEY_TOTAL_RANGE_KM, DEFAULT_RANGE_KM.toFloat()).toDouble()

        heroPanel = findViewById(R.id.heroPanel)
        tvDistance = findViewById(R.id.tvDistance)
        tvPercent = findViewById(R.id.tvPercent)
        tvTime = findViewById(R.id.tvTime)
        tvSpeed = findViewById(R.id.tvSpeed)
        tvAvgSpeed = findViewById(R.id.tvAvgSpeed)
        tvStatus = findViewById(R.id.tvStatus)
        tvDriven = findViewById(R.id.tvDriven)
        tvRange = findViewById(R.id.tvRange)
        tvGps = findViewById(R.id.tvGps)
        tvAccuracy = findViewById(R.id.tvAccuracy)
        progressBattery = findViewById(R.id.progressBattery)
        btnStart = findViewById(R.id.btnStart)
        btnPause = findViewById(R.id.btnPause)
        btnStop = findViewById(R.id.btnStop)

        renderSavedStats()

        btnStart.setOnClickListener {
            checkPermissionsAndStart()
        }
        btnPause.setOnClickListener { togglePause() }
        btnStop.setOnClickListener { stopTracking() }

        tvRange.setOnClickListener { showRangeDialog() }
        tvDistance.setOnLongClickListener {
            showRangeDialog()
            true
        }
    }

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { permissions ->
        val fineLocationGranted = permissions[Manifest.permission.ACCESS_FINE_LOCATION] ?: false
        val coarseLocationGranted = permissions[Manifest.permission.ACCESS_COARSE_LOCATION] ?: false

        if (fineLocationGranted || coarseLocationGranted) {
            startTrackingService()
        } else {
            Toast.makeText(this, "Разреши геолокацию, иначе поездку не посчитать", Toast.LENGTH_LONG).show()
        }
    }

    override fun onStart() {
        super.onStart()
        Intent(this, TrackingService::class.java).also { intent ->
            bindService(intent, serviceConnection, Context.BIND_AUTO_CREATE)
        }
    }

    override fun onStop() {
        super.onStop()
        uiHandler.removeCallbacks(tickRunnable)
        trackingService?.onUpdated = null
        if (serviceBound) {
            unbindService(serviceConnection)
            serviceBound = false
        }
    }

    private fun checkPermissionsAndStart() {
        val fineLocation = ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION)
        val coarseLocation = ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_COARSE_LOCATION)

        if (fineLocation == PackageManager.PERMISSION_GRANTED || coarseLocation == PackageManager.PERMISSION_GRANTED) {
            startTrackingService()
            return
        }

        val permissions = mutableListOf(
            Manifest.permission.ACCESS_FINE_LOCATION,
            Manifest.permission.ACCESS_COARSE_LOCATION
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            permissions += Manifest.permission.POST_NOTIFICATIONS
        }
        permissionLauncher.launch(permissions.toTypedArray())
    }

    private fun startTrackingService() {
        ContextCompat.startForegroundService(this, Intent(this, TrackingService::class.java))
        playStartAnimation()
        Toast.makeText(this, "Поездка запущена, ищу GPS", Toast.LENGTH_SHORT).show()
    }

    private fun togglePause() {
        val service = trackingService ?: run {
            Toast.makeText(this, "Сначала нажми старт", Toast.LENGTH_SHORT).show()
            return
        }

        val stats = service.getStats()
        if (stats.isPaused) {
            checkPermissionsAndStart()
        } else {
            service.pauseTracking()
            Toast.makeText(this, "Пауза включена", Toast.LENGTH_SHORT).show()
        }
    }

    private fun stopTracking() {
        trackingService?.onUpdated = null
        trackingService?.resetAll()
        stopService(Intent(this, TrackingService::class.java))
        renderStats(emptyStats())
        Toast.makeText(this, "Поездка сброшена", Toast.LENGTH_SHORT).show()
    }

    private fun showRangeDialog() {
        val input = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
            setText(totalRangeKm.toString())
            selectAll()
        }

        AlertDialog.Builder(this)
            .setTitle("Полный запас хода, км")
            .setMessage("По умолчанию 90 км = 100% заряда.")
            .setView(input)
            .setPositiveButton("Сохранить") { _, _ ->
                val value = input.text.toString().replace(',', '.').toDoubleOrNull()
                if (value != null && value > 0.0) {
                    totalRangeKm = value
                    sharedPreferences.edit().putFloat(KEY_TOTAL_RANGE_KM, value.toFloat()).apply()
                    trackingService?.let { renderStats(it.getStats()) } ?: renderSavedStats()
                } else {
                    Toast.makeText(this, "Введи число больше нуля", Toast.LENGTH_SHORT).show()
                }
            }
            .setNegativeButton("Отмена", null)
            .show()
    }

    private fun renderSavedStats() {
        val savedKm = sharedPreferences.getFloat(TrackingService.KEY_DISTANCE, 0f) / 1000.0
        val savedTimeMs = sharedPreferences.getLong(TrackingService.KEY_TIME_MS, 0L)
        val savedPaused = sharedPreferences.getBoolean(TrackingService.KEY_IS_PAUSED, true)
        renderStats(
            TrackingService.Stats(
                distanceKm = savedKm,
                elapsedMs = savedTimeMs,
                avgSpeedKmh = 0.0,
                currentSpeedKmh = 0.0,
                isTracking = false,
                isPaused = savedPaused,
                locationStatus = "Готово",
                accuracyMeters = 0f,
                provider = "нет сигнала"
            )
        )
    }

    private fun renderStats(stats: TrackingService.Stats) {
        val remaining = (totalRangeKm - stats.distanceKm).coerceAtLeast(0.0)
        val percent = ((remaining / totalRangeKm) * 100).toInt().coerceIn(0, 100)

        tvPercent.text = "$percent%"
        tvDistance.text = "%.1f км".format(remaining)
        tvDriven.text = "%.2f км".format(stats.distanceKm)
        tvRange.text = "Полный заряд: %.0f км".format(totalRangeKm)
        tvSpeed.text = "%.1f".format(stats.currentSpeedKmh)
        tvAvgSpeed.text = "%.1f км/ч".format(stats.avgSpeedKmh)
        tvTime.text = formatTime(stats.elapsedMs)
        tvGps.text = stats.locationStatus
        tvAccuracy.text = if (stats.accuracyMeters > 0f) {
            "${stats.provider} · точность ${stats.accuracyMeters.toInt()} м"
        } else {
            stats.provider
        }

        tvStatus.text = when {
            stats.isTracking && stats.isPaused -> "Пауза"
            stats.isTracking -> "Активно"
            else -> "Готово"
        }

        btnStart.text = if (stats.isTracking && stats.isPaused) "Продолжить" else "Старт"
        btnPause.text = if (stats.isPaused) "Пауза" else "Пауза"
        btnPause.isEnabled = stats.isTracking && !stats.isPaused

        animateProgress(percent)
    }

    private fun animateProgress(percent: Int) {
        if (progressBattery.progress == percent && lastProgress == percent) return
        ObjectAnimator.ofInt(progressBattery, "progress", lastProgress, percent).apply {
            duration = 450L
            interpolator = DecelerateInterpolator()
            start()
        }
        lastProgress = percent
    }

    private fun playStartAnimation() {
        val scaleX = ObjectAnimator.ofFloat(heroPanel, View.SCALE_X, 0.96f, 1f)
        val scaleY = ObjectAnimator.ofFloat(heroPanel, View.SCALE_Y, 0.96f, 1f)
        val alpha = ObjectAnimator.ofFloat(heroPanel, View.ALPHA, 0.72f, 1f)
        AnimatorSet().apply {
            playTogether(scaleX, scaleY, alpha)
            duration = 360L
            interpolator = DecelerateInterpolator()
            start()
        }
    }

    private fun formatTime(ms: Long): String {
        val totalSec = ms / 1000
        val h = totalSec / 3600
        val m = (totalSec % 3600) / 60
        val s = totalSec % 60
        return if (h > 0) "%d:%02d:%02d".format(h, m, s) else "%02d:%02d".format(m, s)
    }

    private fun emptyStats(): TrackingService.Stats {
        return TrackingService.Stats(
            distanceKm = 0.0,
            elapsedMs = 0L,
            avgSpeedKmh = 0.0,
            currentSpeedKmh = 0.0,
            isTracking = false,
            isPaused = true,
            locationStatus = "Готово",
            accuracyMeters = 0f,
            provider = "нет сигнала"
        )
    }

    companion object {
        private const val DEFAULT_RANGE_KM = 90.0
        private const val KEY_TOTAL_RANGE_KM = "total_distance_km"
    }
}

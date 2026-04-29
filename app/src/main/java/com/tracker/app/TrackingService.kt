package com.tracker.app

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Binder
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.google.android.gms.location.FusedLocationProviderClient
import com.google.android.gms.location.LocationCallback
import com.google.android.gms.location.LocationRequest
import com.google.android.gms.location.LocationResult
import com.google.android.gms.location.LocationServices
import com.google.android.gms.location.Priority

class TrackingService : Service() {

    private lateinit var fusedLocationClient: FusedLocationProviderClient
    private lateinit var locationManager: LocationManager
    private lateinit var fusedCallback: LocationCallback
    private lateinit var systemLocationListener: LocationListener
    private lateinit var sharedPreferences: SharedPreferences

    private val binder = LocalBinder()

    private var lastLocation: Location? = null
    private var totalDistanceMeters = 0.0
    private var startElapsedRealtimeMs = 0L
    private var accumulatedTimeMs = 0L
    private var currentSpeedKmh = 0.0
    private var lastAccuracyMeters = 0f
    private var lastProvider = "нет сигнала"
    private var locationStatus = "Готово"
    private var lastNotificationUpdateMs = 0L
    private var isTracking = false
    private var isPaused = true
    private var wakeLock: PowerManager.WakeLock? = null
    private var notification: Notification? = null

    var onUpdated: ((Stats) -> Unit)? = null

    data class Stats(
        val distanceKm: Double,
        val elapsedMs: Long,
        val avgSpeedKmh: Double,
        val currentSpeedKmh: Double,
        val isTracking: Boolean,
        val isPaused: Boolean,
        val locationStatus: String,
        val accuracyMeters: Float,
        val provider: String
    )

    companion object {
        const val CHANNEL_ID = "tracking_channel"
        const val NOTIFICATION_ID = 1
        const val PREFS_NAME = "tracking_prefs"
        const val KEY_DISTANCE = "total_distance_meters"
        const val KEY_TIME_MS = "total_time_ms"
        const val KEY_IS_PAUSED = "is_paused"

        private const val MIN_ACCURACY_METERS = 65f
        private const val MIN_DISTANCE_METERS = 1.0f
        private const val MIN_MOVING_SPEED_KMH = 1.0
        private const val MAX_REASONABLE_SPEED_KMH = 120.0
        private const val LOCATION_INTERVAL_MS = 1000L
        private const val NOTIFICATION_UPDATE_INTERVAL_MS = 1500L
    }

    inner class LocalBinder : Binder() {
        fun getService(): TrackingService = this@TrackingService
    }

    override fun onCreate() {
        super.onCreate()
        fusedLocationClient = LocationServices.getFusedLocationProviderClient(this)
        locationManager = getSystemService(LocationManager::class.java)
        sharedPreferences = getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
        totalDistanceMeters = sharedPreferences.getFloat(KEY_DISTANCE, 0f).toDouble()
        accumulatedTimeMs = sharedPreferences.getLong(KEY_TIME_MS, 0L)
        isPaused = sharedPreferences.getBoolean(KEY_IS_PAUSED, true)
        createNotificationChannel()
        setupCallbacks()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        try {
            ensureForeground()
            resumeTracking()
        } catch (e: Exception) {
            Log.e("TrackingService", "Start failed: ${e.message}", e)
            locationStatus = "Ошибка запуска GPS"
            emitStats()
            stopSelf()
        }
        return START_STICKY
    }

    private fun setupCallbacks() {
        fusedCallback = object : LocationCallback() {
            override fun onLocationResult(result: LocationResult) {
                result.locations.forEach { processLocation(it, "Google GPS") }
            }
        }

        systemLocationListener = object : LocationListener {
            override fun onLocationChanged(location: Location) {
                processLocation(location, location.provider ?: "GPS")
            }

            override fun onProviderEnabled(provider: String) {
                locationStatus = "Сигнал найден"
                emitStats()
            }

            override fun onProviderDisabled(provider: String) {
                locationStatus = "Включи геолокацию"
                emitStats()
            }

            @Deprecated("Deprecated in Android SDK")
            override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) = Unit
        }
    }

    private fun processLocation(location: Location, providerName: String) {
        if (isPaused || !hasLocationPermission()) return

        if (!location.hasAccuracy()) {
            locationStatus = "Жду точный сигнал"
            emitStats()
            return
        }

        lastAccuracyMeters = location.accuracy
        lastProvider = providerName

        if (location.accuracy > MIN_ACCURACY_METERS) {
            locationStatus = "Слабый GPS: ${location.accuracy.toInt()} м"
            currentSpeedKmh = 0.0
            emitStats()
            return
        }

        val previous = lastLocation
        if (previous == null) {
            lastLocation = location
            locationStatus = "Сигнал найден"
            currentSpeedKmh = speedFromLocation(location)
            emitStats()
            maybeUpdateNotification(force = true)
            return
        }

        val distanceMeters = previous.distanceTo(location)
        val deltaMs = (location.elapsedRealtimeNanos - previous.elapsedRealtimeNanos) / 1_000_000L
        if (deltaMs <= 0L) return

        val segmentSpeedKmh = (distanceMeters / (deltaMs / 1000.0)) * 3.6
        currentSpeedKmh = speedFromLocation(location).takeIf { it > 0.0 } ?: segmentSpeedKmh

        val looksLikeRealMovement =
            distanceMeters >= MIN_DISTANCE_METERS &&
                currentSpeedKmh >= MIN_MOVING_SPEED_KMH &&
                segmentSpeedKmh <= MAX_REASONABLE_SPEED_KMH

        if (looksLikeRealMovement) {
            totalDistanceMeters += distanceMeters
            lastLocation = location
            locationStatus = "Отслеживание активно"
            persist()
            emitStats()
            maybeUpdateNotification()
        } else {
            lastLocation = location
            locationStatus = "Сигнал есть, движения нет"
            emitStats()
        }
    }

    private fun speedFromLocation(location: Location): Double {
        return if (location.hasSpeed()) (location.speed * 3.6).toDouble() else 0.0
    }

    private fun startLocationUpdates() {
        if (!hasLocationPermission()) {
            locationStatus = "Нет разрешения на геолокацию"
            emitStats()
            return
        }

        locationStatus = "Ищу GPS..."

        val request = LocationRequest.Builder(Priority.PRIORITY_HIGH_ACCURACY, LOCATION_INTERVAL_MS).apply {
            setMinUpdateIntervalMillis(500L)
            setMinUpdateDistanceMeters(0f)
            setWaitForAccurateLocation(false)
        }.build()

        try {
            fusedLocationClient.requestLocationUpdates(request, fusedCallback, Looper.getMainLooper())
            requestSystemProvider(LocationManager.GPS_PROVIDER)
            requestSystemProvider(LocationManager.NETWORK_PROVIDER)
            fusedLocationClient.lastLocation.addOnSuccessListener { location ->
                if (location != null) processLocation(location, "Последняя точка")
            }
        } catch (e: SecurityException) {
            Log.e("TrackingService", "Location permission denied: ${e.message}", e)
            locationStatus = "Нет разрешения на геолокацию"
            emitStats()
            stopSelf()
        } catch (e: Exception) {
            Log.e("TrackingService", "Location update failed: ${e.message}", e)
            locationStatus = "Ошибка GPS"
            emitStats()
        }
    }

    private fun requestSystemProvider(provider: String) {
        if (!locationManager.isProviderEnabled(provider)) return
        locationManager.requestLocationUpdates(
            provider,
            LOCATION_INTERVAL_MS,
            0f,
            systemLocationListener,
            Looper.getMainLooper()
        )
    }

    fun pauseTracking() {
        if (isPaused) return

        accumulatedTimeMs = currentElapsedMs()
        startElapsedRealtimeMs = 0L
        isPaused = true
        currentSpeedKmh = 0.0
        lastLocation = null
        locationStatus = "Пауза"
        stopLocationUpdates()
        releaseWakeLock()
        persist()
        emitStats()
        maybeUpdateNotification(force = true)
    }

    fun resumeTracking() {
        if (isTracking && !isPaused) return

        isTracking = true
        isPaused = false
        startElapsedRealtimeMs = SystemClock.elapsedRealtime()
        lastLocation = null
        currentSpeedKmh = 0.0
        acquireWakeLock()
        persist()
        startLocationUpdates()
        emitStats()
        maybeUpdateNotification(force = true)
    }

    fun resetAll() {
        totalDistanceMeters = 0.0
        accumulatedTimeMs = 0L
        startElapsedRealtimeMs = 0L
        currentSpeedKmh = 0.0
        isTracking = false
        isPaused = true
        lastLocation = null
        locationStatus = "Готово"
        stopLocationUpdates()
        releaseWakeLock()
        sharedPreferences.edit()
            .putFloat(KEY_DISTANCE, 0f)
            .putLong(KEY_TIME_MS, 0L)
            .putBoolean(KEY_IS_PAUSED, true)
            .apply()
        emitStats()
        maybeUpdateNotification(force = true)
    }

    fun getStats(): Stats {
        val km = totalDistanceMeters / 1000.0
        val elapsed = currentElapsedMs()
        return Stats(
            distanceKm = km,
            elapsedMs = elapsed,
            avgSpeedKmh = avgSpeedKmh(km, elapsed),
            currentSpeedKmh = if (isPaused) 0.0 else currentSpeedKmh.coerceAtLeast(0.0),
            isTracking = isTracking,
            isPaused = isPaused,
            locationStatus = locationStatus,
            accuracyMeters = lastAccuracyMeters,
            provider = lastProvider
        )
    }

    private fun hasLocationPermission(): Boolean {
        val fine = ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION)
        val coarse = ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_COARSE_LOCATION)
        return fine == PackageManager.PERMISSION_GRANTED || coarse == PackageManager.PERMISSION_GRANTED
    }

    private fun stopLocationUpdates() {
        try {
            fusedLocationClient.removeLocationUpdates(fusedCallback)
        } catch (_: Exception) {
        }
        try {
            locationManager.removeUpdates(systemLocationListener)
        } catch (_: Exception) {
        }
    }

    private fun acquireWakeLock() {
        if (wakeLock?.isHeld == true) return
        val powerManager = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = powerManager.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "DistanceTracker:tracking").apply {
            setReferenceCounted(false)
            acquire(6 * 60 * 60 * 1000L)
        }
    }

    private fun releaseWakeLock() {
        try {
            if (wakeLock?.isHeld == true) wakeLock?.release()
        } catch (_: Exception) {
        }
        wakeLock = null
    }

    private fun ensureForeground() {
        notification = createNotification()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(NOTIFICATION_ID, notification!!, ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION)
        } else {
            startForeground(NOTIFICATION_ID, notification!!)
        }
    }

    private fun createNotificationChannel() {
        val channel = NotificationChannel(CHANNEL_ID, "Трекер запаса хода", NotificationManager.IMPORTANCE_LOW).apply {
            description = "Отслеживает поездку, расстояние и остаток заряда"
            setShowBadge(false)
        }
        getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
    }

    private fun createNotification(): Notification {
        val intent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        val pendingIntent = PendingIntent.getActivity(
            this,
            0,
            intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val km = totalDistanceMeters / 1000.0
        val state = if (isPaused) "Пауза" else locationStatus

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("Запас хода")
            .setContentText("$state · %.2f км · %.1f км/ч".format(km, currentSpeedKmh))
            .setSmallIcon(R.drawable.ic_notification)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setContentIntent(pendingIntent)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .build()
    }

    private fun maybeUpdateNotification(force: Boolean = false) {
        val now = SystemClock.elapsedRealtime()
        if (!force && now - lastNotificationUpdateMs < NOTIFICATION_UPDATE_INTERVAL_MS) return
        lastNotificationUpdateMs = now
        notification = createNotification()
        getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, notification!!)
    }

    private fun persist() {
        sharedPreferences.edit()
            .putFloat(KEY_DISTANCE, totalDistanceMeters.toFloat())
            .putLong(KEY_TIME_MS, currentElapsedMs())
            .putBoolean(KEY_IS_PAUSED, isPaused)
            .apply()
    }

    private fun emitStats() {
        onUpdated?.invoke(getStats())
    }

    private fun currentElapsedMs(): Long {
        if (startElapsedRealtimeMs == 0L || isPaused) return accumulatedTimeMs
        return accumulatedTimeMs + (SystemClock.elapsedRealtime() - startElapsedRealtimeMs)
    }

    private fun avgSpeedKmh(km: Double, elapsedMs: Long): Double {
        if (elapsedMs <= 0L) return 0.0
        val hours = elapsedMs / 3_600_000.0
        return if (hours > 0.0) km / hours else 0.0
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        if (!isPaused && startElapsedRealtimeMs != 0L) {
            accumulatedTimeMs = currentElapsedMs()
            startElapsedRealtimeMs = 0L
            persist()
        }
        stopLocationUpdates()
        releaseWakeLock()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder = binder
}

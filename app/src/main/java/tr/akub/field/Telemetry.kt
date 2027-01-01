package tr.akub.field

import android.Manifest
import android.annotation.SuppressLint
import android.app.*
import android.content.*
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.ColorMatrixColorFilter
import android.graphics.Paint
import android.graphics.drawable.Icon
import android.hardware.*
import android.location.*
import android.net.*
import android.os.*
import android.view.Surface
import android.view.WindowManager
import com.google.android.gms.location.LocationCallback
import com.google.android.gms.location.LocationResult
import com.google.android.gms.location.LocationServices
import com.google.android.gms.location.Priority
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.*

fun Context.precise() =
    checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) ==
        PackageManager.PERMISSION_GRANTED

data class Fix(
    val p: Pos,
    val elapsed: Long,
    val accuracy: Float?,
    val vertical: Float?,
    val speed: Double?,
    val raw: Boolean,
    val bearing: Double? = null,
) {
    fun fresh() = SystemClock.elapsedRealtime() - elapsed in 0..15000
}

data class Compass(
    val magnetic: Double? = null,
    val pressure: Float? = null,
    val unreliable: Boolean = false,
)

class Telemetry(private val app: FieldApp) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    val refresh = MutableStateFlow(0)
    val sats = MutableStateFlow<Pair<Int, Int>?>(null)
    val online = MutableStateFlow(false)
    val enabled = MutableStateFlow(false)
    val recording = MutableStateFlow<String?>(null)
    val error = MutableStateFlow("")
    private val cm = app.getSystemService(ConnectivityManager::class.java)

    private fun connected() =
        !app.sync.meshOnly && cm.getNetworkCapabilities(cm.activeNetwork)
            ?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true

    @OptIn(ExperimentalCoroutinesApi::class)
    val fix =
        refresh
            .flatMapLatest { locations() }
            .stateIn(scope, SharingStarted.WhileSubscribed(2000, 0), null)

    @SuppressLint("MissingPermission")
    private fun locations() =
        callbackFlow<Fix?> {
            send(null)
            sats.value = null
            if (!app.precise()) {
                close()
                return@callbackFlow
            }
            val lm = app.getSystemService(LocationManager::class.java)
            val loop = Looper.getMainLooper()
            val fused =
                if(app.sync.meshOnly) null else runCatching { LocationServices.getFusedLocationProviderClient(app) }.getOrNull()
            var last = -1L
            fun accept(l: Location, raw: Boolean) {
                val t = l.elapsedRealtimeNanos / 1000000
                if (
                    t < last ||
                        (!raw && (!online.value || !connected())) ||
                        SystemClock.elapsedRealtime() - t !in 0..15000
                )
                    return
                last = t
                val point=Pos(l.latitude,l.longitude,l.altitude.takeIf { l.hasAltitude() },l.time)
                app.sync.rememberFix(point)
                trySend(
                    Fix(
                        point,
                        t,
                        l.accuracy.takeIf { l.hasAccuracy() },
                        l.verticalAccuracyMeters.takeIf { l.hasVerticalAccuracy() },
                        (l.speed * 3.6).takeIf { l.hasSpeed() },
                        raw,
                        l.bearing.toDouble().takeIf { l.hasBearing() },
                    )
                )
            }
            val listener =
                object : LocationListener {
                    override fun onLocationChanged(l: Location) = accept(l, true)

                    override fun onProviderDisabled(provider: String) {
                        enabled.value = false
                        sats.value = null
                        trySend(null)
                    }

                    override fun onProviderEnabled(provider: String) {
                        enabled.value = true
                    }

                    @Deprecated("Eski Android")
                    override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) =
                        Unit
                }
            val status =
                object : GnssStatus.Callback() {
                    override fun onSatelliteStatusChanged(s: GnssStatus) {
                        sats.value =
                            (0 until s.satelliteCount).count { s.usedInFix(it) } to s.satelliteCount
                    }

                    override fun onStopped() {
                        sats.value = null
                    }
                }
            val callback =
                object : LocationCallback() {
                    override fun onLocationResult(result: LocationResult) {
                        result.lastLocation?.let { accept(it, false) }
                    }
                }
            var active = false
            fun switchNetwork() {
                val next = connected()
                online.value = next
                if (next == active) return
                active = next
                if (next)
                    runCatching {
                        fused?.requestLocationUpdates(
                            com.google.android.gms.location.LocationRequest.Builder(
                                    Priority.PRIORITY_HIGH_ACCURACY,
                                    2000L,
                                )
                                .setMaxUpdateAgeMillis(0)
                                .build(),
                            callback,
                            loop,
                        )
                    }
                else {
                    fused?.removeLocationUpdates(callback)
                    trySend(null)
                }
            }
            val network =
                object : ConnectivityManager.NetworkCallback() {
                    override fun onCapabilitiesChanged(n: Network, c: NetworkCapabilities) =
                        switchNetwork()

                    override fun onLost(n: Network) = switchNetwork()
                }
            val handler = Handler(loop)
            cm.registerDefaultNetworkCallback(network, handler)
            switchNetwork()
            enabled.value = lm.isProviderEnabled(LocationManager.GPS_PROVIDER)
            runCatching {
                    lm.requestLocationUpdates(
                        LocationManager.GPS_PROVIDER,
                        1000L,
                        0f,
                        listener,
                        loop,
                    )
                }
                .onFailure { error.value = "GNSS alıcısı kullanılamıyor" }
            runCatching { lm.registerGnssStatusCallback(status, handler) }
            awaitClose {
                cm.unregisterNetworkCallback(network)
                lm.removeUpdates(listener)
                lm.unregisterGnssStatusCallback(status)
                fused?.removeLocationUpdates(callback)
            }
        }
}

@Suppress("DEPRECATION")
fun orientation(context: Context) =
    callbackFlow {
            val sm = context.getSystemService(SensorManager::class.java)
            val display = context.getSystemService(WindowManager::class.java).defaultDisplay
            var gravity: FloatArray? = null
            var field: FloatArray? = null
            var data = Compass()
            val listener =
                object : SensorEventListener {
                    override fun onAccuracyChanged(s: Sensor, accuracy: Int) {
                        if (s.type == Sensor.TYPE_MAGNETIC_FIELD)
                            data =
                                data.copy(
                                    unreliable =
                                        accuracy <= SensorManager.SENSOR_STATUS_ACCURACY_LOW
                                )
                    }

                    override fun onSensorChanged(e: SensorEvent) {
                        fun filter(old: FloatArray?) =
                            FloatArray(3) { i ->
                                old?.let { it[i] * 0.8f + e.values[i] * 0.2f } ?: e.values[i]
                            }
                        when (e.sensor.type) {
                            Sensor.TYPE_ACCELEROMETER -> gravity = filter(gravity)
                            Sensor.TYPE_MAGNETIC_FIELD -> field = filter(field)
                            Sensor.TYPE_PRESSURE -> data = data.copy(pressure = e.values[0])
                        }
                        val r = FloatArray(9)
                        var heading: Double? = null
                        if (
                            gravity != null &&
                                field != null &&
                                SensorManager.getRotationMatrix(r, null, gravity, field)
                        ) {
                            val axes =
                                when (display.rotation) {
                                    Surface.ROTATION_90 ->
                                        SensorManager.AXIS_Y to SensorManager.AXIS_MINUS_X
                                    Surface.ROTATION_180 ->
                                        SensorManager.AXIS_MINUS_X to SensorManager.AXIS_MINUS_Y
                                    Surface.ROTATION_270 ->
                                        SensorManager.AXIS_MINUS_Y to SensorManager.AXIS_X
                                    else -> SensorManager.AXIS_X to SensorManager.AXIS_Y
                                }
                            SensorManager.remapCoordinateSystem(r, axes.first, axes.second, r)
                            val angles = SensorManager.getOrientation(r, FloatArray(3))
                            if (kotlin.math.abs(angles[1]) < 1.35)
                                heading = wrap(Math.toDegrees(angles[0].toDouble()))
                        }
                        data = data.copy(magnetic = heading)
                        trySend(data)
                    }
                }
            listOf(Sensor.TYPE_ACCELEROMETER, Sensor.TYPE_MAGNETIC_FIELD, Sensor.TYPE_PRESSURE)
                .forEach {
                    sm.getDefaultSensor(it)?.let { s ->
                        sm.registerListener(listener, s, SensorManager.SENSOR_DELAY_UI)
                    }
                }
            awaitClose { sm.unregisterListener(listener) }
        }
        .conflate()

// Android tints small notification icons using only their alpha channel.
internal fun statusIcon(emblem: Bitmap): Icon {
    val mask = Bitmap.createBitmap(emblem.width, emblem.height, Bitmap.Config.ARGB_8888)
    val ink =
        Paint().apply {
            colorFilter =
                ColorMatrixColorFilter(
                    floatArrayOf(
                        0f,
                        0f,
                        0f,
                        0f,
                        255f,
                        0f,
                        0f,
                        0f,
                        0f,
                        255f,
                        0f,
                        0f,
                        0f,
                        0f,
                        255f,
                        0f,
                        -1.5f,
                        0f,
                        0f,
                        345f,
                    )
                )
        }
    Canvas(mask).drawBitmap(emblem, 0f, 0f, ink)
    return Icon.createWithBitmap(Bitmap.createScaledBitmap(mask, 96, 96, true))
}

class TrackService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val app
        get() = application as FieldApp

    override fun onBind(intent: Intent?) = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == "stop" || !precise()) {
            stopSelf()
            return START_NOT_STICKY
        }
        if (app.gps.recording.value != null) return START_NOT_STICKY
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel("track", "İz kaydı", NotificationManager.IMPORTANCE_LOW)
        )
        val open =
            PendingIntent.getActivity(
                this,
                0,
                Intent(this, MainActivity::class.java),
                PendingIntent.FLAG_IMMUTABLE,
            )
        val stop =
            PendingIntent.getService(
                this,
                1,
                Intent(this, TrackService::class.java).setAction("stop"),
                PendingIntent.FLAG_IMMUTABLE,
            )
        try {
            val emblem = BitmapFactory.decodeResource(resources, R.drawable.emblem)
            startForeground(
                12,
                Notification.Builder(this, "track")
                    .setSmallIcon(statusIcon(emblem))
                    .setLargeIcon(emblem)
                    .setContentTitle("MEB AKUB • İz kaydı açık")
                    .setContentText("Konum bekleniyor veya iz kaydediliyor")
                    .setOngoing(true)
                    .setContentIntent(open)
                    .addAction(Notification.Action.Builder(null, "Durdur", stop).build())
                    .build(),
            )
        } catch (e: RuntimeException) {
            app.gps.error.value = "İz kaydı başlatılamadı"
            stopSelf()
            return START_NOT_STICKY
        }
        val recordingRoom = app.sync.room.value
        val path = Path("İz • " + stamp(System.currentTimeMillis()))
        app.gps.recording.value = path.uid
        scope.launch {
            try {
                var previous: Fix? = null
                app.gps.fix.filterNotNull().collect { f ->
                    if (recordingRoom != app.sync.room.value) {
                        app.gps.error.value = "Oda değişti • İz kaydı durduruldu"
                        stopSelf()
                        return@collect
                    }
                    val old = previous
                    if (
                        f.fresh() &&
                            (old == null ||
                                (f.elapsed - old.elapsed >= 3000 && route(old.p, f.p).meters >= 3))
                    ) {
                        if (old == null)
                            app.sync.insert(Dataset(shapes = listOf(Shape(path, listOf(f.p)))), recordingRoom)
                        else app.dao.append(listOf(Vertex(path.uid, f.p)))
                        previous = f
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                app.gps.error.value = "İz yazılamadı • Depolamayı kontrol edin"
                stopSelf()
            }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        scope.cancel()
        app.gps.recording.value = null
        super.onDestroy()
    }
}

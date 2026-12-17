package tr.akub.field

import android.app.*
import android.content.Intent
import android.graphics.BitmapFactory
import android.os.SystemClock
import kotlinx.coroutines.*

class LocationSharingService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val app
        get() = application as FieldApp

    private val sync
        get() = app.sync

    private var session = ""

    override fun onBind(intent: Intent?) = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (
            intent?.action == "stop" || !precise() || !sync.configured || sync.room.value.isBlank()
        ) {
            sync.sharing.value = false
            stopSelf()
            return START_NOT_STICKY
        }
        if (session.isNotEmpty()) return START_NOT_STICKY
        session = sync.room.value
        try {
            val nm = getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(
                NotificationChannel("sharing", "Ekip konumu", NotificationManager.IMPORTANCE_LOW)
            )
            val stop =
                PendingIntent.getService(
                    this,
                    3,
                    Intent(this, LocationSharingService::class.java).setAction("stop"),
                    PendingIntent.FLAG_IMMUTABLE,
                )
            val open =
                PendingIntent.getActivity(
                    this,
                    4,
                    Intent(this, MainActivity::class.java),
                    PendingIntent.FLAG_IMMUTABLE,
                )
            val logo = BitmapFactory.decodeResource(resources, R.drawable.emblem)
            startForeground(
                301,
                Notification.Builder(this, "sharing")
                    .setSmallIcon(statusIcon(logo))
                    .setLargeIcon(logo)
                    .setContentTitle("MEB AKUB • Konum paylaşımı açık")
                    .setContentText("Güncel konum bağlantı olduğunda ekibe iletilir")
                    .setContentIntent(open)
                    .setOngoing(true)
                    .setVisibility(Notification.VISIBILITY_PRIVATE)
                    .addAction(Notification.Action.Builder(null, "Paylaşımı durdur", stop).build())
                    .build(),
            )
        } catch (e: RuntimeException) {
            app.gps.error.value = "Konum paylaşımı başlatılamadı"
            stopSelf()
            return START_NOT_STICKY
        }
        sync.sharing.value = true
        app.prefs.edit().putString("broadcastRoom", session).apply()
        scope.launch {
            var prev: Pos? = null
            var sent = 0L
            val collect = launch { app.gps.fix.collect {} }
            try {
                while (isActive && sync.sharing.value && sync.room.value == session && precise()) {
                    val fix = app.gps.fix.value
                    when {
                        !sync.online.value -> {
                            prev = null
                            sync.liveStatus.value = "Çevrimdışı • Gönderim bekliyor"
                        }
                        fix == null || !fix.fresh() ->
                            sync.liveStatus.value = "Güncel konum bekleniyor"
                        due(prev, fix.p, SystemClock.elapsedRealtime() - sent) -> {
                            if (
                                sync.broadcast(
                                    session,
                                    Broadcast(fix.p, fix.bearing, fix.accuracy, app.battery()),
                                )
                            ) {
                                sent = SystemClock.elapsedRealtime()
                                prev = fix.p
                                sync.liveStatus.value =
                                    "Son iletim • " + stamp(System.currentTimeMillis())
                            } else {
                                sync.liveStatus.value = "Bağlantı bekleniyor"
                                delay(4000)
                            }
                        }
                    }
                    delay(1000)
                }
            } finally {
                collect.cancel()
                stopSelf()
            }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        scope.cancel()
        if (session.isNotEmpty()) {
            sync.sharing.value = false
            sync.liveStatus.value = ""
            sync.requestRevoke(session)
        }
        super.onDestroy()
    }
}

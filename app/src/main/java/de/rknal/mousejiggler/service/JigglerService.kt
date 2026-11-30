package de.rknal.mousejiggler.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import de.rknal.mousejiggler.MainActivity
import de.rknal.mousejiggler.Pattern
import de.rknal.mousejiggler.R
import de.rknal.mousejiggler.JigglerSettings
import de.rknal.mousejiggler.SettingsRepo
import de.rknal.mousejiggler.bt.HidController
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.time.LocalTime
import kotlin.math.max
import kotlin.math.roundToInt
import kotlin.random.Random

class JigglerService : Service() {

    companion object {
        const val ACTION_START = "de.rknal.mousejiggler.START"
        const val ACTION_STOP = "de.rknal.mousejiggler.STOP"
        private const val CHANNEL_ID = "jiggler"
        private const val NOTIFICATION_ID = 1

        fun startIntent(context: Context) =
            Intent(context, JigglerService::class.java).setAction(ACTION_START)
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var job: Job? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private lateinit var repo: SettingsRepo
    private var lastNotificationText = ""

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        repo = SettingsRepo(this)
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "Mouse Jiggler", NotificationManager.IMPORTANCE_LOW)
        )
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopSelf()
            return START_NOT_STICKY
        }
        ServiceCompat.startForeground(
            this,
            NOTIFICATION_ID,
            buildNotification("Starte …"),
            ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE,
        )
        if (job?.isActive != true) {
            HidController.init(applicationContext)
            acquireWakeLock()
            JigglerState.reset()
            JigglerState.update { it.copy(running = true, message = "Startet …") }
            job = scope.launch { runLoop() }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        scope.cancel()
        releaseWakeLock()
        JigglerState.reset()
        super.onDestroy()
    }

    // ---------------------------------------------------------------- Hauptschleife

    private suspend fun runLoop() {
        val startSettings = repo.load()
        val startedAt = SystemClock.elapsedRealtime()
        val endAt = if (startSettings.durationMin > 0) startedAt + startSettings.durationMin * 60_000L else null

        while (scope.isActive) {
            val s = repo.load()

            if (endAt != null && SystemClock.elapsedRealtime() >= endAt) {
                publish("Zeitlimit erreicht – gestoppt")
                stopSelf()
                return
            }

            if (s.scheduleEnabled && !inSchedule(s)) {
                publish("Außerhalb des Zeitfensters (${s.startHour}–${s.endHour} Uhr)", endAt = endAt)
                delay(5_000)
                continue
            }

            if (!HidController.state.value.connected) {
                publish("Warte auf Bluetooth-Verbindung …", endAt = endAt)
                delay(1_000)
                continue
            }

            val ok = performMove(s)
            if (ok) JigglerState.update { it.copy(moveCount = it.moveCount + 1) }

            // Pause bis zur nächsten Bewegung
            val base = s.intervalSec * 1000L
            val total = if (s.randomizeInterval) (base * Random.nextDouble(0.6, 1.4)).toLong() else base
            val waitStart = SystemClock.elapsedRealtime()
            while (scope.isActive) {
                val left = total - (SystemClock.elapsedRealtime() - waitStart)
                if (left <= 0) break
                if (endAt != null && SystemClock.elapsedRealtime() >= endAt) break
                if (!HidController.state.value.connected) break
                publish("Aktiv", nextIn = ((left + 999) / 1000).toInt(), endAt = endAt)
                delay(minOf(left, 1_000L))
            }
        }
    }

    /** Führt ein Bewegungsmuster aus. Gibt false zurück, wenn das Senden fehlschlug. */
    private suspend fun performMove(s: JigglerSettings): Boolean {
        if (s.pattern == Pattern.SCROLL) {
            if (!HidController.sendMouse(0, 0, 0, 1)) return false
            delay(120)
            return HidController.sendMouse(0, 0, 0, -1)
        }

        var x = 0
        var y = 0
        val segSteps = if (s.pattern == Pattern.CIRCLE) max(1, s.stepsPerMove / 4) else max(1, s.stepsPerMove)
        for (target in MovePlanner.waypoints(s.pattern, s.distancePx)) {
            val fromX = x
            val fromY = y
            for (i in 1..segSteps) {
                val nx = fromX + ((target.x - fromX) * i / segSteps.toFloat()).roundToInt()
                val ny = fromY + ((target.y - fromY) * i / segSteps.toFloat()).roundToInt()
                val dx = nx - x
                val dy = ny - y
                if (dx != 0 || dy != 0) {
                    if (!HidController.sendMouse(0, dx, dy, 0)) return false
                    x = nx
                    y = ny
                }
                delay(s.stepDelayMs.toLong())
            }
        }
        return true
    }

    private fun inSchedule(s: JigglerSettings): Boolean {
        val h = LocalTime.now().hour
        return if (s.startHour <= s.endHour) h >= s.startHour && h < s.endHour
        else h >= s.startHour || h < s.endHour // Zeitfenster über Mitternacht
    }

    // ---------------------------------------------------------------- Status & Benachrichtigung

    private fun publish(message: String, nextIn: Int? = null, endAt: Long? = null) {
        val remaining = endAt?.let { max(0L, (it - SystemClock.elapsedRealtime()) / 1000).toInt() }
        JigglerState.update { it.copy(running = true, message = message, nextInSec = nextIn, remainingSec = remaining) }
        if (message != lastNotificationText) {
            lastNotificationText = message
            getSystemService(NotificationManager::class.java)
                .notify(NOTIFICATION_ID, buildNotification(message))
        }
    }

    private fun buildNotification(text: String): Notification {
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val stop = PendingIntent.getService(
            this, 1, Intent(this, JigglerService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle("Mouse Jiggler")
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(open)
            .addAction(0, "Stoppen", stop)
            .build()
    }

    private fun acquireWakeLock() {
        val pm = getSystemService(PowerManager::class.java)
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "MouseJiggler::loop").apply {
            setReferenceCounted(false)
            acquire()
        }
    }

    private fun releaseWakeLock() {
        wakeLock?.takeIf { it.isHeld }?.release()
        wakeLock = null
    }
}

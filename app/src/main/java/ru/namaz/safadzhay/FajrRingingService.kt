package ru.namaz.safadzhay

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.media.RingtoneManager
import android.os.Build
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import java.time.Instant
import java.time.format.DateTimeFormatter

class FajrRingingService : Service() {
    private var player: MediaPlayer? = null

    override fun onBind(intent: Intent?) = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val ring = intent?.let(Ring::read) ?: run {
            stopSelf(startId)
            return START_NOT_STICKY
        }
        // A diagnostic ring must never interrupt a scheduled one.
        if (active == ring || (ring.test && active?.test == false)) return START_NOT_STICKY
        active = ring
        val manager = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= 26) {
            manager.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "Будильник на Фаджр", NotificationManager.IMPORTANCE_HIGH).apply {
                    setSound(null, null)
                    lockscreenVisibility = NotificationCompat.VISIBILITY_PUBLIC
                }
            )
        }
        val screen = PendingIntent.getActivity(this, NOTIFICATION_ID, ring.screenIntent(this),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_alarm_on)
            .setContentTitle(if (ring.test) "Пробный звонок на Фаджр" else "Будильник на Фаджр")
            .setContentText("Откройте экран будильника, чтобы выключить звонок")
            .setCategory(NotificationCompat.CATEGORY_ALARM)
            .setPriority(NotificationCompat.PRIORITY_MAX)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setOngoing(true)
            .setContentIntent(screen)
            .apply { if (!ring.test) setFullScreenIntent(screen, true) }
            .build()
        startForeground(NOTIFICATION_ID, notification)
        play()
        return START_NOT_STICKY
    }

    private fun play() {
        player?.release()
        player = null
        val settings = FajrAlarmSettings.read(this)
        val attributes = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ALARM)
            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build()
        val candidates = listOf(settings.soundUri(), RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM)).distinct()
        for (uri in candidates) {
            val attempt = MediaPlayer()
            val started = runCatching {
                attempt.setAudioAttributes(attributes)
                attempt.setWakeMode(this, PowerManager.PARTIAL_WAKE_LOCK)
                attempt.setDataSource(this, uri)
                attempt.isLooping = true
                attempt.prepare()
                attempt.start()
            }.isSuccess
            if (started) {
                player = attempt
                return
            }
            attempt.release()
        }
        android.util.Log.w("FajrAlarm", "No playable system alarm tone")
    }

    override fun onDestroy() {
        player?.release()
        active = null
        super.onDestroy()
    }

    internal data class Ring(val millis: Long, val lead: Int, val test: Boolean) {
        fun screenIntent(context: Context) = Intent(context, FajrRingActivity::class.java)
            .putExtra(WHEN, millis).putExtra(LEAD, lead).putExtra(TEST, test)

        fun timeLabel(): String = DateTimeFormatter.ofPattern("HH:mm")
            .format(Instant.ofEpochMilli(millis).atZone(PrayerAlarmScheduler.zone))

        companion object {
            fun read(intent: Intent): Ring? {
                val millis = intent.getLongExtra(WHEN, 0)
                return if (millis > 0) Ring(millis, intent.getIntExtra(LEAD, 0),
                    intent.getBooleanExtra(TEST, false)) else null
            }
        }
    }

    companion object {
        internal const val CHANNEL_ID = "fajr_alarm"
        private const val NOTIFICATION_ID = 8302
        private const val WHEN = "ring_when"
        private const val LEAD = "ring_lead"
        private const val TEST = "ring_test"
        internal var active: Ring? = null
            private set

        internal fun intent(context: Context, millis: Long, lead: Int, test: Boolean) =
            Intent(context, FajrRingingService::class.java)
                .putExtra(WHEN, millis).putExtra(LEAD, lead).putExtra(TEST, test)
    }
}

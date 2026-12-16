package tw.geowifi.launcher.monitor

import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.MediaPlayer
import android.media.RingtoneManager
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import tw.geowifi.launcher.R
import tw.geowifi.launcher.RingingActivity
import tw.geowifi.launcher.core.rule.RingDuration
import tw.geowifi.launcher.core.rule.RuleAction

object AlarmRinger {
    const val actionStop = "tw.geowifi.launcher.STOP_RING"
    private const val notificationId = 42_001
    private val lock = Any()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var player: MediaPlayer? = null
    private var vibrator: Vibrator? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var stopJob: Job? = null
    private var focusRequest: android.media.AudioFocusRequest? = null
    private var restoreFilter: Int? = null
    private var restoreAlarmVolume: Int? = null
    private var session = 0
    var onStopped: (() -> Unit)? = null

    fun start(context: Context, ruleName: String, ring: RuleAction.Ring) {
        val app = context.applicationContext
        val mine = synchronized(lock) {
            session += 1
            session
        }
        scope.launch {
            synchronized(lock) {
                if (mine != session) return@launch
                startLocked(app, ruleName, ring)
            }
        }
    }

    private fun startLocked(app: Context, ruleName: String, ring: RuleAction.Ring) {
        synchronized(lock) {
            stopLocked(app, notify = false)
            val attributes = AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_ALARM)
                .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                .build()
            val volume = ring.volumePercent.coerceIn(0, 100) / 100f
            raiseAlarmStreamIfSilent(app, ring.volumePercent)
            relaxDoNotDisturb(app)
            val media = MediaPlayer()
            try {
                val uri = ring.soundUri.takeIf { it.isNotBlank() }?.let(Uri::parse)
                    ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM)
                media.setAudioAttributes(attributes)
                media.setDataSource(app, uri)
                media.isLooping = true
                media.setVolume(volume, volume)
                media.prepare()
                requestFocus(app, attributes)
                media.start()
                player = media
            } catch (_: Exception) {
                media.release()
            }
            if (ring.vibrate) startVibration(app, ring.duration)
            acquireWakeLock(app)
            showNotification(app, ruleName, ring.duration == RingDuration.UNTIL_DISMISSED)
            val millis = timedMillis(ring.duration)
            if (millis > 0) {
                stopJob = scope.launch {
                    delay(millis)
                    stop(app)
                }
            }
        }
    }

    fun stop(context: Context) {
        synchronized(lock) {
            session += 1
            stopLocked(context.applicationContext, notify = true)
        }
    }

    private fun stopLocked(app: Context, notify: Boolean) {
        stopJob?.cancel()
        stopJob = null
        player?.run {
            try {
                stop()
            } catch (_: IllegalStateException) {
                // Already stopped.
            }
            release()
        }
        player = null
        vibrator?.cancel()
        vibrator = null
        wakeLock?.let { if (it.isHeld) it.release() }
        wakeLock = null
        val audio = app.getSystemService(AudioManager::class.java)
        focusRequest?.let { audio.abandonAudioFocusRequest(it) }
        focusRequest = null
        restoreAlarmVolume?.let { volume ->
            try {
                audio.setStreamVolume(AudioManager.STREAM_ALARM, volume, 0)
            } catch (_: SecurityException) {
                // Some devices refuse stream changes from the background.
            }
        }
        restoreAlarmVolume = null
        restoreFilter?.let { filter ->
            val manager = app.getSystemService(NotificationManager::class.java)
            if (manager.isNotificationPolicyAccessGranted) {
                manager.setInterruptionFilter(filter)
            }
        }
        restoreFilter = null
        app.getSystemService(NotificationManager::class.java).cancel(notificationId)
        if (notify) onStopped?.invoke()
    }

    private fun timedMillis(duration: RingDuration): Long {
        return when (duration) {
            RingDuration.SECONDS_5 -> 5_000L
            RingDuration.SECONDS_10 -> 10_000L
            RingDuration.SECONDS_30 -> 30_000L
            RingDuration.UNTIL_DISMISSED -> 0L
        }
    }

    private fun raiseAlarmStreamIfSilent(app: Context, volumePercent: Int) {
        if (volumePercent <= 0) return
        val audio = app.getSystemService(AudioManager::class.java)
        val current = audio.getStreamVolume(AudioManager.STREAM_ALARM)
        if (current > 0) return
        val max = audio.getStreamMaxVolume(AudioManager.STREAM_ALARM)
        val target = (max * volumePercent / 100).coerceAtLeast(1)
        try {
            audio.setStreamVolume(AudioManager.STREAM_ALARM, target, 0)
            restoreAlarmVolume = current
        } catch (_: SecurityException) {
            restoreAlarmVolume = null
        }
    }

    private fun relaxDoNotDisturb(app: Context) {
        val manager = app.getSystemService(NotificationManager::class.java)
        if (!manager.isNotificationPolicyAccessGranted) return
        val filter = manager.currentInterruptionFilter
        if (filter == NotificationManager.INTERRUPTION_FILTER_ALL) return
        val allowsAlarms = manager.notificationPolicy.priorityCategories and
            NotificationManager.Policy.PRIORITY_CATEGORY_ALARMS != 0
        if (filter == NotificationManager.INTERRUPTION_FILTER_PRIORITY && allowsAlarms) return
        restoreFilter = filter
        manager.setInterruptionFilter(NotificationManager.INTERRUPTION_FILTER_ALL)
    }

    private fun requestFocus(app: Context, attributes: AudioAttributes) {
        val audio = app.getSystemService(AudioManager::class.java)
        val request = android.media.AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE)
            .setAudioAttributes(attributes)
            .build()
        audio.requestAudioFocus(request)
        focusRequest = request
    }

    private fun startVibration(app: Context, duration: RingDuration) {
        val vibrator = if (Build.VERSION.SDK_INT >= 31) {
            app.getSystemService(VibratorManager::class.java).defaultVibrator
        } else {
            @Suppress("DEPRECATION")
            app.getSystemService(Context.VIBRATOR_SERVICE) as Vibrator
        }
        this.vibrator = vibrator
        val effect = if (duration == RingDuration.UNTIL_DISMISSED) {
            VibrationEffect.createWaveform(longArrayOf(0, 600, 400), 0)
        } else {
            VibrationEffect.createOneShot(timedMillis(duration), VibrationEffect.DEFAULT_AMPLITUDE)
        }
        vibrator.vibrate(effect)
    }

    private fun acquireWakeLock(app: Context) {
        val power = app.getSystemService(PowerManager::class.java)
        val held = power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "contextlaunch:ring")
        held.setReferenceCounted(false)
        held.acquire(10 * 60 * 1000L)
        wakeLock = held
    }

    private fun showNotification(app: Context, ruleName: String, fullScreen: Boolean) {
        Notifications.ensureChannels(app)
        val stop = PendingIntent.getBroadcast(
            app,
            3,
            Intent(app, AlarmStopReceiver::class.java).setAction(actionStop),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val screen = Intent(app, RingingActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            .putExtra(RingingActivity.extraRuleName, ruleName)
        val screenPending = PendingIntent.getActivity(
            app,
            4,
            screen,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val builder = NotificationCompat.Builder(app, "ring")
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(app.getString(R.string.ring_notification_title, ruleName))
            .setContentText(app.getString(R.string.ring_notification_text))
            .setCategory(NotificationCompat.CATEGORY_ALARM)
            .setPriority(NotificationCompat.PRIORITY_MAX)
            .setOngoing(true)
            .setAutoCancel(false)
            .setContentIntent(screenPending)
            .addAction(0, app.getString(R.string.ring_stop), stop)
        if (fullScreen) {
            if (Permissions.fullScreenIntent(app)) builder.setFullScreenIntent(screenPending, true)
            try {
                app.startActivity(screen)
            } catch (_: RuntimeException) {
                // Background activity starts can be blocked; the notification remains.
            }
        }
        app.getSystemService(NotificationManager::class.java).notify(notificationId, builder.build())
    }
}

class AlarmStopReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == AlarmRinger.actionStop) AlarmRinger.stop(context)
    }
}

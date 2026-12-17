package moe.shizuku.manager.game

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import moe.shizuku.manager.R

/**
 * Foreground service that watches the foreground app and applies / reverts the
 * per-game profile.
 *
 * It polls UsageStatsManager every two seconds (the only permission-free way to see
 * the foreground app from a background service), applies each supported tweak that has
 * a value in the profile, remembers the previous value and restores it on exit when the
 * per-tweak revert flag is set.
 *
 * The notification exposes pause / resume and stop, as required.
 */
class GameWatcherService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private lateinit var detector: GameDetector
    private lateinit var store: GameProfileStore
    private lateinit var tweaks: List<Tweak>

    private var appliedProfile: GameProfile? = null
    private val previousValues = HashMap<String, String?>()
    private var loopStarted = false

    @Volatile
    private var paused = false

    override fun onCreate() {
        super.onCreate()
        detector = GameDetector(this)
        store = GameProfileStore(this)
        tweaks = TweakRegistry.all(this)
        createChannel()
        running = true
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_PAUSE -> {
                paused = true
                updateNotification(appliedProfile)
                return START_STICKY
            }
            ACTION_RESUME -> {
                paused = false
                updateNotification(appliedProfile)
                return START_STICKY
            }
        }

        startForeground(NOTIFICATION_ID, buildNotification(appliedProfile))
        if (!loopStarted) {
            loopStarted = true
            scope.launch {
                while (true) {
                    if (!paused) {
                        try {
                            tick()
                        } catch (t: Throwable) {
                            // never let the watcher die because of one ROM quirk
                        }
                    }
                    delay(POLL_INTERVAL_MS)
                }
            }
        }
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        super.onDestroy()
        running = false
        scope.cancel()
        try {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } catch (ignored: Throwable) {
        }
    }

    // ------------------------------------------------------------ watcher logic

    private fun tick() {
        val foreground = detector.foregroundPackage() ?: return
        val active = appliedProfile

        if (active != null && active.packageName == foreground) {
            return
        }
        if (active != null) {
            revertApplied()
        }
        if (foreground == packageName) {
            return
        }

        val profile = store.find(foreground) ?: return
        if (!profile.enabled || !profile.hasAnyValue()) {
            return
        }
        apply(profile)
    }

    private fun apply(profile: GameProfile) {
        var applied = 0
        for (tweak in tweaks) {
            val valueId = profile.valueFor(tweak.id) ?: continue
            if (!tweak.isSupported(this).supported) {
                continue
            }
            previousValues[tweak.id] = tweak.read(this)
            val result = tweak.write(this, valueId)
            if (result.success) {
                applied++
            }
        }
        appliedProfile = profile
        updateNotification(profile)
        if (applied == 0) {
            appliedProfile = null
        }
    }

    private fun revertApplied() {
        val profile = appliedProfile ?: return
        for (tweak in tweaks) {
            if (!previousValues.containsKey(tweak.id)) {
                continue
            }
            val previous = previousValues.remove(tweak.id)
            if (!profile.revertFor(tweak.id)) {
                continue
            }
            if (previous == null || previous == tweak.defaultValueId) {
                tweak.write(this, null)
            } else {
                tweak.write(this, previous)
            }
        }
        appliedProfile = null
        updateNotification(null)
    }

    // ------------------------------------------------------------ notification

    private fun createChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            return
        }
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.game_notification_channel),
            NotificationManager.IMPORTANCE_LOW
        )
        channel.setShowBadge(false)
        manager.createNotificationChannel(channel)
    }

    private fun buildNotification(profile: GameProfile?): Notification {
        val contentIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, GameProfilesActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_system_icon)
            .setContentIntent(contentIntent)
            .setOngoing(true)
            .setSilent(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)

        if (profile == null) {
            builder.setContentTitle(getString(R.string.game_watcher_title))
            builder.setContentText(getString(R.string.game_watcher_running))
        } else {
            builder.setContentTitle(getString(R.string.game_notification_title, profile.label))
            builder.setContentText(getString(R.string.game_notification_text, profile.label))
        }

        val toggleIntent = Intent(this, GameWatcherService::class.java).apply {
            action = if (paused) ACTION_RESUME else ACTION_PAUSE
        }
        val togglePending = PendingIntent.getService(
            this,
            1,
            toggleIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        builder.addAction(
            0,
            getString(if (paused) R.string.game_notification_resume else R.string.game_notification_pause),
            togglePending
        )

        val stopPending = PendingIntent.getService(
            this,
            2,
            Intent(this, GameWatcherService::class.java).apply { action = ACTION_STOP },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        builder.addAction(0, getString(R.string.game_watcher_stop), stopPending)

        return builder.build()
    }

    private fun updateNotification(profile: GameProfile?) {
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        manager.notify(NOTIFICATION_ID, buildNotification(profile))
    }

    companion object {

        private const val CHANNEL_ID = "game_watcher"
        private const val NOTIFICATION_ID = 4100
        private const val POLL_INTERVAL_MS = 2_000L

        const val ACTION_STOP = "moe.shizuku.manager.action.GAME_WATCHER_STOP"
        const val ACTION_PAUSE = "moe.shizuku.manager.action.GAME_WATCHER_PAUSE"
        const val ACTION_RESUME = "moe.shizuku.manager.action.GAME_WATCHER_RESUME"

        @Volatile
        var running: Boolean = false
            private set

        fun start(context: Context) {
            val intent = Intent(context, GameWatcherService::class.java)
            ContextCompat.startForegroundService(context, intent)
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, GameWatcherService::class.java))
        }
    }
}

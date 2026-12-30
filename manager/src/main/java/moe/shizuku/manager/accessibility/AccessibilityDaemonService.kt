package moe.shizuku.manager.accessibility

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.database.ContentObserver
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import moe.shizuku.manager.R
import moe.shizuku.manager.errorprotect.ErrorProtectClient
import rikka.shizuku.Shizuku
import moe.shizuku.manager.ktx.logi
import moe.shizuku.manager.ktx.logw

/**
 * Foreground daemon that keeps pinned accessibility services alive.
 *
 * Triggers a check on three events (belt and suspenders):
 *  1. A [ContentObserver] on ENABLED_ACCESSIBILITY_SERVICES — fires whenever
 *     the system or the user changes the list.
 *  2. A screen-on / unlock broadcast — accessibility services are most often
 *     killed in the background; waking the screen is a cheap re-check point.
 *  3. A heartbeat and Shizuku reconnection listener catch missed changes.
 *
 * The check itself is cheap: read the enabled list, compare against pinned,
 * and only write through the secure settings provider when something is actually missing.
 */
class AccessibilityDaemonService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val mainHandler = Handler(Looper.getMainLooper())

    private var observer: ContentObserver? = null
    private var heartbeatJob: kotlinx.coroutines.Job? = null
    private var lastCheckAt = -MIN_CHECK_INTERVAL_MS
    private var checkQueued = false
    private val check = Runnable {
        checkQueued = false
        runCheck()
    }
    private val binderListener = Shizuku.OnBinderReceivedListener { scheduleCheck(0L) }

    private val screenOnReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action == Intent.ACTION_SCREEN_ON ||
                intent.action == Intent.ACTION_USER_PRESENT
            ) {
                scheduleCheck(delayMs = 1500L)
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        startAsForeground()
        registerObserver()
        registerScreenReceiver()
        Shizuku.addBinderReceivedListenerSticky(binderListener)
        scheduleCheck(delayMs = 0L)
        logi("AccessibilityDaemonService created")
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!AccessibilityKeepAliveStore.isKeepAliveEnabled()) {
            stopSelf()
            return START_NOT_STICKY
        }
        scheduleCheck(0L)
        // Restart the heartbeat if the system killed and re-created us.
        if (heartbeatJob?.isActive != true) {
            startHeartbeat()
        }
        return START_STICKY
    }

    override fun onDestroy() {
        Shizuku.removeBinderReceivedListener(binderListener)
        mainHandler.removeCallbacksAndMessages(null)
        unregisterObserver()
        unregisterReceiverSafe(screenOnReceiver)
        heartbeatJob?.cancel()
        serviceScope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    // ------------------------------------------------------------------
    // Monitoring
    // ------------------------------------------------------------------

    private fun registerObserver() {
        val resolver: ContentResolver = contentResolver
        observer = object : ContentObserver(mainHandler) {
            override fun onChange(selfChange: Boolean) {
                scheduleCheck(delayMs = 250L)
            }
        }
        resolver.registerContentObserver(
            Settings.Secure.getUriFor(Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES),
            false,
            observer!!
        )
    }

    private fun unregisterObserver() {
        observer?.let { contentResolver.unregisterContentObserver(it) }
        observer = null
    }

    private fun registerScreenReceiver() {
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_USER_PRESENT)
        }
        val receiverFlags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ContextCompat.RECEIVER_NOT_EXPORTED
        } else {
            ContextCompat.RECEIVER_EXPORTED
        }
        ContextCompat.registerReceiver(this, screenOnReceiver, filter, receiverFlags)
    }

    private fun unregisterReceiverSafe(receiver: BroadcastReceiver) {
        try {
            unregisterReceiver(receiver)
        } catch (ignore: IllegalArgumentException) {
        }
    }

    private fun startHeartbeat() {
        heartbeatJob = serviceScope.launch {
            while (true) {
                delay(if (AccessibilityKeepAliveStore.isQuickCheckEnabled()) 15_000L else 60_000L)
                scheduleCheck(delayMs = 0L)
            }
        }
    }

    private fun scheduleCheck(delayMs: Long) {
        mainHandler.post {
            if (!checkQueued) {
                checkQueued = true
                val elapsed = SystemClock.elapsedRealtime() - lastCheckAt
                mainHandler.postDelayed(check, maxOf(delayMs, MIN_CHECK_INTERVAL_MS - elapsed))
            }
        }
    }

    private fun runCheck() {
        lastCheckAt = SystemClock.elapsedRealtime()
        serviceScope.launch {
            val restored = ErrorProtectClient.recoverPinnedAccessibilityAsync(this@AccessibilityDaemonService)
            if (restored.isNotEmpty()) {
                logi("Keep-alive restored accessibility services: $restored")
                getSystemService(NotificationManager::class.java)?.notify(
                    NOTIFICATION_ID, buildNotification(getString(R.string.accessibility_daemon_restored, restored.size))
                )
            }
        }
    }

    // ------------------------------------------------------------------
    // Foreground notification
    // ------------------------------------------------------------------

    private fun startAsForeground() {
        createChannel()
        val notification = buildNotification(getString(R.string.accessibility_daemon_notification_text))
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun buildNotification(message: String): android.app.Notification {
        val notificationIntent = Intent(this, AccessibilityManagerActivity::class.java)
        val pendingIntent = PendingIntent.getActivity(
            this, 101, notificationIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_system_icon)
            .setContentTitle(getString(R.string.accessibility_daemon_notification_title))
            .setContentText(message)
            .setContentIntent(pendingIntent)
            .setOngoing(true)
            .setShowWhen(false)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()
    }

    private fun createChannel() {
        if (channelCreated) return
        channelCreated = true
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val channel = NotificationChannel(
                CHANNEL_ID,
                getString(R.string.accessibility_daemon_channel_name),
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                setShowBadge(false)
            }
            manager.createNotificationChannel(channel)
        }
    }

    companion object {
        private const val CHANNEL_ID = "accessibility_keep_alive"
        private const val NOTIFICATION_ID = 1006
        private const val MIN_CHECK_INTERVAL_MS = 2_000L
        private var channelCreated = false

        /**
         * Start the daemon if the master switch is on and there is at least
         * one pinned service (or none pinned but the user explicitly enabled
         * it — we still run so pinning from the UI takes effect immediately).
         */
        fun reconcile(context: Context) {
            if (!AccessibilityKeepAliveStore.isKeepAliveEnabled()) {
                context.stopService(Intent(context, AccessibilityDaemonService::class.java))
                return
            }
            val intent = Intent(context, AccessibilityDaemonService::class.java)
            try {
                ContextCompat.startForegroundService(context, intent)
            } catch (e: IllegalStateException) {
                logw("Unable to start accessibility keep-alive", e)
            }
        }
    }
}

package moe.shizuku.manager.comput

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Binder
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import moe.shizuku.manager.R
import moe.shizuku.manager.ShizukuSettings

/** Owns one interactive PTY independently of Activity and configuration changes. */
class LocalTerminalService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val runtime by lazy { TermuxRuntime(applicationContext) }
    private lateinit var terminal: LocalTerminalModel
    private var prepareJob: Job? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var foreground = false
    private var rishBridge: EmbeddedRishBridge? = null

    internal inner class SessionBinder : Binder() {
        val model: LocalTerminalModel get() = terminal
    }

    override fun onCreate() {
        super.onCreate()
        terminal = LocalTerminalModel(
            onIdle = ::idle,
            onRestart = {
                try {
                    ContextCompat.startForegroundService(this,
                        Intent(this, LocalTerminalService::class.java).setAction(ACTION_RETRY))
                } catch (error: Exception) {
                    terminal.fail(error)
                }
            }
        )
    }

    override fun onBind(intent: Intent?): IBinder = SessionBinder()

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                prepareJob?.cancel()
                terminal.close()
                idle()
            }
            ACTION_OPEN, ACTION_RETRY -> startSession(retry = intent.action == ACTION_RETRY)
            else -> stopSelf()
        }
        // Do not recreate a shell or repeat commands after system process death.
        return START_NOT_STICKY
    }

    private fun startSession(retry: Boolean) {
        try {
            promote()
            if (prepareJob?.isActive == true || terminal.session?.pid?.let { it > 0 } == true) return
            if (!retry && (terminal.error != null || terminal.exited)) {
                idle()
                return
            }
            terminal.preparing()
            val power = requireNotNull(getSystemService(PowerManager::class.java))
            wakeLock = power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "${packageName}:Comput")
                .also { it.setReferenceCounted(false) }
            wakeLock?.acquire()
            prepareJob = scope.launch {
                try {
                    runtime.prepare()
                    rishBridge?.close()
                    val bridge = EmbeddedRishBridge(scope).also { rishBridge = it }
                    terminal.attach(runtime.session(terminal, ShizukuSettings.isEmbeddedRishEnabled(), bridge.name))
                } catch (cancel: CancellationException) {
                    throw cancel
                } catch (failure: Exception) {
                    terminal.fail(failure)
                }
            }
        } catch (failure: Exception) {
            terminal.fail(failure)
        }
    }

    private fun promote() {
        if (foreground) return
        if (Build.VERSION.SDK_INT >= 26) {
            getSystemService(NotificationManager::class.java)?.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, getString(R.string.comput_local), NotificationManager.IMPORTANCE_LOW)
            )
        }
        val open = PendingIntent.getActivity(this, 0,
            Intent(this, LocalTerminalActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val stop = PendingIntent.getService(this, 1,
            Intent(this, LocalTerminalService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_terminal_24)
            .setContentTitle(getString(R.string.comput_local))
            .setContentText(getString(R.string.comput_local_background))
            .setContentIntent(open)
            .addAction(R.drawable.ic_symbol_stop_24, getString(R.string.comput_local_stop), stop)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
        foreground = true
    }

    private fun releaseWakeLock() {
        wakeLock?.let { if (it.isHeld) it.release() }
        wakeLock = null
    }

    private fun idle() {
        rishBridge?.close()
        rishBridge = null
        releaseWakeLock()
        if (foreground) stopForeground(STOP_FOREGROUND_REMOVE)
        foreground = false
        stopSelf()
    }

    override fun onDestroy() {
        rishBridge?.close()
        rishBridge = null
        scope.cancel()
        terminal.close()
        releaseWakeLock()
        super.onDestroy()
    }

    companion object {
        internal const val ACTION_OPEN = "comput.OPEN"
        internal const val ACTION_RETRY = "comput.RETRY"
        internal const val ACTION_STOP = "comput.STOP"
        private const val CHANNEL_ID = "comput_session"
        private const val NOTIFICATION_ID = 1455
    }
}

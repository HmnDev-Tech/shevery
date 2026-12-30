package moe.shizuku.manager.service

import android.app.KeyguardManager
import android.content.Context
import android.os.PowerManager
import android.os.SystemClock
import com.topjohnwu.superuser.Shell
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import moe.shizuku.manager.ShizukuSettings
import moe.shizuku.manager.ShizukuSettings.LaunchMethod
import moe.shizuku.manager.errorprotect.ErrorProtectClient
import moe.shizuku.manager.ktx.logd
import moe.shizuku.manager.ktx.logi
import moe.shizuku.manager.ktx.logw
import moe.shizuku.manager.module.ModuleSettings
import moe.shizuku.manager.starter.Starter
import moe.shizuku.manager.utils.ShizukuStateMachine
import moe.shizuku.manager.worker.AdbStartWorker
import rikka.shizuku.Shizuku
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Client-side companion to ErrorProtect (rikka.shizuku.errorprotect.ErrorProtect) and the
 * native starter supervisor (starter.cpp):
 * - Server-side hang detection, system-service rebinding, and process recovery
 *   are handled inside shizuku_server by ErrorProtect and respawned within 5s by
 *   the detached native starter supervisor.
 * - ErrorProtectClient synchronizes the enabled state with shizuku_server over
 *   Binder IPC (BINDER_TRANSACTION_setErrorProtectEnabled / getErrorProtectEnabled).
 * - If the binder dies and is not recovered by the native starter supervisor
 *   within [SUPERVISOR_RECOVERY_GRACE_MS], this manager issues a fallback
 *   restart for the last launch mode (root / adb).
 */
object WatchdogManager {

    data class StopResult(
        val exitRequested: Boolean,
        val stopped: Boolean,
        val fallbackAttempted: Boolean = false,
        val error: String? = null
    )

    internal data class BinderLossDiagnostic(
        val timestampMillis: Long,
        val interactive: Boolean?,
        val keyguardLocked: Boolean?,
        @LaunchMethod val lastLaunchMode: Int,
        val tcpMode: Boolean
    )

    // Keep the last unexpected loss even if it falls out of the rolling logcat buffer.
    @Volatile
    internal var lastBinderLossDiagnostic: BinderLossDiagnostic? = null
        private set

    private const val EXPECTED_DEATH_WINDOW_MS = 30_000L
    private const val MIN_RESTART_INTERVAL_MS = 15_000L
    private const val SUPERVISOR_RECOVERY_GRACE_MS = 8_000L
    private const val KEY_USER_STOP_REQUESTED = "watchdog_user_stop_requested"
    private const val KEY_LAST_RUNNING_BOOT = "watchdog_last_running_boot"

    @Volatile
    var isStarterActive = false

    @Volatile
    var expectingDeath = false
        set(value) {
            field = value
            expectedDeathDeadlineMillis = if (value) {
                SystemClock.elapsedRealtime() + EXPECTED_DEATH_WINDOW_MS
            } else {
                0L
            }
        }

    @Volatile
    private var expectedDeathDeadlineMillis = 0L

    @Volatile
    private var initialized = false

    private val restartInProgress = AtomicBoolean(false)

    @Volatile
    private var lastRestartAttemptMs = 0L

    @Volatile
    private var userStopRequested = false

    fun init(context: Context) {
        val appContext = context.applicationContext
        ModuleSettings.migrateLegacyWatchdogPrefs()
        ErrorProtectClient.init()
        if (initialized) return
        initialized = true

        userStopRequested = ShizukuSettings.getPreferences().getBoolean(KEY_USER_STOP_REQUESTED, false)

        logi("Watchdog init (ErrorProtect + native supervisor)")

        Shizuku.addBinderReceivedListenerSticky {
            expectingDeath = false
            setUserStopRequested(false)
            val boot = bootCount(appContext)
            if (boot >= 0) ShizukuSettings.getPreferences().edit().putInt(KEY_LAST_RUNNING_BOOT, boot).apply()
            ErrorProtectClient.syncWithServer()
        }

        Shizuku.addBinderDeadListener {
            onServiceDied(appContext)
        }

        // A manager process killed by the ROM cannot observe the Binder death.
        // Recover on recreation only if the server was seen running in this boot.
        val boot = bootCount(appContext)
        if (shouldRecoverOnRecreation(
                boot, ShizukuSettings.getPreferences().getInt(KEY_LAST_RUNNING_BOOT, -1),
                ModuleSettings.isWatchdogEnabled(), isUserStopRequested()
            )) {
            CoroutineScope(Dispatchers.IO).launch {
                delay(SUPERVISOR_RECOVERY_GRACE_MS)
                if (shouldRestartAfterGrace()) attemptRestart(appContext)
            }
        }
    }

    private fun bootCount(context: Context): Int = runCatching {
        android.provider.Settings.Global.getInt(context.contentResolver, "boot_count", -1)
    }.getOrDefault(-1)

    internal fun shouldRecoverOnRecreation(boot: Int, lastRunningBoot: Int, enabled: Boolean, stopped: Boolean): Boolean =
        boot >= 0 && boot == lastRunningBoot && enabled && !stopped

    fun isEnabled(): Boolean = ErrorProtectClient.isEnabled()

    fun isExpectingDeathActive(): Boolean {
        if (isStarterActive) return true
        if (!expectingDeath) return false
        val deadline = expectedDeathDeadlineMillis
        if (deadline == 0L) return true
        return SystemClock.elapsedRealtime() <= deadline
    }

    fun shouldRunService(): Boolean = isEnabled() && !isUserStopRequested()

    /** Syncs desired ErrorProtect state with shizuku_server. */
    fun reconcileService(context: Context) {
        ErrorProtectClient.setEnabled(ModuleSettings.isWatchdogEnabled())
    }

    private fun onServiceDied(context: Context) {
        logw("Watchdog: service binder died")
        if (isStarterActive) return
        if (consumeExpectedDeath()) return
        if (isUserStopRequested()) return
        runCatching {
            lastBinderLossDiagnostic = BinderLossDiagnostic(
                timestampMillis = System.currentTimeMillis(),
                interactive = (context.getSystemService(Context.POWER_SERVICE) as? PowerManager)?.isInteractive,
                keyguardLocked = (context.getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager)?.isKeyguardLocked,
                lastLaunchMode = ShizukuSettings.getLastLaunchMode(),
                tcpMode = ShizukuSettings.isTcpMode()
            )
        }
        if (!ModuleSettings.isWatchdogEnabled()) return

        val appContext = context.applicationContext
        CoroutineScope(Dispatchers.IO).launch {
            // Give the detached native starter supervisor (5s respawn delay)
            // time to recover shizuku_server before triggering a full client restart.
            delay(SUPERVISOR_RECOVERY_GRACE_MS)
            if (shouldRestartAfterGrace()) attemptRestart(appContext)
        }
    }

    private fun shouldRestartAfterGrace(): Boolean = shouldRestartAfterGrace(
        enabled = ModuleSettings.isWatchdogEnabled(),
        stopped = isUserStopRequested(),
        starterActive = isStarterActive,
        binderAlive = Shizuku.pingBinder()
    )

    internal fun shouldRestartAfterGrace(
        enabled: Boolean,
        stopped: Boolean,
        starterActive: Boolean,
        binderAlive: Boolean
    ): Boolean = enabled && !stopped && !starterActive && !binderAlive

    private fun consumeExpectedDeath(): Boolean {
        if (!expectingDeath) return false
        val now = SystemClock.elapsedRealtime()
        val deadline = expectedDeathDeadlineMillis
        expectingDeath = false
        if (deadline == 0L || now <= deadline) return true
        logd("Ignoring stale expected-death flag")
        return false
    }

    fun clearUserStopRequest(context: Context? = null) {
        setUserStopRequested(false)
        expectingDeath = false
        context?.let { reconcileService(it.applicationContext) }
    }

    private fun setUserStopRequested(value: Boolean) {
        userStopRequested = value
        ShizukuSettings.getPreferences()
            .edit()
            .putBoolean(KEY_USER_STOP_REQUESTED, value)
            .apply()
    }

    fun isUserStopRequested(): Boolean {
        return userStopRequested || ShizukuSettings.getPreferences().getBoolean(KEY_USER_STOP_REQUESTED, false)
    }

    fun attemptRestart(context: Context, force: Boolean = false) {
        val appContext = context.applicationContext

        if (isStarterActive) {
            logi("Watchdog: skip restart, starter active")
            return
        }
        if (force) {
            clearUserStopRequest(appContext)
        } else {
            if (Shizuku.pingBinder()) {
                logd("Watchdog: skip restart, service already running")
                return
            }
            if (isUserStopRequested()) {
                logi("Watchdog: skip restart, user stop")
                return
            }
        }

        val lastMode = ShizukuSettings.getLastLaunchMode()
        if (lastMode == LaunchMethod.UNKNOWN) {
            logd("Watchdog: skip restart, never started")
            return
        }

        val now = SystemClock.elapsedRealtime()
        if (!force && now - lastRestartAttemptMs < MIN_RESTART_INTERVAL_MS) {
            logd("Watchdog: skip restart, cooldown")
            return
        }
        if (!restartInProgress.compareAndSet(false, true)) {
            logd("Watchdog: restart already in progress")
            return
        }
        lastRestartAttemptMs = now

        CoroutineScope(Dispatchers.IO).launch {
            try {
                if (force && Shizuku.pingBinder()) {
                    stopServerAndWait(appContext, userInitiated = false)
                    expectingDeath = false
                }
                logi("Watchdog restart command (mode: $lastMode, force: $force)")
                when (lastMode) {
                    LaunchMethod.ROOT -> restartRoot()
                    LaunchMethod.ADB -> restartAdb(appContext, force)
                    else -> logd("Watchdog: unknown mode $lastMode")
                }
                if (ShizukuStateMachine.awaitRunning(15_000L)) {
                    logi("Watchdog: recovered after restart command")
                } else {
                    logw("Watchdog: restart command did not recover binder")
                    ShizukuStateMachine.onStartFailed()
                }
            } finally {
                restartInProgress.set(false)
            }
        }
    }

    fun requestStopServer(context: Context? = null, userInitiated: Boolean = true): Throwable? {
        if (userInitiated) {
            setUserStopRequested(true)
        }
        expectingDeath = true
        ShizukuStateMachine.onStopRequested()
        return try {
            Shizuku.exit()
            null
        } catch (e: Throwable) {
            logd("Watchdog stop via Shizuku.exit() failed: ${e.message}")
            e
        }
    }

    suspend fun stopServerAndWait(
        context: Context? = null,
        userInitiated: Boolean = true,
        timeoutMs: Long = 3_000L
    ): StopResult {
        val exitError = requestStopServer(context, userInitiated)
        var stopped = ShizukuStateMachine.awaitStopped(1_500L)
        var fallbackAttempted = false

        if (!stopped || Shizuku.pingBinder()) {
            fallbackAttempted = true
            logi("Server did not stop cleanly, executing fallback kill...")

            try {
                if (Shizuku.pingBinder()) {
                    val service = moe.shizuku.server.IShizukuService.Stub.asInterface(Shizuku.getBinder())
                    service?.newProcess(
                        arrayOf("sh", "-c", "killall -9 shizuku_server libshizuku.so 2>/dev/null; pkill -9 -f shizuku_server 2>/dev/null; pkill -9 -f libshizuku.so 2>/dev/null"),
                        null,
                        null
                    )
                }
            } catch (t: Throwable) {
                logd("Fallback Shizuku shell kill failed: ${t.message}")
            }

            try {
                if (Shell.getShell().isRoot) {
                    Shell.cmd("killall -9 shizuku_server libshizuku.so 2>/dev/null; pkill -9 -f shizuku_server 2>/dev/null; pkill -9 -f libshizuku.so 2>/dev/null").exec()
                }
            } catch (t: Throwable) {
                logd("Fallback root kill failed: ${t.message}")
            }

            stopped = ShizukuStateMachine.awaitStopped(timeoutMs)
        }

        expectingDeath = false
        if (stopped) {
            return StopResult(exitRequested = true, stopped = true, fallbackAttempted = fallbackAttempted)
        } else {
            ShizukuStateMachine.update()
            return StopResult(
                exitRequested = true,
                stopped = false,
                fallbackAttempted = fallbackAttempted,
                error = exitError?.message ?: "Server process refused to stop"
            )
        }
    }

    private fun restartRoot() {
        try {
            if (!Shell.getShell().isRoot) {
                Shell.getCachedShell()?.close()
            }
            if (Shell.getShell().isRoot) {
                ShizukuStateMachine.onStartRequested()
                Shell.cmd(Starter.internalCommand).exec()
            }
        } catch (e: Exception) {
            logd("Watchdog root restart failed: ${e.message}")
            ShizukuStateMachine.onStartFailed()
        }
    }

    private fun restartAdb(context: Context, force: Boolean = false) {
        if (force) {
            AdbStartWorker.enqueue(context.applicationContext)
        } else {
            AdbStartWorker.enqueueIfIdle(context.applicationContext)
        }
    }

}

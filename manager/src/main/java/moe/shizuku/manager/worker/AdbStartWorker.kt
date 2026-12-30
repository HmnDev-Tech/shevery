package moe.shizuku.manager.worker

import android.Manifest.permission.NEARBY_WIFI_DEVICES
import android.app.KeyguardManager
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.database.ContentObserver
import android.os.Build
import android.provider.Settings
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.work.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import moe.shizuku.manager.R
import moe.shizuku.manager.ShizukuSettings
import moe.shizuku.manager.adb.AdbArm
import moe.shizuku.manager.adb.AdbMdns
import moe.shizuku.manager.adb.AdbStarter
import moe.shizuku.manager.module.ModuleSettings
import moe.shizuku.manager.receiver.SheveryControlReceiver
import moe.shizuku.manager.receiver.ShizukuReceiverStarter
import moe.shizuku.manager.service.StartupNotificationManager
import moe.shizuku.manager.starter.Starter
import moe.shizuku.server.IShizukuService
import moe.shizuku.manager.utils.EnvironmentUtils
import moe.shizuku.manager.utils.ShizukuStateMachine
import moe.shizuku.manager.AppConstants
import rikka.shizuku.Shizuku
import java.util.concurrent.TimeoutException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

class AdbStartWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {

    companion object {
        const val UNIQUE_WORK_NAME = "adb_start_worker"
        private const val SDK_ANDROID_17 = 37
        private const val ACCESS_LOCAL_NETWORK = "android.permission.ACCESS_LOCAL_NETWORK"

        fun enqueue(context: Context) {
            enqueueWithPolicy(context, ExistingWorkPolicy.REPLACE)
        }

        private fun enqueueWithPolicy(context: Context, policy: ExistingWorkPolicy) {
            val cb = Constraints.Builder()

            // Matches the reference implementation (thedjchi/Shizuku): only
            // constrain on UNMETERED when wireless discovery actually needs
            // Wi-Fi. In TCP mode the worker runs immediately: live-port
            // reuse if adbd is up, otherwise mDNS discovery (which times
            // out fast when Wi-Fi is off and retries with backoff).
            if (EnvironmentUtils.isWifiRequired()) {
                cb.setRequiredNetworkType(NetworkType.UNMETERED)
            }
            val constraints = cb.build()

            val request = OneTimeWorkRequestBuilder<AdbStartWorker>()
                .setConstraints(constraints)
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30_000L, TimeUnit.MILLISECONDS)
                .setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
                .build()

            WorkManager.getInstance(context).enqueueUniqueWork(
                UNIQUE_WORK_NAME,
                policy,
                request
            )
        }

        /**
         * Re-enqueue only if no adb_start work is already pending/running.
         * Uses KEEP so it never cancels an actively running worker (REPLACE
         * would restart it mid-discovery). Never blocks: no Future.get(),
         * safe to call from onReceive()/NetworkCallback (main thread).
         */
        fun enqueueIfIdle(context: Context) {
            enqueueWithPolicy(context, ExistingWorkPolicy.KEEP)
        }

        /** True when an unmetered, internet-capable network is available. */
        fun isUnmeteredNetworkAvailable(context: Context): Boolean {
            return try {
                val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE)
                    as? android.net.ConnectivityManager ?: return false
                val network = cm.activeNetwork ?: return false
                val caps = cm.getNetworkCapabilities(network) ?: return false
                caps.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                    caps.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
            } catch (_: Exception) {
                false
            }
        }

        /** Banner state matching what will actually happen next: while Wi-Fi is
         *  the blocker show AWAITING_WIFI; otherwise RUNNING. */
        fun bannerStateFor(context: Context): ShizukuReceiverStarter.WorkerState =
            if (EnvironmentUtils.isWifiRequired() && !isUnmeteredNetworkAvailable(context)) {
                ShizukuReceiverStarter.WorkerState.AWAITING_WIFI
            } else {
                ShizukuReceiverStarter.WorkerState.RUNNING
            }
    }

    /**
     * Expedited work on API <31 runs inside a foreground service, and WorkManager
     * fetches its notification through this method BEFORE doWork() runs. The default
     * implementation throws IllegalStateException, which crashed every
     * watchdog-triggered ADB restart on Android 7-11. Reuses the starter channel
     * and NOTIFICATION_ID so the worker's own progress updates replace it.
     * WorkManager only calls this on API <31 (it skips the foreground path on
     * 31+), so the typeless form is used: no FGS-type bits that those releases
     * don't know. Manifest's SystemForegroundService declaration is unaffected.
     */
    override suspend fun getForegroundInfo(): ForegroundInfo {
        ShizukuReceiverStarter.ensureChannel(applicationContext)
        val notification = NotificationCompat.Builder(applicationContext, ShizukuReceiverStarter.CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_system_icon)
            .setContentTitle(applicationContext.getString(R.string.wadb_notification_title))
            .setOngoing(true)
            .setSilent(true)
            .build()
        @Suppress("DEPRECATION")
        return ForegroundInfo(ShizukuReceiverStarter.NOTIFICATION_ID, notification)
    }

    override suspend fun doWork(): Result {
        try {
            if (moe.shizuku.manager.service.WatchdogManager.isUserStopRequested()) {
                ShizukuReceiverStarter.updateNotification(applicationContext, ShizukuReceiverStarter.WorkerState.STOPPED)
                return Result.success()
            }
            if (Shizuku.pingBinder()) {
                ShizukuStateMachine.update()
                ShizukuReceiverStarter.updateNotification(
                    applicationContext,
                    ShizukuReceiverStarter.WorkerState.STOPPED
                )
                return Result.success()
            }

            ShizukuReceiverStarter.updateNotification(
                applicationContext,
                ShizukuReceiverStarter.WorkerState.RUNNING
            )

            // Reuse a configured Legacy ADB port while locked. Discovery or re-arming
            // waits for unlock because some ROMs disable adbd behind the keyguard.
            val keyguardManager = applicationContext.getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
            val locked = keyguardManager?.isKeyguardLocked == true
            val lockedTcpPort = if (locked && !EnvironmentUtils.isWifiRequired()) {
                selectLockedLegacyAdbPort(
                    systemPort = EnvironmentUtils.getAdbTcpPort(),
                    selectedPort = ShizukuSettings.getTcpModePort().takeIf { ShizukuSettings.isTcpMode() },
                    isListening = EnvironmentUtils::isAdbPortLive
                )
            } else -1
            if (locked && lockedTcpPort <= 0) {
                Log.d(AppConstants.TAG, "AdbStartWorker: device locked -- waiting for USER_PRESENT before starting ADB")
                val unlocked = withTimeoutOrNull(30_000L) {
                    suspendCancellableCoroutine<Boolean> { cont ->
                        val resumed = AtomicBoolean(false)
                        fun resumeUnlocked() {
                            if (resumed.compareAndSet(false, true) && cont.isActive) {
                                cont.resumeWith(kotlin.Result.success(true))
                            }
                        }

                        val filter = IntentFilter(Intent.ACTION_USER_PRESENT)
                        val unlockReceiver = object : BroadcastReceiver() {
                            override fun onReceive(context: Context, intent: Intent) {
                                if (intent.action == Intent.ACTION_USER_PRESENT) {
                                    runCatching { applicationContext.unregisterReceiver(this) }
                                    resumeUnlocked()
                                }
                            }
                        }
                        val receiverFlags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                            ContextCompat.RECEIVER_EXPORTED
                        } else {
                            ContextCompat.RECEIVER_NOT_EXPORTED
                        }
                        ContextCompat.registerReceiver(applicationContext, unlockReceiver, filter, receiverFlags)
                        // Re-check after registration: the device may have unlocked between
                        // the check above and now, so USER_PRESENT fired and was missed.

                        if (keyguardManager?.isKeyguardLocked == false) {
                            runCatching { applicationContext.unregisterReceiver(unlockReceiver) }
                            resumeUnlocked()
                        }
                        cont.invokeOnCancellation {
                            runCatching { applicationContext.unregisterReceiver(unlockReceiver) }
                        }
                    }
                }
                if (unlocked != true) {
                    Log.d(AppConstants.TAG, "AdbStartWorker: device stayed locked; parking worker for backoff retry")
                    return Result.retry()
                }
            }

            // No FGS promotion here:the reference (thedjchi/Shizuku( only foregrounds
            // to wait out an *unbounded* keyguard unlock; every wait in our fork is
            // bounded (15s discovery, 30s unlock(+ plus retries, so a background
            // startForegroundService would only throw ForegroundServiceStartNotAllowed
            // on Android  12+, looping forever. The expedited request gives a best-effort
            // execution window; process death mid-attempt is covered by Result.retry().



            val cr = applicationContext.contentResolver

            val tcpPort = EnvironmentUtils.getAdbTcpPort()
            val useDirectTcp = !EnvironmentUtils.isWifiRequired()
            var liveTcpPort = if (lockedTcpPort > 0) lockedTcpPort else if (useDirectTcp) EnvironmentUtils.getLiveAdbTcpPort() else -1
            val directTcpOnly = EnvironmentUtils.isTelevision() || Build.VERSION.SDK_INT < Build.VERSION_CODES.R

            if (liveTcpPort <= 0 && (!AdbArm.canArm(applicationContext) ||
                    (!directTcpOnly && !hasDiscoveryPermission()))) {
                ShizukuReceiverStarter.updateNotification(applicationContext, ShizukuReceiverStarter.WorkerState.STOPPED)
                StartupNotificationManager.showFailed(
                    applicationContext,
                    applicationContext.getString(R.string.notification_startup_no_permission)
                )
                return Result.failure()
            }

            // Arm adbd through whichever path this install has: WRITE_SECURE_SETTINGS
            // writes everything (including adb_allowed_connection_time = 0, which keeps
            // pairing keys from expiring), Device Owner writes only the two keys AOSP
            // allowlists (ADB_ENABLED + adb_wifi_enabled). Skip flipping adb_wifi_enabled
            // when a configured TCP port (e.g. 5555) is already listening so we don't
            // restart adbd mid-session.
            if (liveTcpPort <= 0) {
                AdbArm.arm(applicationContext, wireless = !directTcpOnly)
                if (useDirectTcp) liveTcpPort = EnvironmentUtils.getLiveAdbTcpPort()
            }

            val port = if (directTcpOnly) {
                if (liveTcpPort > 0) liveTcpPort else if (tcpPort > 0) tcpPort else throw SecurityException("TCP ADB port must be configured")
            } else if (liveTcpPort > 0) {
                liveTcpPort
            } else {
                // A configured TCP port can be stale after a reboot. Discover
                // the current wireless debugging port in that case.
                callbackFlow {
                    val adbMdns = AdbMdns(applicationContext, AdbMdns.TLS_CONNECT) { p ->
                        if (p > 0) trySend(p)
                    }

                    var awaitingAuth = false
                    var timeoutJob: Job? = null
                    var authWaitJob: Job? = null
                    var unlockReceiver: BroadcastReceiver? = null

                    fun startDiscoveryWithTimeout() {
                        adbMdns.start()
                        authWaitJob?.cancel()
                        authWaitJob = null
                        timeoutJob?.cancel()
                        timeoutJob = this.launch {
                            delay(15_000)
                            close(TimeoutException("Timed out during mDNS port discovery"))
                        }
                    }

                    fun handleAuth() {
                        val km = applicationContext.getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager
                        timeoutJob?.cancel()
                        timeoutJob = null
                        adbMdns.stop()
                        authWaitJob?.cancel()
                        authWaitJob = this.launch {
                            delay(30_000)
                            close(TimeoutException("Timed out waiting for wireless debugging to return"))
                        }
                        if (km.isKeyguardLocked) {
                            if (unlockReceiver == null) {
                                val filter = IntentFilter(Intent.ACTION_USER_PRESENT)
                                unlockReceiver = object : BroadcastReceiver() {
                                    override fun onReceive(context: Context, intent: Intent) {
                                        if (intent.action == Intent.ACTION_USER_PRESENT) {
                                            context.unregisterReceiver(this)
                                            unlockReceiver = null
                                            AdbArm.armWifiEnabled(context)
                                        }
                                    }
                                }
                                val receiverFlags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                                    ContextCompat.RECEIVER_EXPORTED
                                } else {
                                    ContextCompat.RECEIVER_NOT_EXPORTED
                                }
                                ContextCompat.registerReceiver(
                                    applicationContext,
                                    unlockReceiver,
                                    filter,
                                    receiverFlags
                                )
                            }
                        } else {
                            // System cleared adb_wifi_enabled mid-run (typical during
                            // Wi-Fi bring-up). Wait for it to restore the flag (it does
                            // once the wireless stack settles; the observer below re-arms
                            // discovery), instead of re-asserting now and racing its cleanup
                            // — a mid-flight clear would otherwise wedge us in a retry
                            // loop just when the network is coming back.

                            awaitingAuth = true
                        }
                    }

                    val observer = object : ContentObserver(null) {
                        override fun onChange(selfChange: Boolean) {
                            when (Settings.Global.getInt(cr, "adb_wifi_enabled", 0)) {
                                0 -> if (awaitingAuth) {
                                    close(TimeoutException("Wireless debugging was disabled again mid-run"))
                                } else {
                                    handleAuth()
                                }
                                1 -> {
                                    awaitingAuth = false
                                    startDiscoveryWithTimeout()
                                }
                            }
                        }
                    }

                    AdbArm.armWifiEnabled(applicationContext)
                    val uri = Settings.Global.getUriFor("adb_wifi_enabled")
                    if (uri != null) {
                        cr.registerContentObserver(uri, false, observer)
                    }
                    startDiscoveryWithTimeout()

                    awaitClose {
                        adbMdns.stop()
                        authWaitJob?.cancel()
                        timeoutJob?.cancel()
                        cr.unregisterContentObserver(observer)
                        unlockReceiver?.let {
                            try {
                                applicationContext.unregisterReceiver(it)
                            } catch (_: Exception) {}
                        }
                    }
                }.first()
            }

            if (Shizuku.pingBinder()) {
                ShizukuStateMachine.update()
                ShizukuReceiverStarter.updateNotification(
                    applicationContext,
                    ShizukuReceiverStarter.WorkerState.STOPPED
                )
                return Result.success()
            }

            if (moe.shizuku.manager.service.WatchdogManager.isUserStopRequested()) {
                ShizukuReceiverStarter.updateNotification(applicationContext, ShizukuReceiverStarter.WorkerState.STOPPED)
                return Result.success()
            }
            AdbStarter.start(
                "127.0.0.1", port, applicationContext, reuseLegacyPort = lockedTcpPort > 0
            )
            if (!Starter.waitForBinder()) {
                // waitForBinder can time out while the binder actually arrived;
                // re-ping once before treating this as a failure.
                if (Shizuku.pingBinder()) {
                    if (!directTcpOnly && !locked) reassertWifiFlagIfEnabled()
                    ShizukuReceiverStarter.updateNotification(
                        applicationContext,
                        ShizukuReceiverStarter.WorkerState.STOPPED
                    )
                    return Result.success()
                }
                throw TimeoutException("Failed to receive binder within 30 seconds")
            }
            if (!directTcpOnly && !locked) reassertWifiFlagIfEnabled()

            ShizukuReceiverStarter.updateNotification(
                applicationContext,
                ShizukuReceiverStarter.WorkerState.STOPPED
            )

            return Result.success()
        } catch (e: CancellationException) {
            val state = if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) {
                ShizukuReceiverStarter.WorkerState.AWAITING_RETRY
            } else {
                when (getStopReason()) {
                    WorkInfo.STOP_REASON_CONSTRAINT_CONNECTIVITY -> ShizukuReceiverStarter.WorkerState.AWAITING_WIFI
                    WorkInfo.STOP_REASON_CANCELLED_BY_APP -> ShizukuReceiverStarter.WorkerState.STOPPED
                    else -> ShizukuReceiverStarter.WorkerState.AWAITING_RETRY
                }
            }
            ShizukuReceiverStarter.updateNotification(applicationContext, state)
            throw e
        } catch (e: Exception) {
            // Matches the reference implementation (thedjchi/Shizuku): the
            // auto-start worker never terminally fails. Anything below a
            // running binder — adbd restarts, TLS/key flaps, mDNS misses,
            // Wi-Fi bring-up races — heals with backoff, so retry until the
            // binder is up. Failing here strands the device until the next
            // boot or a manual start.
            val ignored = listOf(
                java.io.EOFException::class,
                SecurityException::class,
                TimeoutException::class,
                javax.net.ssl.SSLException::class,
                java.net.UnknownHostException::class
            )
            if (ignored.none { it.isInstance(e) }) showErrorNotification(applicationContext, e)

            if (ShizukuStateMachine.update() == ShizukuStateMachine.State.RUNNING) {
                // Binder arrived during unwind — cancel any stale progress UI, then succeed.
                ShizukuReceiverStarter.updateNotification(applicationContext, ShizukuReceiverStarter.WorkerState.STOPPED)
                return Result.success()
            }
            // Device-side debugging tip: temporarily re-surface the exception here
            // (see docs/DEBUGGING_INSTRUMENTATION.md(; never ship raw exception text
            // user-facing.
            ShizukuReceiverStarter.updateNotification(
                applicationContext,
                ShizukuReceiverStarter.WorkerState.AWAITING_RETRY
            )
            return Result.retry()
        }
    }

    private fun hasDiscoveryPermission(): Boolean {
        val requiredPermission = when {
            Build.VERSION.SDK_INT >= SDK_ANDROID_17 -> ACCESS_LOCAL_NETWORK
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU -> NEARBY_WIFI_DEVICES
            else -> return true
        }
        return applicationContext.checkSelfPermission(requiredPermission) == PackageManager.PERMISSION_GRANTED
    }

    // Opt-in hammer for hostile ROMs: runs AFTER AdbStarter.start (incl. the
    // tcpip:5555 rebind), because some ROMs clear adb_wifi_enabled when legacy
    // TCP mode activates — a write before the bind lands in the wiped window.
    // Shells out through the Shizuku service (same as ADB modules: shell UID),
    // NOT the app ContentResolver — the app UID typically lacks
    // WRITE_SECURE_SETTINGS. Reads first and NEVER writes 0: a manufactured
    // disable event mid-connection makes hostile ROMs tear down the live socket
    // (visible "turns on and off" flapping) — watchdog restarts just re-fire it.

    // Only re-arm with a bare put 1 when the ROM actually wiped it (0 -> 1
    // state change at the provider level, no socket disruption).
    //
    // TIMING MATTERS more than the transport: the ROM wipes the flag
    // asynchronously around the rebind, so an immediate toggle fires too early
    // and gets wiped again. Wait for the wipe to land first, toggle, read the
    // value back, and retry once if the ROM cleared it again.
    private suspend fun reassertWifiFlagIfEnabled() {
        if (!ModuleSettings.isWifiReassertEnabled()) return
        withContext(Dispatchers.IO) {
            try {
                if (!Shizuku.pingBinder()) {
                    Log.d(AppConstants.TAG, "AdbStartWorker: binder down, skipping wifi re-assert")
                    return@withContext
                }
                // Let the ROM's post-bind wipe land before touching the flag.
                delay(3_000)
                if (!Shizuku.pingBinder()) {
                    Log.d(AppConstants.TAG, "AdbStartWorker: binder died during wifi re-assert settle wait")
                    return@withContext
                }
                val service = IShizukuService.Stub.asInterface(Shizuku.getBinder())
                ensureWifiFlag(service)
                delay(1_000)
                var stuck = readWifiFlag()
                if (stuck != 1) {
                    Log.d(AppConstants.TAG, "AdbStartWorker: adb_wifi_enabled read back as $stuck after re-arm, retrying once")
                    delay(2_000)
                    ensureWifiFlag(service)
                    delay(1_000)
                    stuck = readWifiFlag()
                }
                Log.d(AppConstants.TAG, "AdbStartWorker: adb_wifi_enabled final value=$stuck")
            } catch (e: Throwable) {
                Log.d(AppConstants.TAG, "AdbStartWorker: wifi re-assert failed: ${e.message}")
            }
        }
    }

    private suspend fun ensureWifiFlag(service: IShizukuService): Boolean {
        // Read first: if the flag is already armed there is nothing to do —and,
        // vitally, nothing to disturb. A live wireless-debugging session must
        // never see a synthetic 0.
        if (readWifiFlag() == 1) {
            Log.d(AppConstants.TAG, "AdbStartWorker: adb_wifi_enabled already 1, no-op")
            return true
        }
        // Bare re-arm (no 0-first):the ROM cleared the flag (typically to 0),
        // so this single put is a real 0 -> 1 state change at the provider level.
        val process = service.newProcess(
            arrayOf(
                "sh", "-c",
                "settings put global adb_wifi_enabled 1 >/dev/null 2>&1"
            ),
            null,
            null
        )
        val exitCode = withTimeoutOrNull(5_000) {
            runInterruptible { process.waitFor() }
        } ?: run {
            process.destroy()
            Log.d(AppConstants.TAG, "AdbStartWorker: wifi flag re-arm timed out; killed shell")
            -1
        }
        Log.d(AppConstants.TAG, "AdbStartWorker: wifi flag re-arm exit=$exitCode")
        return exitCode == 0
    }

    private fun readWifiFlag(): Int {
        return try {
            Settings.Global.getInt(applicationContext.contentResolver, "adb_wifi_enabled", 0)
        } catch (_: Exception) {
            -1
        }
    }

    private fun showErrorNotification(context: Context, e: Exception) {
        // Use ShizukuReceiverStarter's channel to avoid duplicate channel creation
        ShizukuReceiverStarter.ensureChannel(context)

        val intent = Intent(context, SheveryControlReceiver::class.java).apply {
            action = SheveryControlReceiver.ACTION_START_SERVER
        }
        val pendingIntent = PendingIntent.getBroadcast(
            context, 0x7F010006, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val notification = NotificationCompat.Builder(context, ShizukuReceiverStarter.CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_system_icon)
            .setContentTitle(context.getString(R.string.wadb_error_title))
            .setContentText(context.getString(R.string.wadb_error_notify_dev))
            .setContentIntent(pendingIntent)
            .setSilent(true)
            .build()

        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(ShizukuReceiverStarter.NOTIFICATION_ID, notification)
    }
}

internal fun selectLockedLegacyAdbPort(
    systemPort: Int,
    selectedPort: Int?,
    isListening: (Int) -> Boolean
): Int = sequenceOf(systemPort, selectedPort)
    .filterNotNull()
    .filter { it in 1..65535 }
    .distinct()
    .firstOrNull(isListening) ?: -1

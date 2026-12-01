package moe.shizuku.manager.receiver

import android.Manifest.permission.NEARBY_WIFI_DEVICES
import android.app.KeyguardManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.core.content.ContextCompat
import moe.shizuku.manager.AppConstants
import moe.shizuku.manager.ShizukuSettings
import moe.shizuku.manager.ShizukuSettings.LaunchMethod
import moe.shizuku.manager.adb.AdbArm
import moe.shizuku.manager.utils.EnvironmentUtils
import moe.shizuku.manager.utils.UserHandleCompat
import rikka.shizuku.Shizuku

class BootCompleteReceiver : BroadcastReceiver() {

    companion object {
        private const val KEYGUARD_WAIT_TIMEOUT_MS = 120_000L
        private const val SDK_ANDROID_17 = 37
    }

    override fun onReceive(context: Context, intent: Intent) {
        if (Intent.ACTION_LOCKED_BOOT_COMPLETED != intent.action
            && Intent.ACTION_BOOT_COMPLETED != intent.action) {
            return
        }

        if (!UserHandleCompat.isPrimaryUser(context) || Shizuku.pingBinder()) {
            // Server already alive (or secondary user): still ensure ErrorProtect
            // watchdog keeps running so later deaths are caught.
            try {
                moe.shizuku.manager.service.WatchdogManager.init(context.applicationContext)
                moe.shizuku.manager.service.WatchdogManager.reconcileService(context.applicationContext)
            } catch (_: Throwable) {}
            return
        }

        // Schedule app auto-update check (cheap, no-op if already scheduled)
        moe.shizuku.manager.module.update.SheveryAutoUpdateWorker.maybeSchedule(context)

        val isAdbCandidate = ShizukuSettings.getStartOnBootAdb() && (
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.R ||
            EnvironmentUtils.getAdbTcpPort() > 0 ||
            ShizukuSettings.isTcpMode() ||
            EnvironmentUtils.isTV(context)
        )

        if (isAdbCandidate) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                // Either WRITE_SECURE_SETTINGS (pm grant / granted back by the server
                // after the first start) or Device Owner is enough to arm adbd —
                // see AdbArm. Previously only the permission was accepted, so
                // Device-Owner-only installs bailed out with "no permission" and
                // never reached the start path.
                if (!AdbArm.canArm(context)) {
                    moe.shizuku.manager.service.StartupNotificationManager.showFailed(
                        context,
                        context.getString(moe.shizuku.manager.R.string.notification_startup_no_permission)
                    )
                    return
                }
                // On API 33+ (Android 13+), Wi-Fi/mDNS discovery requires NEARBY_WIFI_DEVICES
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU
                    && context.checkSelfPermission(NEARBY_WIFI_DEVICES) != PackageManager.PERMISSION_GRANTED) {
                    moe.shizuku.manager.service.StartupNotificationManager.showFailed(
                        context,
                        context.getString(moe.shizuku.manager.R.string.notification_startup_no_permission)
                    )
                    return
                }
                // On API 37+ (Android 17+), local network access requires ACCESS_LOCAL_NETWORK.
                // Android 16 (API 36) temporarily uses NEARBY_WIFI_DEVICES as the local-network
                // gate and local network access stays open by default, so requiring
                // ACCESS_LOCAL_NETWORK there would fail on a permission the app never requests
                // below Android 17 (see HomeActivity.buildLocalNetworkPermissionState).
                val ACCESS_LOCAL_NETWORK_PERMISSION = "android.permission.ACCESS_LOCAL_NETWORK"
                if (Build.VERSION.SDK_INT >= SDK_ANDROID_17
                    && context.checkSelfPermission(ACCESS_LOCAL_NETWORK_PERMISSION)
                            != PackageManager.PERMISSION_GRANTED) {
                    moe.shizuku.manager.service.StartupNotificationManager.showFailed(
                        context,
                        context.getString(moe.shizuku.manager.R.string.notification_startup_no_permission)
                    )
                    return
                }
            }
            // Flip the adb switches now — via WRITE_SECURE_SETTINGS or, when that is
            // missing, via Device Owner setGlobalSetting (AdbArm picks whichever the
            // install has) — so the discovery below finds a live wireless session.
            AdbArm.arm(context)

            val tcpPort = EnvironmentUtils.getAdbTcpPort()
            if (tcpPort > 0 && (EnvironmentUtils.isTV(context) || ShizukuSettings.isTcpMode())) {
                ShizukuReceiverStarter.start(context)
            } else {
                val km = context.getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
                val isPreS = Build.VERSION.SDK_INT < Build.VERSION_CODES.S
                if (km != null && km.isKeyguardLocked && isPreS) {
                    handlePreSKeyguard(context, km)
                } else {
                    ShizukuReceiverStarter.start(context)
                }
            }
        } else if (ShizukuSettings.getStartOnBoot()
            && ShizukuSettings.getLastLaunchMode() == LaunchMethod.ROOT) {
            rootStart(context)
        } else {
            Log.w(AppConstants.TAG, "No support start on boot")
        }
    }

    private fun handlePreSKeyguard(context: Context, km: KeyguardManager) {
        Log.i(AppConstants.TAG, "Device locked at boot (pre-S), deferring ADB start until unlock")
        moe.shizuku.manager.service.StartupNotificationManager.showProgress(
            context,
            context.getString(moe.shizuku.manager.R.string.notification_startup_waiting_unlock)
        )

        val appContext = context.applicationContext
        val timeoutHandler = Handler(Looper.getMainLooper())
        var unlockReceiver: BroadcastReceiver? = null
        val timeoutRunnable = Runnable {
            unlockReceiver?.let { r ->
                try { appContext.unregisterReceiver(r) } catch (_: Exception) {}
            }
            moe.shizuku.manager.service.StartupNotificationManager.showFailed(
                appContext,
                appContext.getString(moe.shizuku.manager.R.string.notification_startup_failed)
            )
            Log.w(AppConstants.TAG, "Keyguard timeout on pre-S — aborting ADB boot start")
        }

        timeoutHandler.postDelayed(timeoutRunnable, KEYGUARD_WAIT_TIMEOUT_MS)

        unlockReceiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context, intent: Intent) {
                if (intent.action == Intent.ACTION_USER_PRESENT) {
                    timeoutHandler.removeCallbacks(timeoutRunnable)
                    try { ctx.unregisterReceiver(this) } catch (_: Exception) {}
                    ShizukuReceiverStarter.start(ctx)
                }
            }
        }

        try {
            ContextCompat.registerReceiver(
                appContext,
                unlockReceiver,
                IntentFilter(Intent.ACTION_USER_PRESENT),
                ContextCompat.RECEIVER_EXPORTED
            )
        } catch (e: Exception) {
            Log.w(AppConstants.TAG, "Failed to register unlock receiver", e)
            moe.shizuku.manager.service.StartupNotificationManager.showFailed(
                context,
                context.getString(moe.shizuku.manager.R.string.notification_startup_failed)
            )
            return
        }

        // Re-check keyguard after registration: if user unlocked between
        // the isKeyguardLocked check and the registerReceiver call,
        // the USER_PRESENT broadcast may have already fired and been missed.
        if (!km.isKeyguardLocked) {
            try { appContext.unregisterReceiver(unlockReceiver) } catch (_: Exception) {}
            timeoutHandler.removeCallbacks(timeoutRunnable)
            ShizukuReceiverStarter.start(context)
            return
        }
        // Timeout handles the case where user never unlocks
    }

    private fun rootStart(context: Context) {
        if (!com.topjohnwu.superuser.Shell.getShell().isRoot) {
            com.topjohnwu.superuser.Shell.getCachedShell()?.close()
            return
        }
        try {
            moe.shizuku.manager.utils.ShizukuStateMachine.onStartRequested()
            com.topjohnwu.superuser.Shell.cmd(moe.shizuku.manager.starter.Starter.internalCommand).exec()
        } catch (e: Exception) {
            Log.e(AppConstants.TAG, "Failed to start Shizuku with root on boot", e)
            moe.shizuku.manager.utils.ShizukuStateMachine.onStartFailed()
        }
    }
}

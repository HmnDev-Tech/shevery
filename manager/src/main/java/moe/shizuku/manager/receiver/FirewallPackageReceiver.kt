package moe.shizuku.manager.receiver

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Process
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import moe.shizuku.manager.settings.NetworkFirewallManager
import rikka.shizuku.Shizuku

class FirewallPackageReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return
        val removed = when (intent.action) {
            Intent.ACTION_PACKAGE_FULLY_REMOVED -> true
            Intent.ACTION_PACKAGE_ADDED -> false
            else -> return
        }
        if (intent.getBooleanExtra(Intent.EXTRA_REPLACING, false)) return
        val packageName = intent.data?.schemeSpecificPart ?: return
        if (packageName == context.packageName) return

        if (!removed) {
            if (!NetworkFirewallManager.isAutoFirewallOnInstall() || !Shizuku.pingBinder()) return
            val uid = intent.getIntExtra(Intent.EXTRA_UID, -1)
            if (uid >= 0 && (uid % 100000) < Process.FIRST_APPLICATION_UID) return
        }

        val pendingResult = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            try {
                if (removed) {
                    NetworkFirewallManager.forgetUninstalledPackage(packageName)
                } else {
                    NetworkFirewallManager.setBlocked(packageName, true)
                }
            } finally {
                pendingResult.finish()
            }
        }
    }
}

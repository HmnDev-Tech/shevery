package moe.shizuku.manager.dhizuku

import android.content.Context
import android.content.pm.PackageManager
import android.os.Process
import moe.shizuku.manager.deviceowner.DeviceOwnerManager
import java.util.concurrent.ConcurrentHashMap

object DhizukuAuthManager {

    private const val PREFS_NAME = "dhizuku_permissions"
    private const val LEGACY_GRANTED_UIDS = "granted_uids"
    private const val INSTALL_GRANT_PREFIX = "installed_uid_"

    private val sessionGrants = ConcurrentHashMap<Int, String>()

    @Synchronized
    fun grant(context: Context, uid: Int, packageName: String, onetime: Boolean): Boolean {
        val packages = context.packageManager.getPackagesForUid(uid) ?: return false
        if (packageName !in packages) return false
        val identity = installedIdentity(context.packageManager, uid, packages) ?: return false
        if (onetime) {
            sessionGrants[uid] = identity
        } else {
            preferences(context).edit().putString("$INSTALL_GRANT_PREFIX$uid", identity).apply()
            sessionGrants.remove(uid)
        }
        return true
    }

    fun isOneTime(context: Context, uid: Int): Boolean {
        val grantedIdentity = sessionGrants[uid] ?: return false
        val pm = context.packageManager
        val packages = pm.getPackagesForUid(uid) ?: return false
        return grantedIdentity == installedIdentity(pm, uid, packages)
    }

    @Synchronized
    fun revoke(context: Context, uid: Int) {
        sessionGrants.remove(uid)
        preferences(context).edit().remove("$INSTALL_GRANT_PREFIX$uid").apply()
    }

    fun isGranted(context: Context, uid: Int): Boolean {
        if (uid == Process.myUid()) return true
        val pm = context.packageManager
        val packages = pm.getPackagesForUid(uid) ?: return false
        val session = sessionGrants[uid]
        val persistent = preferences(context).getString("$INSTALL_GRANT_PREFIX$uid", null)
        if (session != null || persistent != null) {
            val identity = installedIdentity(pm, uid, packages)
            if (identity != null && (identity == session || identity == persistent)) return true
        }
        return packages.any { DeviceOwnerManager.getDelegatedScopes(context, it).isNotEmpty() }
    }

    private fun preferences(context: Context) =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).also { prefs ->
            // A UID alone cannot identify the app that originally received a legacy grant.
            if (prefs.contains(LEGACY_GRANTED_UIDS)) prefs.edit().remove(LEGACY_GRANTED_UIDS).apply()
        }

    private fun installedIdentity(pm: PackageManager, uid: Int, packages: Array<String>): String? {
        if (packages.isEmpty()) return null
        val installs = packages.sorted().map { packageName ->
            val info = try {
                pm.getPackageInfo(packageName, 0)
            } catch (_: PackageManager.NameNotFoundException) {
                return null
            }
            if (info.applicationInfo?.uid != uid || info.firstInstallTime <= 0L) return null
            "$packageName:${info.firstInstallTime}"
        }
        return installs.joinToString(",")
    }
}

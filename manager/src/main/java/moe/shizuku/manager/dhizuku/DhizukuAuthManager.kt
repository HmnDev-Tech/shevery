package moe.shizuku.manager.dhizuku

import android.content.Context
import android.content.pm.PackageManager
import android.os.Process
import moe.shizuku.manager.deviceowner.DeviceOwnerManager
import java.util.concurrent.ConcurrentHashMap

object DhizukuAuthManager {

    private const val PREFS_NAME = "dhizuku_permissions"
    private const val LEGACY_GRANTED_UIDS = "granted_uids"
    private const val INSTALL_GRANT_PREFIX = "full_api_uid_"
    private const val OLD_INSTALL_GRANT_PREFIX = "installed_uid_"
    private const val KEY_PAUSED = "bridge_paused"

    fun isPaused(context: Context): Boolean = preferences(context).getBoolean(KEY_PAUSED, false)

    fun isAvailable(context: Context): Boolean =
        DeviceOwnerManager.isOwner(context) && !isPaused(context)

    @Synchronized
    fun setPaused(context: Context, paused: Boolean) {
        preferences(context).edit().putBoolean(KEY_PAUSED, paused).apply()
        if (paused) sessionGrants.clear()
    }

    fun isClient(info: android.content.pm.PackageInfo?): Boolean =
        info?.requestedPermissions.orEmpty().any(::isClientPermission)

    internal fun isClientPermission(permission: String): Boolean =
        permission == "com.rosan.dhizuku.permission.API" || permission == "com.rosan.dhizuku.permission.API_V2"

    fun isLocalClient(context: Context, info: android.content.pm.PackageInfo): Boolean =
        DeviceOwnerManager.isOwner(context) && info.applicationInfo?.uid?.let { uid ->
            context.packageManager.getPackagesForUid(uid)?.contains(info.packageName) == true &&
                (isClient(info) || isGranted(context, uid))
        } == true

    private val sessionGrants = ConcurrentHashMap<Int, String>()

    @Synchronized
    fun grant(context: Context, uid: Int, packageName: String, onetime: Boolean): Boolean {
        if (!isAvailable(context)) return false
        val packages = context.packageManager.getPackagesForUid(uid) ?: return false
        if (packageName !in packages) return false
        val identity = installedIdentity(context.packageManager, uid, packages) ?: return false
        if (onetime) {
            sessionGrants[uid] = identity
        } else {
            preferences(context).edit().remove("$OLD_INSTALL_GRANT_PREFIX$uid").putString("$INSTALL_GRANT_PREFIX$uid", identity).apply()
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
        preferences(context).edit().remove("$INSTALL_GRANT_PREFIX$uid").remove("$OLD_INSTALL_GRANT_PREFIX$uid").apply()
    }

    fun isGranted(context: Context, uid: Int): Boolean {
        if (uid == Process.myUid()) return true
        val pm = context.packageManager
        val packages = pm.getPackagesForUid(uid) ?: return false
        val session = sessionGrants[uid]
        val prefs = preferences(context)
        val persistent = prefs.getString("$INSTALL_GRANT_PREFIX$uid", null)
        val legacy = prefs.getString("$OLD_INSTALL_GRANT_PREFIX$uid", null)
        if (session == null && persistent == null && legacy == null) return false
        val identity = installedIdentity(pm, uid, packages) ?: return false
        if (identity == session || identity == persistent) return true
        // Older builds persisted the same record for both native scoped delegation and
        // unrestricted API grants. Preserve an unambiguous full grant only; fail closed
        // for scoped grants and require explicit consent to use the full API again.
        if (legacy == identity) {
            val allScopes = DeviceOwnerManager.ALL_SCOPES.map { it.scopeName }.toSet()
            return packages.any {
                legacyGrantIsFull(DeviceOwnerManager.getDelegatedScopes(context, it).toSet(), allScopes)
            }
        }
        return false
    }

    internal fun legacyGrantIsFull(scopes: Set<String>, allScopes: Set<String>): Boolean =
        allScopes.isNotEmpty() && scopes == allScopes

    @Synchronized
    fun clearAll(context: Context) {
        sessionGrants.clear()
        preferences(context).edit().clear().apply()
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

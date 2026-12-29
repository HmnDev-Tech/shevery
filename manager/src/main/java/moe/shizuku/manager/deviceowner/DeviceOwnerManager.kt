package moe.shizuku.manager.deviceowner

import android.app.admin.DeviceAdminReceiver
import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.os.Build
import android.os.PersistableBundle
import android.provider.Settings
import android.util.Log
import moe.shizuku.manager.receiver.SheveryDeviceAdminReceiver
import moe.shizuku.manager.utils.Logger.Companion.LOGGER

object DeviceOwnerManager {

    private const val TAG = "DeviceOwnerManager"

    data class DelegatedScope(
        val scopeName: String,
        val label: String,
        val description: String
    )

    val ALL_SCOPES: List<DelegatedScope> by lazy {
        buildList {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                add(
                    DelegatedScope(
                        scopeName = DevicePolicyManager.DELEGATION_APP_RESTRICTIONS,
                        label = "App Restrictions",
                        description = "Allows configuring managed configurations and app restrictions"
                    )
                )
                add(
                    DelegatedScope(
                        scopeName = DevicePolicyManager.DELEGATION_BLOCK_UNINSTALL,
                        label = "Block Uninstall",
                        description = "Allows preventing specified applications from being uninstalled"
                    )
                )
                add(
                    DelegatedScope(
                        scopeName = DevicePolicyManager.DELEGATION_PERMISSION_GRANT,
                        label = "Permission Granting",
                        description = "Allows granting or revoking runtime permissions without user prompts"
                    )
                )
                add(
                    DelegatedScope(
                        scopeName = DevicePolicyManager.DELEGATION_PACKAGE_ACCESS,
                        label = "Package Access (Freeze)",
                        description = "Allows hiding, unhiding, and suspending applications"
                    )
                )
                add(
                    DelegatedScope(
                        scopeName = DevicePolicyManager.DELEGATION_ENABLE_SYSTEM_APP,
                        label = "Enable System Apps",
                        description = "Allows enabling pre-installed disabled system applications"
                    )
                )
                add(
                    DelegatedScope(
                        scopeName = DevicePolicyManager.DELEGATION_CERT_INSTALL,
                        label = "Certificate Installation",
                        description = "Allows installing and managing CA and user certificates"
                    )
                )
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                add(
                    DelegatedScope(
                        scopeName = DevicePolicyManager.DELEGATION_INSTALL_EXISTING_PACKAGE,
                        label = "Install Existing Package",
                        description = "Allows installing existing packages for the current user profile"
                    )
                )
                add(
                    DelegatedScope(
                        scopeName = DevicePolicyManager.DELEGATION_KEEP_UNINSTALLED_PACKAGES,
                        label = "Keep Uninstalled Packages",
                        description = "Allows keeping APKs of uninstalled packages cached on the device"
                    )
                )
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                add(
                    DelegatedScope(
                        scopeName = DevicePolicyManager.DELEGATION_NETWORK_LOGGING,
                        label = "Network Logging",
                        description = "Allows enabling network logging and retrieving network activity logs"
                    )
                )
                add(
                    DelegatedScope(
                        scopeName = DevicePolicyManager.DELEGATION_CERT_SELECTION,
                        label = "Certificate Selection",
                        description = "Allows selecting KeyChain certificates on behalf of requesting apps"
                    )
                )
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                add(
                    DelegatedScope(
                        scopeName = DevicePolicyManager.DELEGATION_SECURITY_LOGGING,
                        label = "Security Logging",
                        description = "Allows enabling security logging and retrieving security audit logs"
                    )
                )
            }
        }
    }

    fun getDpm(context: Context): DevicePolicyManager {
        return context.getSystemService(Context.DEVICE_POLICY_SERVICE) as DevicePolicyManager
    }

    fun getAdminComponent(context: Context): ComponentName {
        return SheveryDeviceAdminReceiver.getComponentName(context)
    }

    fun isOwner(context: Context): Boolean {
        return isDeviceOwner(context) || isProfileOwner(context)
    }

    fun isDeviceOwner(context: Context): Boolean {
        return try {
            val dpm = getDpm(context)
            dpm.isDeviceOwnerApp(context.packageName)
        } catch (_: Exception) {
            false
        }
    }

    fun isProfileOwner(context: Context): Boolean {
        return try {
            val dpm = getDpm(context)
            dpm.isProfileOwnerApp(context.packageName)
        } catch (_: Exception) {
            false
        }
    }

    fun isAdminActive(context: Context): Boolean {
        return try {
            val dpm = getDpm(context)
            dpm.isAdminActive(getAdminComponent(context))
        } catch (_: Exception) {
            false
        }
    }

    fun getAdbCommand(context: Context, asProfileOwner: Boolean = false): String {
        return if (asProfileOwner) getProfileOwnerAdbCommand(context) else getDeviceOwnerAdbCommand(context)
    }

    fun getDeviceOwnerAdbCommand(context: Context): String {
        val cn = getAdminComponent(context).flattenToShortString()
        return "dpm set-device-owner $cn"
    }

    fun getProfileOwnerAdbCommand(context: Context): String {
        val cn = getAdminComponent(context).flattenToShortString()
        return "dpm set-profile-owner $cn"
    }

    /**
     * Write a single Global setting through DevicePolicyManager.setGlobalSetting.
     *
     * AOSP allows `ADB_ENABLED` and `adb_wifi_enabled` (both "0" and "1");
     * anything else (notably `adb_allowed_connection_time`) throws
     * SecurityException and is reported as a failure instead of crashing.
     */
    fun setGlobalSetting(context: Context, setting: String, value: String): Boolean {
        return try {
            val dpm = getDpm(context)
            val admin = getAdminComponent(context)
            dpm.setGlobalSetting(admin, setting, value)
            true
        } catch (e: Exception) {
            Log.e(TAG, "Failed to set $setting=$value via DPM", e)
            false
        }
    }

    fun enableAdbViaDpm(context: Context): Boolean {
        // Same contract as before: the result reflects the ADB_ENABLED write;
        // the wireless-debugging write is best effort (swallowed per key).
        val ok = setGlobalSetting(context, Settings.Global.ADB_ENABLED, "1")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            setGlobalSetting(context, "adb_wifi_enabled", "1")
        }
        return ok
    }

    fun getDelegatedScopes(context: Context, packageName: String): List<String> {
        return try {
            val dpm = getDpm(context)
            val admin = getAdminComponent(context)
            dpm.getDelegatedScopes(admin, packageName)
        } catch (_: Exception) {
            emptyList()
        }
    }

    fun setDelegatedScopes(context: Context, packageName: String, scopes: List<String>): Boolean {
        return try {
            val dpm = getDpm(context)
            val admin = getAdminComponent(context)
            dpm.setDelegatedScopes(admin, packageName, scopes)
            true
        } catch (e: Exception) {
            Log.e(TAG, "Failed to set delegated scopes for $packageName", e)
            false
        }
    }

    fun setApplicationHidden(context: Context, packageName: String, hidden: Boolean): Boolean {
        return try {
            val dpm = getDpm(context)
            val admin = getAdminComponent(context)
            dpm.setApplicationHidden(admin, packageName, hidden)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to set application hidden: $packageName", e)
            false
        }
    }

    fun setPermissionGrantState(
        context: Context,
        packageName: String,
        permission: String,
        grantState: Int
    ): Boolean {
        return try {
            val dpm = getDpm(context)
            val admin = getAdminComponent(context)
            dpm.setPermissionGrantState(admin, packageName, permission, grantState)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to set permission grant state", e)
            false
        }
    }

    fun isStubPackage(context: Context, packageName: String): Boolean {
        if (packageName == "moe.shizuku.privileged.api") return true
        if (packageName == "com.rosan.dhizuku") {
            return try {
                val pi = context.packageManager.getPackageInfo(packageName, 0)
                pi.versionCode >= 1000000000
            } catch (_: Exception) {
                false
            }
        }
        return false
    }

    fun ensureAdminActive(context: Context, targetComponent: ComponentName): Boolean {
        val dpm = getDpm(context)
        if (dpm.isAdminActive(targetComponent)) return true

        try {
            val method = DevicePolicyManager::class.java.getMethod(
                "setActiveAdmin",
                ComponentName::class.java,
                Boolean::class.javaPrimitiveType
            )
            method.isAccessible = true
            method.invoke(dpm, targetComponent, true)
            if (dpm.isAdminActive(targetComponent)) {
                LOGGER.i("Successfully activated admin for ${targetComponent.flattenToString()} via setActiveAdmin(2 args)")
                return true
            }
        } catch (e: Throwable) {
            LOGGER.w("setActiveAdmin(2 args) failed: ${e.message}")
        }

        try {
            val method = DevicePolicyManager::class.java.getMethod(
                "setActiveAdmin",
                ComponentName::class.java,
                Boolean::class.javaPrimitiveType,
                Int::class.javaPrimitiveType
            )
            method.isAccessible = true
            val userId = android.os.Process.myUserHandle().hashCode()
            method.invoke(dpm, targetComponent, true, userId)
            if (dpm.isAdminActive(targetComponent)) {
                LOGGER.i("Successfully activated admin for ${targetComponent.flattenToString()} via setActiveAdmin(3 args)")
                return true
            }
        } catch (e: Throwable) {
            LOGGER.w("setActiveAdmin(3 args) failed: ${e.message}")
        }

        return dpm.isAdminActive(targetComponent)
    }

    fun transferOwnership(context: Context, targetComponent: ComponentName): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) {
            return false
        }
        return try {
            val dpm = getDpm(context)
            val admin = getAdminComponent(context)
            ensureAdminActive(context, targetComponent)
            dpm.transferOwnership(admin, targetComponent, PersistableBundle())
            moe.shizuku.manager.dhizuku.DhizukuAuthManager.clearAll(context)
            LOGGER.i("Transferred Device Ownership to ${targetComponent.flattenToString()}")
            true
        } catch (e: Exception) {
            Log.e(TAG, "Failed to transfer ownership", e)
            LOGGER.e(e, "transferOwnership")
            false
        }
    }

    fun clearOwner(context: Context): Boolean {
        return try {
            val dpm = getDpm(context)
            val admin = getAdminComponent(context)
            var ok = false
            if (isProfileOwner(context)) {
                try {
                    @Suppress("DEPRECATION")
                    dpm.clearProfileOwner(admin)
                    ok = true
                } catch (e: Throwable) {
                    LOGGER.w("clearProfileOwner failed: ${e.message}")
                }
            }
            if (isDeviceOwner(context)) {
                try {
                    dpm.clearDeviceOwnerApp(context.packageName)
                    ok = true
                } catch (e: Throwable) {
                    LOGGER.w("clearDeviceOwnerApp failed: ${e.message}")
                }
            }
            try {
                dpm.removeActiveAdmin(admin)
            } catch (e: Throwable) {
                LOGGER.w("removeActiveAdmin after clearOwner failed: ${e.message}")
            }
            LOGGER.i("Cleared Owner for ${context.packageName}, success=$ok")
            val cleared = !isOwner(context)
            if (cleared) moe.shizuku.manager.dhizuku.DhizukuAuthManager.clearAll(context)
            cleared
        } catch (e: Exception) {
            Log.e(TAG, "Failed to clear owner", e)
            LOGGER.e(e, "clearOwner")
            false
        }
    }

    fun clearDeviceOwner(context: Context): Boolean = clearOwner(context)

    fun activateOwnerViaShizuku(context: Context, asProfileOwner: Boolean = true): Pair<Boolean, String> {
        val binder = rikka.shizuku.Shizuku.getBinder() ?: return false to "Shizuku service is not running"
        return try {
            val service = moe.shizuku.server.IShizukuService.Stub.asInterface(binder)
            val cn = getAdminComponent(context).flattenToShortString()
            val cmd = if (asProfileOwner) "dpm set-profile-owner $cn" else "dpm set-device-owner $cn"
            val process = service.newProcess(arrayOf("sh", "-c", cmd), null, null)
            val exitCode = process.waitFor()
            val err = android.os.ParcelFileDescriptor.AutoCloseInputStream(process.errorStream).bufferedReader().readText().trim()
            val out = android.os.ParcelFileDescriptor.AutoCloseInputStream(process.inputStream).bufferedReader().readText().trim()
            val success = exitCode == 0 && (if (asProfileOwner) isProfileOwner(context) else isDeviceOwner(context))
            if (success) {
                true to (out.ifBlank { "Success" })
            } else {
                false to (err.ifBlank { out.ifBlank { "Command returned exit code $exitCode" } })
            }
        } catch (e: Throwable) {
            LOGGER.e(e, "activateOwnerViaShizuku failed")
            false to (e.message ?: "Unknown error")
        }
    }

    fun isDeviceOwnerWhitelistEnabled(): Boolean {
        return moe.shizuku.manager.ShizukuSettings.isDeviceOwnerWhitelistEnabled()
    }

    fun setDeviceOwnerWhitelistEnabled(enabled: Boolean) {
        moe.shizuku.manager.ShizukuSettings.setDeviceOwnerWhitelistEnabled(enabled)
    }

    data class AdminAppInfo(
        val componentName: ComponentName,
        val packageName: String,
        val label: String,
        val icon: android.graphics.drawable.Drawable?,
        val isActiveAdmin: Boolean
    )

    data class DelegatedAppInfo(
        val packageName: String,
        val label: String,
        val icon: android.graphics.drawable.Drawable?,
        val scopes: List<String>,
        val isDeviceAdmin: Boolean,
        val uid: Int = -1,
        val isDhizukuGranted: Boolean = false,
        val isOneTime: Boolean = false
    )

    fun getEligibleAdminApps(context: Context): List<ApplicationInfo> {
        val pm = context.packageManager
        val adminReceivers = pm.queryBroadcastReceivers(
            android.content.Intent(DeviceAdminReceiver.ACTION_DEVICE_ADMIN_ENABLED),
            PackageManager.GET_META_DATA
        )
        val ownPackage = context.packageName
        return adminReceivers
            .mapNotNull { it.activityInfo?.applicationInfo }
            .filter { it.packageName != ownPackage && !isStubPackage(context, it.packageName) }
            .distinctBy { it.packageName }
    }

    fun getEligibleAdminAppsDetailed(context: Context): List<AdminAppInfo> {
        val pm = context.packageManager
        val dpm = getDpm(context)
        val receivers = pm.queryBroadcastReceivers(
            android.content.Intent(DeviceAdminReceiver.ACTION_DEVICE_ADMIN_ENABLED),
            PackageManager.GET_META_DATA
        )
        val ownPackage = context.packageName
        return receivers.mapNotNull { ri ->
            val ai = ri.activityInfo ?: return@mapNotNull null
            val appInfo = ai.applicationInfo ?: return@mapNotNull null
            if (ai.packageName == ownPackage || isStubPackage(context, ai.packageName)) return@mapNotNull null
            try {
                val adminInfo = android.app.admin.DeviceAdminInfo(context, ri)
                val cn = adminInfo.component
                val isActive = dpm.isAdminActive(cn)
                val label = adminInfo.loadLabel(pm)?.toString() ?: appInfo.loadLabel(pm).toString()
                val icon = adminInfo.loadIcon(pm) ?: appInfo.loadIcon(pm)
                AdminAppInfo(
                    componentName = cn,
                    packageName = ai.packageName,
                    label = label,
                    icon = icon,
                    isActiveAdmin = isActive
                )
            } catch (_: Exception) {
                val cn = ComponentName(ai.packageName, ai.name)
                val isActive = dpm.isAdminActive(cn)
                val label = appInfo.loadLabel(pm).toString()
                val icon = appInfo.loadIcon(pm)
                AdminAppInfo(
                    componentName = cn,
                    packageName = ai.packageName,
                    label = label,
                    icon = icon,
                    isActiveAdmin = isActive
                )
            }
        }.distinctBy { it.componentName }
    }

    fun getDelegationApps(context: Context, dhizukuOnly: Boolean = true): List<DelegatedAppInfo> {
        val pm = context.packageManager
        val ownPackage = context.packageName

        val adminReceivers = pm.queryBroadcastReceivers(
            android.content.Intent(DeviceAdminReceiver.ACTION_DEVICE_ADMIN_ENABLED),
            0
        )
        val adminPkgs = adminReceivers.mapNotNull { it.activityInfo?.packageName }.toSet()

        val dhizukuPermission = "com.rosan.dhizuku.permission.API"
        val dhizukuPermissionV2 = "com.rosan.dhizuku.permission.API_V2"

        val packages = pm.getInstalledPackages(PackageManager.GET_PERMISSIONS)
            .filter { it.packageName != ownPackage && !isStubPackage(context, it.packageName) }

        val filteredPackages = if (dhizukuOnly) {
            packages.filter { pi ->
                val requested = pi.requestedPermissions ?: emptyArray()
                val requestsDhizuku = requested.contains(dhizukuPermission) || requested.contains(dhizukuPermissionV2)
                val hasScopes = getDelegatedScopes(context, pi.packageName).isNotEmpty()
                val isGranted = moe.shizuku.manager.dhizuku.DhizukuAuthManager.isGranted(
                    context,
                    pi.applicationInfo?.uid ?: -1
                )
                requestsDhizuku || hasScopes || isGranted
            }
        } else {
            packages
        }

        return filteredPackages.mapNotNull { pi ->
            val app = pi.applicationInfo ?: return@mapNotNull null
            val scopes = getDelegatedScopes(context, app.packageName)
            val isAdmin = adminPkgs.contains(app.packageName)
            val label = app.loadLabel(pm).toString()
            val icon = try { app.loadIcon(pm) } catch (_: Throwable) { null }
            val isDhizukuGranted = moe.shizuku.manager.dhizuku.DhizukuAuthManager.isGranted(context, app.uid)
            val isOneTime = moe.shizuku.manager.dhizuku.DhizukuAuthManager.isOneTime(context, app.uid)
            DelegatedAppInfo(
                packageName = app.packageName,
                label = label,
                icon = icon,
                scopes = scopes,
                isDeviceAdmin = isAdmin,
                uid = app.uid,
                isDhizukuGranted = isDhizukuGranted,
                isOneTime = isOneTime
            )
        }.sortedWith(
            compareByDescending<DelegatedAppInfo> { it.scopes.isNotEmpty() || it.isDhizukuGranted }
                .thenByDescending { it.isDeviceAdmin }
                .thenBy { it.label.lowercase() }
        )
    }
}

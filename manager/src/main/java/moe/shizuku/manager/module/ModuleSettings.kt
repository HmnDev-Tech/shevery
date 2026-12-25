package moe.shizuku.manager.module

import android.content.SharedPreferences
import androidx.annotation.StringRes
import moe.shizuku.manager.R
import moe.shizuku.manager.ShizukuSettings
import moe.shizuku.manager.module.update.SheveryAppUpdateResult

object ModuleSettings {

    private const val KEY_ACCESS_MODE = "adb_modules_access_mode"
    private const val KEY_ALLOW_BACKGROUND_ACTIONS = "adb_modules_allow_background_actions"
    private const val KEY_CUSTOM_ACTION = "adb_modules_custom_action"
    private const val KEY_UPDATE_FREQUENCY = "adb_modules_update_frequency"
    private const val KEY_INSTALL_MODE = "adb_modules_install_mode"
    private const val KEY_CATALOG_ENABLED = "adb_modules_catalog_enabled"
    private const val KEY_CUSTOM_SERVICE = "adb_modules_custom_service"
    private const val KEY_CUSTOM_WEB_BRIDGE = "adb_modules_custom_web_bridge"
    private const val KEY_CUSTOM_WEB_NETWORK = "adb_modules_custom_web_network"
    private const val KEY_CUSTOM_WEB_DOWNLOAD = "adb_modules_custom_web_download"
    private const val KEY_RECOMMAND_WEBUI = "adb_modules_recommand_webui"
    private const val KEY_RECOMMAND_ACTION = "adb_modules_recommand_action"
    internal const val KEY_MODULE_PRIVILEGES = "adb_modules_execution_privileges"
    internal const val KEY_TRUSTED_MODULES = "adb_modules_trusted_modules"
    private const val KEY_CONNECTOR_ENABLED = "shizuku_connector_enabled"
    private const val KEY_VERBOSE_LOGGING = "shizuku_verbose_logging"
    private const val KEY_NOTIFY_DEATH = "shizuku_notify_service_death"
    private const val KEY_NOTIFY_RECOVERY = "shizuku_notify_recovery"
    private const val KEY_AUTO_REFRESH_RESUME = "shizuku_auto_refresh_resume"
    private const val KEY_ERROR_PROTECT = "shizuku_error_protect"
    // Legacy watchdog prefs from before the toggle consolidation (PR #186).
    private const val KEY_LEGACY_KEEP_ALIVE = "shizuku_keep_alive"
    private const val KEY_LEGACY_AUTO_RESTART = "shizuku_auto_restart_on_crash"
    private const val KEY_COMPAT_STUB = "shizuku_compat_stub"
    private const val KEY_WIFI_REASSERT = "shizuku_wifi_adb_reassert"

    // Experimental (Extras > Experimental) — new experimental toggles.
    private const val KEY_EXP_SERVICE_HAPTICS = "exp_service_state_haptics"
    private const val KEY_EXP_SHOW_UPTIME = "exp_show_service_uptime"
    private const val KEY_EXP_KEEP_SCREEN_STARTING = "exp_keep_screen_on_starting"


    enum class AccessMode(
        val value: String,
        @param:StringRes val labelRes: Int,
        @param:StringRes val summaryRes: Int
    ) {
        SAFE(
            "safe",
            R.string.modules_access_mode_safe,
            R.string.modules_access_mode_safe_summary
        ),
        CUSTOM(
            "custom",
            R.string.modules_access_mode_custom,
            R.string.modules_access_mode_custom_summary
        ),
        FULL(
            "full",
            R.string.modules_access_mode_full,
            R.string.modules_access_mode_full_summary
        );

        companion object {
            fun fromValue(value: String?): AccessMode {
                return entries.firstOrNull { it.value == value } ?: SAFE
            }
        }
    }

    data class CustomPermissions(
        val action: Boolean,
        val service: Boolean,
        val webBridge: Boolean,
        val webNetwork: Boolean,
        val webDownload: Boolean
    )

    fun getAccessMode(): AccessMode {
        return AccessMode.fromValue(
            ShizukuSettings.getPreferences().getString(KEY_ACCESS_MODE, AccessMode.FULL.value)
        )
    }

    fun setAccessMode(mode: AccessMode) {
        ShizukuSettings.getPreferences().edit().putString(KEY_ACCESS_MODE, mode.value).apply()
    }

    fun allowBackgroundActions(): Boolean {
        return ShizukuSettings.getPreferences().getBoolean(KEY_ALLOW_BACKGROUND_ACTIONS, false)
    }

    fun setAllowBackgroundActions(value: Boolean) {
        ShizukuSettings.getPreferences().edit().putBoolean(KEY_ALLOW_BACKGROUND_ACTIONS, value).apply()
    }

    fun getCustomPermissions(): CustomPermissions {
        val prefs = ShizukuSettings.getPreferences()
        return CustomPermissions(
            action = prefs.getBoolean(KEY_CUSTOM_ACTION, false),
            service = prefs.getBoolean(KEY_CUSTOM_SERVICE, false),
            webBridge = prefs.getBoolean(KEY_CUSTOM_WEB_BRIDGE, false),
            webNetwork = prefs.getBoolean(KEY_CUSTOM_WEB_NETWORK, false),
            webDownload = prefs.getBoolean(KEY_CUSTOM_WEB_DOWNLOAD, false)
        )
    }

    fun setCustomPermissions(value: CustomPermissions) {
        ShizukuSettings.getPreferences().edit()
            .putBoolean(KEY_CUSTOM_ACTION, value.action)
            .putBoolean(KEY_CUSTOM_SERVICE, value.service)
            .putBoolean(KEY_CUSTOM_WEB_BRIDGE, value.webBridge)
            .putBoolean(KEY_CUSTOM_WEB_NETWORK, value.webNetwork)
            .putBoolean(KEY_CUSTOM_WEB_DOWNLOAD, value.webDownload)
            .apply()
    }

    fun canRunAction(): Boolean {
        return when (getAccessMode()) {
            AccessMode.SAFE -> false
            AccessMode.FULL -> true
            AccessMode.CUSTOM -> getCustomPermissions().action
        }
    }

    fun canRunAction(module: AdbModule): Boolean {
        return module.enabled && (isModuleTrusted(module.id) || canRunAction())
    }

    fun canRunService(): Boolean {
        return when (getAccessMode()) {
            AccessMode.SAFE -> false
            AccessMode.FULL -> true
            AccessMode.CUSTOM -> getCustomPermissions().service
        }
    }

    fun canRunService(module: AdbModule): Boolean {
        return module.enabled && (isModuleTrusted(module.id) || canRunService())
    }

    fun canExposeWebBridge(): Boolean {
        return when (getAccessMode()) {
            AccessMode.SAFE -> false
            AccessMode.FULL -> true
            AccessMode.CUSTOM -> getCustomPermissions().webBridge
        }
    }

    fun canExposeWebBridge(module: AdbModule): Boolean {
        return module.enabled && (isModuleTrusted(module.id) || canExposeWebBridge())
    }

    fun canUseWebNetwork(): Boolean {
        return when (getAccessMode()) {
            AccessMode.SAFE -> false
            AccessMode.FULL -> false
            AccessMode.CUSTOM -> getCustomPermissions().webNetwork
        }
    }

    fun canUseWebNetwork(module: AdbModule): Boolean {
        return isModuleTrusted(module.id) || canUseWebNetwork()
    }

    fun canDownloadWebFiles(): Boolean {
        return when (getAccessMode()) {
            AccessMode.SAFE -> false
            AccessMode.FULL -> true
            AccessMode.CUSTOM -> getCustomPermissions().webDownload
        }
    }

    fun canDownloadWebFiles(module: AdbModule): Boolean {
        return isModuleTrusted(module.id) || canDownloadWebFiles()
    }

    fun canRunBackground(module: AdbModule): Boolean {
        return isModuleTrusted(module.id) || allowBackgroundActions()
    }

    fun getModulePrivilege(moduleId: String): ModulePrivilege {
        val entry = ShizukuSettings.getPreferences().getStringSet(KEY_MODULE_PRIVILEGES, emptySet())
            .orEmpty().firstOrNull { it.startsWith("$moduleId:") }
        return ModulePrivilege.entries.firstOrNull { it.name == entry?.substringAfter(':') }
            ?: ModulePrivilege.ADB
    }

    @Synchronized
    internal fun setModulePrivilege(moduleId: String, privilege: ModulePrivilege) {
        require(AdbModuleManager.isValidModuleId(moduleId))
        if (getModulePrivilege(moduleId) == privilege) return
        val prefs = ShizukuSettings.getPreferences()
        val entries = prefs.getStringSet(KEY_MODULE_PRIVILEGES, emptySet()).orEmpty()
            .filterNot { it.startsWith("$moduleId:") }.toMutableSet()
        if (privilege != ModulePrivilege.ADB) entries.add("$moduleId:${privilege.name}")
        check(prefs.edit().putStringSet(KEY_MODULE_PRIVILEGES, entries).commit()) {
            "Unable to save module execution privileges."
        }
    }

    fun isModuleTrusted(moduleId: String): Boolean {
        return ShizukuSettings.getPreferences()
            .getStringSet(KEY_TRUSTED_MODULES, emptySet())
            ?.contains(moduleId)
            ?: false
    }

    @Synchronized
    fun setModuleTrusted(moduleId: String, trusted: Boolean, persistNow: Boolean = false) {
        val prefs = ShizukuSettings.getPreferences()
        val current = prefs.getStringSet(KEY_TRUSTED_MODULES, emptySet()).orEmpty().toMutableSet()
        if (trusted) {
            current += moduleId
        } else {
            current -= moduleId
        }
        val editor = prefs.edit().putStringSet(KEY_TRUSTED_MODULES, current)
        if (persistNow) {
            check(editor.commit()) { "Unable to save module trust settings." }
        } else {
            editor.apply()
        }
    }

    @Synchronized
    fun clearTrustedModules(persistNow: Boolean = false) {
        val editor = ShizukuSettings.getPreferences().edit().remove(KEY_TRUSTED_MODULES)
        if (persistNow) {
            check(editor.commit()) { "Unable to clear module trust settings." }
        } else {
            editor.apply()
        }
    }

    fun recommandForWebUi(): Boolean {
        return ShizukuSettings.getPreferences().getBoolean(KEY_RECOMMAND_WEBUI, false)
    }

    fun setRecommandForWebUi(value: Boolean) {
        ShizukuSettings.getPreferences().edit().putBoolean(KEY_RECOMMAND_WEBUI, value).apply()
    }

    fun recommandForAction(): Boolean {
        return ShizukuSettings.getPreferences().getBoolean(KEY_RECOMMAND_ACTION, false)
    }

    fun setRecommandForAction(value: Boolean) {
        ShizukuSettings.getPreferences().edit().putBoolean(KEY_RECOMMAND_ACTION, value).apply()
    }

    fun isConnectorEnabled(): Boolean {
        return ShizukuSettings.getPreferences().getBoolean(KEY_CONNECTOR_ENABLED, false)
    }

    fun setConnectorEnabled(value: Boolean) {
        ShizukuSettings.getPreferences().edit().putBoolean(KEY_CONNECTOR_ENABLED, value).apply()
    }

    fun isVerboseLogging(): Boolean {
        return ShizukuSettings.getPreferences().getBoolean(KEY_VERBOSE_LOGGING, false)
    }

    fun setVerboseLogging(value: Boolean) {
        ShizukuSettings.getPreferences().edit().putBoolean(KEY_VERBOSE_LOGGING, value).apply()
    }

    fun isNotifyOnServiceDeath(): Boolean {
        return ShizukuSettings.getPreferences().getBoolean(KEY_NOTIFY_DEATH, true)
    }

    fun setNotifyOnServiceDeath(value: Boolean) {
        ShizukuSettings.getPreferences().edit().putBoolean(KEY_NOTIFY_DEATH, value).apply()
    }

    fun isNotifyOnRecovery(): Boolean {
        return ShizukuSettings.getPreferences().getBoolean(KEY_NOTIFY_RECOVERY, false)
    }

    fun setNotifyOnRecovery(value: Boolean) {
        ShizukuSettings.getPreferences().edit().putBoolean(KEY_NOTIFY_RECOVERY, value).apply()
    }

    fun isAutoRefreshOnResume(): Boolean {
        return ShizukuSettings.getPreferences().getBoolean(KEY_AUTO_REFRESH_RESUME, true)
    }

    fun setAutoRefreshOnResume(value: Boolean) {
        ShizukuSettings.getPreferences().edit().putBoolean(KEY_AUTO_REFRESH_RESUME, value).apply()
    }

    fun isWatchdogEnabled(): Boolean {
        return ShizukuSettings.getPreferences().getBoolean(KEY_ERROR_PROTECT, true)
    }

    fun setWatchdogEnabled(value: Boolean) {
        ShizukuSettings.getPreferences().edit().putBoolean(KEY_ERROR_PROTECT, value).apply()
    }

    // Maps pre-consolidation watchdog prefs (PR #186（ into the single master toggle.
    // Users who had the legacy keep-alive or auto-restart prefs enabled but Watchdog
    // off would otherwise silently lose watchdog coverage after updating.

    fun migrateLegacyWatchdogPrefs() {
        val prefs = ShizukuSettings.getPreferences()
        if (prefs.getBoolean(KEY_ERROR_PROTECT, true)) return
        val legacyEnabled = prefs.getBoolean(KEY_LEGACY_KEEP_ALIVE, false) ||
            prefs.getBoolean(KEY_LEGACY_AUTO_RESTART, false)
        if (legacyEnabled) {
            prefs.edit().putBoolean(KEY_ERROR_PROTECT, true)
                .remove(KEY_LEGACY_KEEP_ALIVE)
                .remove(KEY_LEGACY_AUTO_RESTART)
                .apply()
        }
    }

    fun isCompatibilityStubEnabled(): Boolean {
        return ShizukuSettings.getPreferences().getBoolean(KEY_COMPAT_STUB, false)
    }

    fun setCompatibilityStubEnabled(value: Boolean) {
        ShizukuSettings.getPreferences().edit().putBoolean(KEY_COMPAT_STUB, value).apply()
    }

    // Off by default: only ROMs that silently clear adb_wifi_enabled (legacy
    // TCP mode in use, or on lock) need the 0 -> 1 toggle during ADB start.
    fun isWifiReassertEnabled(): Boolean {
        return ShizukuSettings.getPreferences().getBoolean(KEY_WIFI_REASSERT, false)
    }

    fun setWifiReassertEnabled(value: Boolean) {
        ShizukuSettings.getPreferences().edit().putBoolean(KEY_WIFI_REASSERT, value).apply()
    }

    // Experimental (Extras > Experimental). New opt-in behaviors shipped behind
    // flags so they can mature before becoming regular settings; all default off.

    fun isServiceStateHapticsEnabled(): Boolean {
        return ShizukuSettings.getPreferences().getBoolean(KEY_EXP_SERVICE_HAPTICS, false)
    }

    fun setServiceStateHapticsEnabled(value: Boolean) {
        ShizukuSettings.getPreferences().edit().putBoolean(KEY_EXP_SERVICE_HAPTICS, value).apply()
    }

    fun isServiceUptimeShown(): Boolean {
        return ShizukuSettings.getPreferences().getBoolean(KEY_EXP_SHOW_UPTIME, false)
    }

    fun setServiceUptimeShown(value: Boolean) {
        ShizukuSettings.getPreferences().edit().putBoolean(KEY_EXP_SHOW_UPTIME, value).apply()
    }

    fun isKeepScreenOnWhileStarting(): Boolean {
        return ShizukuSettings.getPreferences().getBoolean(KEY_EXP_KEEP_SCREEN_STARTING, false)
    }

    fun setKeepScreenOnWhileStarting(value: Boolean) {
        ShizukuSettings.getPreferences().edit().putBoolean(KEY_EXP_KEEP_SCREEN_STARTING, value).apply()
    }

    enum class UpdateFrequency(val value: String) {
        MANUAL("manual"),
        DAILY("daily"),
        WEEKLY("weekly");

        companion object {
            fun fromValue(value: String?): UpdateFrequency {
                return entries.firstOrNull { it.value == value } ?: MANUAL
            }
        }
    }

    enum class InstallMode(val value: String) {
        SOURCES("sources"),
        RELEASE("release");

        companion object {
            fun fromValue(value: String?): InstallMode {
                return entries.firstOrNull { it.value == value } ?: SOURCES
            }
        }
    }

    fun getUpdateFrequency(): UpdateFrequency {
        return UpdateFrequency.fromValue(
            ShizukuSettings.getPreferences().getString(KEY_UPDATE_FREQUENCY, UpdateFrequency.MANUAL.value)
        )
    }

    fun setUpdateFrequency(freq: UpdateFrequency) {
        ShizukuSettings.getPreferences().edit().putString(KEY_UPDATE_FREQUENCY, freq.value).apply()
    }

    fun getInstallMode(): InstallMode {
        return InstallMode.fromValue(
            ShizukuSettings.getPreferences().getString(KEY_INSTALL_MODE, InstallMode.SOURCES.value)
        )
    }

    fun setInstallMode(mode: InstallMode) {
        ShizukuSettings.getPreferences().edit().putString(KEY_INSTALL_MODE, mode.value).apply()
    }

    fun isCatalogEnabled(): Boolean {
        return ShizukuSettings.getPreferences().getBoolean(KEY_CATALOG_ENABLED, true)
    }

    fun setCatalogEnabled(enabled: Boolean) {
        ShizukuSettings.getPreferences().edit().putBoolean(KEY_CATALOG_ENABLED, enabled).apply()
    }

    // Shevery App Update Settings
    private const val KEY_APP_UPDATE_CHANNEL = "app_update_channel"
    private const val KEY_APP_UPDATE_AUTO_CHECK = "app_update_auto_check"
    private const val KEY_APP_UPDATE_FREQUENCY = "app_update_frequency"
    private const val KEY_APP_USE_DEVICE_INSTALLER = "app_update_use_device_installer"
    private const val KEY_APP_LAST_CHECK_TIME = "app_last_check_time"

    enum class AppUpdateChannel(
        val value: String,
        @param:StringRes val labelRes: Int
    ) {
        STABLE("stable", R.string.app_update_channel_stable),
        BETA_PRE_RELEASE("beta", R.string.app_update_channel_beta);

        companion object {
            fun fromValue(value: String?): AppUpdateChannel {
                return entries.firstOrNull { it.value == value } ?: STABLE
            }
        }
    }

    fun getAppUpdateChannel(): AppUpdateChannel {
        return AppUpdateChannel.fromValue(
            ShizukuSettings.getPreferences().getString(KEY_APP_UPDATE_CHANNEL, AppUpdateChannel.STABLE.value)
        )
    }

    @Synchronized
    fun setAppUpdateChannel(channel: AppUpdateChannel) {
        if (channel == getAppUpdateChannel()) return
        ShizukuSettings.getPreferences().edit()
            .putString(KEY_APP_UPDATE_CHANNEL, channel.value)
            .remove(KEY_APP_LAST_CHECK_TIME)
            .removePendingUpdate()
            .apply()
    }

    fun useDeviceUpdateInstaller(): Boolean =
        ShizukuSettings.getPreferences().getBoolean(KEY_APP_USE_DEVICE_INSTALLER, false)

    fun setUseDeviceUpdateInstaller(enabled: Boolean) {
        ShizukuSettings.getPreferences().edit().putBoolean(KEY_APP_USE_DEVICE_INSTALLER, enabled).apply()
    }

    fun isAppUpdateAutoCheckEnabled(): Boolean {
        return ShizukuSettings.getPreferences().getBoolean(KEY_APP_UPDATE_AUTO_CHECK, true)
    }

    fun setAppUpdateAutoCheckEnabled(enabled: Boolean) {
        ShizukuSettings.getPreferences().edit().putBoolean(KEY_APP_UPDATE_AUTO_CHECK, enabled).apply()
    }

    fun getAppUpdateFrequency(): UpdateFrequency {
        return UpdateFrequency.fromValue(
            ShizukuSettings.getPreferences().getString(KEY_APP_UPDATE_FREQUENCY, UpdateFrequency.DAILY.value)
        )
    }

    fun setAppUpdateFrequency(freq: UpdateFrequency) {
        ShizukuSettings.getPreferences().edit().putString(KEY_APP_UPDATE_FREQUENCY, freq.value).apply()
    }

    fun getAppLastCheckTime(): Long {
        return ShizukuSettings.getPreferences().getLong(KEY_APP_LAST_CHECK_TIME, 0L)
    }

    /** Persist a successful check only if it still belongs to the selected channel. */
    @Synchronized
    internal fun recordAppUpdateCheck(
        channel: AppUpdateChannel,
        result: SheveryAppUpdateResult,
        checkedAt: Long = System.currentTimeMillis()
    ): Boolean {
        if (channel != getAppUpdateChannel()) return false
        if (result.error != null) return true   // An error is not evidence that a release disappeared.
        val editor = ShizukuSettings.getPreferences().edit().putLong(KEY_APP_LAST_CHECK_TIME, checkedAt)
        val version = result.latestVersion?.takeIf { it.isNotBlank() }
        val url = result.downloadUrl?.takeIf { it.isNotBlank() }
        if (result.hasUpdate && version != null && url != null &&
            (channel != AppUpdateChannel.STABLE || !result.isPreRelease)
        ) {
            editor.putString(KEY_APP_PENDING_UPDATE_VERSION, version)
                .putString(KEY_APP_PENDING_UPDATE_URL, url)
                .putString(KEY_APP_PENDING_UPDATE_PAGE, result.htmlUrl)
                .putString(KEY_APP_PENDING_UPDATE_CHANNEL, channel.value)
                .putBoolean(KEY_APP_PENDING_UPDATE_PRERELEASE, result.isPreRelease)
                .remove(KEY_APP_PENDING_UPDATE_DETECTED_AT)
        } else {
            editor.removePendingUpdate()
        }
        editor.apply()
        return true
    }

    private const val PENDING_UPDATE_PREFIX = "app_pending_update_"
    private const val KEY_APP_PENDING_UPDATE_VERSION = "${PENDING_UPDATE_PREFIX}version"
    private const val KEY_APP_PENDING_UPDATE_URL = "${PENDING_UPDATE_PREFIX}url"
    private const val KEY_APP_PENDING_UPDATE_PAGE = "${PENDING_UPDATE_PREFIX}page"
    private const val KEY_APP_PENDING_UPDATE_CHANNEL = "${PENDING_UPDATE_PREFIX}channel"
    private const val KEY_APP_PENDING_UPDATE_PRERELEASE = "${PENDING_UPDATE_PREFIX}prerelease"
    private const val KEY_APP_PENDING_UPDATE_DETECTED_AT = "${PENDING_UPDATE_PREFIX}detected_at" // legacy

    internal data class PendingAppUpdate(
        val version: String,
        val url: String,
        val pageUrl: String?,
        val isPreRelease: Boolean
    )

    @Synchronized
    internal fun getPendingUpdate(): PendingAppUpdate? {
        val prefs = ShizukuSettings.getPreferences()
        val channel = getAppUpdateChannel()
        if (prefs.getString(KEY_APP_PENDING_UPDATE_CHANNEL, null) != channel.value) return null
        // Legacy records omitted their channel and release type. Do not assume they are stable.
        if (!prefs.contains(KEY_APP_PENDING_UPDATE_PRERELEASE)) return null
        val isPreRelease = prefs.getBoolean(KEY_APP_PENDING_UPDATE_PRERELEASE, false)
        if (channel == AppUpdateChannel.STABLE && isPreRelease) return null
        return PendingAppUpdate(
            version = prefs.getString(KEY_APP_PENDING_UPDATE_VERSION, null)?.takeIf { it.isNotBlank() } ?: return null,
            url = prefs.getString(KEY_APP_PENDING_UPDATE_URL, null)?.takeIf { it.isNotBlank() } ?: return null,
            pageUrl = prefs.getString(KEY_APP_PENDING_UPDATE_PAGE, null),
            isPreRelease = isPreRelease
        )
    }

    internal fun isPendingUpdatePreference(key: String?) =
        key == null || key == KEY_APP_UPDATE_CHANNEL || key.startsWith(PENDING_UPDATE_PREFIX)

    @Synchronized
    fun clearPendingUpdate() {
        ShizukuSettings.getPreferences().edit().removePendingUpdate().apply()
    }

    private fun SharedPreferences.Editor.removePendingUpdate() =
        remove(KEY_APP_PENDING_UPDATE_VERSION)
            .remove(KEY_APP_PENDING_UPDATE_URL)
            .remove(KEY_APP_PENDING_UPDATE_PAGE)
            .remove(KEY_APP_PENDING_UPDATE_CHANNEL)
            .remove(KEY_APP_PENDING_UPDATE_PRERELEASE)
            .remove(KEY_APP_PENDING_UPDATE_DETECTED_AT)
}

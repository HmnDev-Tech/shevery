package moe.shizuku.manager.settings

import android.app.Application
import android.content.Context
import android.os.Build
import android.os.IBinder
import android.os.ParcelFileDescriptor
import android.os.Process
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import moe.shizuku.manager.ShizukuSettings
import moe.shizuku.server.IShizukuService
import rikka.shizuku.Shizuku
import java.util.concurrent.TimeUnit

object NetworkFirewallManager {

    private const val KEY_BLOCKED_PACKAGES = "network_firewall_blocked_packages"
    private const val KEY_AUTO_FIREWALL_ON_INSTALL = "network_firewall_auto_on_install"
    private val changes = MutableStateFlow(0L)
    val ruleChanges = changes.asStateFlow()

    fun init(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R ||
            Application.getProcessName() != context.packageName
        ) return
        var scheduledBinder: IBinder? = null
        var restoreJob: Job? = null
        val scope = CoroutineScope(Dispatchers.IO)
        Shizuku.addBinderReceivedListenerSticky {
            val binder = Shizuku.getBinder() ?: return@addBinderReceivedListenerSticky
            if (scheduledBinder === binder) return@addBinderReceivedListenerSticky
            scheduledBinder = binder
            restoreJob?.cancel()
            restoreJob = scope.launch {
                if (restoreSavedRules(context, binder)) {
                    delay(2_000)
                    restoreSavedRules(context, binder)
                }
                changes.update { it + 1 }
            }
        }
        Shizuku.addBinderDeadListener {
            scheduledBinder = null
            restoreJob?.cancel()
            changes.update { it + 1 }
        }
    }

    @Suppress("DEPRECATION")
    private fun restoreSavedRules(context: Context, binder: IBinder): Boolean {
        val saved = savedBlockedPackages()
        if (saved.isEmpty()) return false
        val applications = runCatching { context.packageManager.getInstalledApplications(0) }
            .getOrElse { return true }
        val installed = applications.asSequence()
            .filter { it.packageName != context.packageName && (it.uid % 100_000) >= Process.FIRST_APPLICATION_UID }
            .map { it.packageName }
            .toSet()
        var failed = false
        for (packageName in saved intersect installed) {
            synchronized(this) {
                if (Shizuku.getBinder() !== binder || !binder.isBinderAlive) return false
                if (packageName in savedBlockedPackages() &&
                    !applyFirewallRule(packageName, blocked = true) { runCommand(binder, it) }
                ) failed = true
            }
        }
        return failed
    }

    fun isAutoFirewallOnInstall(): Boolean =
        ShizukuSettings.getPreferences()
            .getBoolean(KEY_AUTO_FIREWALL_ON_INSTALL, false)

    fun setAutoFirewallOnInstall(enabled: Boolean) {
        ShizukuSettings.getPreferences().edit()
            .putBoolean(KEY_AUTO_FIREWALL_ON_INSTALL, enabled)
            .apply()
    }

    fun savedBlockedPackages(): Set<String> =
        ShizukuSettings.getPreferences()
            .getStringSet(KEY_BLOCKED_PACKAGES, emptySet())
            .orEmpty()
            .toSet()

    @Synchronized
    fun effectiveBlockedPackages(installedPackages: Set<String>): Set<String> {
        val tracked = savedBlockedPackages() intersect installedPackages
        val binder = Shizuku.getBinder() ?: return emptySet()
        if (tracked.isEmpty() || !isChainEnabled { runCommand(binder, it) }) return emptySet()
        return tracked.filterTo(mutableSetOf()) {
            packageNamePattern.matches(it) && isPackageBlocked(it) { command -> runCommand(binder, command) } == true
        }
    }

    @Synchronized
    fun setBlocked(packageName: String, blocked: Boolean): Boolean {
        val binder = Shizuku.getBinder() ?: return false
        if (!applyFirewallRule(packageName, blocked) { runCommand(binder, it) }) return false

        saveRule(packageName, blocked)
        changes.update { it + 1 }
        return true
    }

    @Synchronized
    fun forgetUninstalledPackage(packageName: String) {
        if (saveRule(packageName, blocked = false)) changes.update { it + 1 }
    }

    private fun saveRule(packageName: String, blocked: Boolean): Boolean {
        val packages = savedBlockedPackages().toMutableSet()
        val changed = if (blocked) packages.add(packageName) else packages.remove(packageName)
        if (!changed) return false
        ShizukuSettings.getPreferences().edit()
            .putStringSet(KEY_BLOCKED_PACKAGES, packages)
            .apply()
        return true
    }

    private fun runCommand(binder: IBinder, command: String): String? = runCatching {
        val service = IShizukuService.Stub.asInterface(binder)
        val process = service.newProcess(arrayOf("sh", "-c", command), null, null)
        try {
            if (!process.waitForTimeout(5L, TimeUnit.SECONDS.name) || process.exitValue() != 0) {
                return null
            }
            ParcelFileDescriptor.AutoCloseInputStream(process.inputStream)
                .bufferedReader()
                .use { it.readText() }
        } finally {
            process.destroy()
        }
    }.getOrNull()
}

private val packageNamePattern = Regex("[A-Za-z0-9_]+(?:\\.[A-Za-z0-9_]+)+")

internal fun applyFirewallRule(packageName: String, blocked: Boolean, runCommand: (String) -> String?): Boolean {
    if (!packageNamePattern.matches(packageName)) return false
    val current = isPackageBlocked(packageName, runCommand) ?: return false

    if (blocked && !isChainEnabled(runCommand)) {
        if (runCommand("cmd connectivity set-chain3-enabled true") == null || !isChainEnabled(runCommand)) {
            return false
        }
    }
    if (current == blocked) return true

    if (runCommand("cmd connectivity set-package-networking-enabled ${!blocked} $packageName") == null) {
        return false
    }
    return isPackageBlocked(packageName, runCommand) == blocked
}

private fun isChainEnabled(runCommand: (String) -> String?): Boolean =
    runCommand("cmd connectivity get-chain3-enabled")?.trim() == "chain:enabled"

private fun isPackageBlocked(packageName: String, runCommand: (String) -> String?): Boolean? =
    when (runCommand("cmd connectivity get-package-networking-enabled $packageName")?.trim()) {
        "$packageName:deny" -> true
        "$packageName:allow" -> false
        else -> null
    }

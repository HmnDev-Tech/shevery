package moe.shizuku.manager.accessibility

import android.accessibilityservice.AccessibilityServiceInfo
import android.content.ComponentName
import android.content.Context
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import androidx.annotation.VisibleForTesting
import kotlinx.coroutines.delay

/**
 * Core controller for accessibility service management.
 *
 * Reads and writes [Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES] directly
 * via the ContentResolver. Shevery holds WRITE_SECURE_SETTINGS (granted via
 * Shizuku/ADB), so no shell command is needed — this is synchronous, atomic,
 * and matches exactly how the reference app works.
 *
 * The enabled list is a colon-separated string of flattened ComponentNames:
 *   "com.example/com.example.MyService:com.other/com.other.Svc"
 *
 * ComponentName.flattenToString() produces "pkg/pkg.ServiceName" — the exact
 * format the system stores. ComponentName.unflattenFromString() reverses it.
 */
object AccessibilityManager {

    private const val TAG = "AccessibilityManager"
    private const val KEY = Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
    private const val ENABLED_FLAG = Settings.Secure.ACCESSIBILITY_ENABLED

    internal const val REBIND_DELAY_MS = 500L
    internal const val REBIND_COOLDOWN_MS = 30_000L

    private val rebindLock = Any()
    private val lastRebindAtMs = mutableMapOf<ComponentName, Long>()
    private val cyclingServices = mutableSetOf<ComponentName>()

    @VisibleForTesting
    internal fun resetRebindState() {
        synchronized(rebindLock) {
            lastRebindAtMs.clear()
            cyclingServices.clear()
        }
    }

    // -----------------------------------------------------------------
    // Reads
    // -----------------------------------------------------------------

    /**
     * Returns the set of enabled service ComponentNames, parsed from
     * [Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES]. Uses the app's
     * own ContentResolver — NOT filtered by package visibility, because
     * we're reading a settings string, not querying PackageManager.
     */
    fun getEnabledServices(context: Context): Set<ComponentName> {
        val raw = Settings.Secure.getString(context.contentResolver, KEY) ?: return emptySet()
        if (raw.isBlank()) return emptySet()
        return raw.split(':')
            .filter { it.isNotBlank() }
            .mapNotNull { ComponentName.unflattenFromString(it) }
            .toSet()
    }

    /** Returns true if [serviceId] (flattenToString format) is currently enabled. */
    fun isServiceEnabled(context: Context, serviceId: String): Boolean {
        val target = ComponentName.unflattenFromString(serviceId) ?: return false
        return getEnabledServices(context).contains(target)
    }

    // -----------------------------------------------------------------
    // Writes (synchronous, atomic)
    // -----------------------------------------------------------------

    /**
     * Enable [serviceId] (flattenToString format). Atomically reads the
     * current list, adds the service, and writes back.
     */
    fun enableService(context: Context, serviceId: String): Boolean {
        val cn = ComponentName.unflattenFromString(serviceId) ?: run {
            Log.w(TAG, "Cannot parse service id: $serviceId")
            return false
        }
        val enabled = getEnabledServices(context).toMutableSet()
        val added = enabled.add(cn)
        val ok = if (added) writeServices(context, enabled) else true
        if (ok) {
            ensureAccessibilityEnabled(context)
        }
        return ok
    }

    /**
     * Disable [serviceId] (flattenToString format). Atomically reads the
     * current list, removes the service, and writes back.
     */
    fun disableService(context: Context, serviceId: String): Boolean {
        val cn = ComponentName.unflattenFromString(serviceId) ?: run {
            Log.w(TAG, "Cannot parse service id: $serviceId")
            return false
        }
        val enabled = getEnabledServices(context).toMutableSet()
        if (!enabled.remove(cn)) return true // already disabled
        return writeServices(context, enabled)
    }

    /**
     * Re-enable every pinned-but-missing service. Returns the list that was
     * restored (empty if nothing needed restoring or the write failed).
     */
    fun restorePinnedServices(context: Context): List<String> {
        val pinned = getInstalledPinnedServices(context) ?: return emptyList()
        if (pinned.isEmpty()) return emptyList()

        val enabled = getEnabledServices(context).toMutableSet()
        val missing = synchronized(rebindLock) {
            pinned.filter { it !in enabled && it !in cyclingServices }
        }
        if (missing.isEmpty()) {
            if (pinned.any { it in enabled }) {
                ensureAccessibilityEnabled(context)
            }
            return emptyList()
        }

        enabled.addAll(missing)
        if (writeServices(context, enabled)) {
            ensureAccessibilityEnabled(context)
            Log.d(TAG, "Restored pinned accessibility services: $missing")
            return missing.map { it.flattenToString() }
        }
        Log.w(TAG, "Failed to restore pinned accessibility services: $missing")
        return emptyList()
    }

    /**
     * Restore missing pinned services and force-rebind pinned services that are
     * listed in [Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES] but not actually
     * bound ("Not working. Tap for info.") by toggling them off, waiting
     * [rebindDelayMs], and toggling them back on.
     */
    suspend fun restorePinnedServicesAsync(
        context: Context,
        rebindDelayMs: Long = REBIND_DELAY_MS,
        nowMs: () -> Long = { SystemClock.elapsedRealtime() },
        sleep: suspend (Long) -> Unit = { delay(it) }
    ): List<String> {
        val systemManager = context.getSystemService(android.view.accessibility.AccessibilityManager::class.java)
            ?: return emptyList()
        val pinned = getInstalledPinnedServices(context, systemManager) ?: return emptyList()
        if (pinned.isEmpty()) return emptyList()

        val enabled = getEnabledServices(context)
        val active = getActiveServices(systemManager)
        val now = nowMs()

        val missing: List<ComponentName>
        val toCycle: List<ComponentName>
        synchronized(rebindLock) {
            if (active != null) {
                active.forEach { lastRebindAtMs.remove(it) }
            }
            missing = pinned.filter { it !in enabled && it !in cyclingServices }
            toCycle = if (active == null) {
                emptyList()
            } else {
                pinned.filter { cn ->
                    if (cn !in enabled || cn in active || cn in cyclingServices) {
                        false
                    } else {
                        val last = lastRebindAtMs[cn]
                        last == null || (now - last) >= REBIND_COOLDOWN_MS
                    }
                }
            }
            toCycle.forEach {
                cyclingServices.add(it)
                lastRebindAtMs[it] = now
            }
        }

        if (missing.isEmpty() && toCycle.isEmpty()) {
            if (pinned.any { it in enabled }) {
                ensureAccessibilityEnabled(context)
            }
            return emptyList()
        }

        if (toCycle.isEmpty()) {
            val updated = enabled.toMutableSet().apply { addAll(missing) }
            return if (writeServices(context, updated)) {
                ensureAccessibilityEnabled(context)
                Log.d(TAG, "Restored pinned accessibility services: $missing")
                missing.map { it.flattenToString() }
            } else {
                Log.w(TAG, "Failed to restore pinned accessibility services: $missing")
                emptyList()
            }
        }

        val toCycleSet = toCycle.toSet()
        var reenabled = false
        try {
            val disabled = enabled.toMutableSet().apply { removeAll(toCycleSet) }
            if (!writeServices(context, disabled)) {
                Log.w(TAG, "Failed to disable stuck accessibility services: $toCycle")
                reenabled = true
                return emptyList()
            }

            if (rebindDelayMs > 0L) {
                sleep(rebindDelayMs)
            }

            val restored = reEnablePinnedServices(context, missing + toCycle)
            reenabled = true
            if (restored.isNotEmpty()) {
                Log.d(TAG, "Recovered pinned accessibility services: $restored")
            }
            return restored
        } finally {
            if (!reenabled) {
                // Never leave stuck services disabled if the coroutine is cancelled mid-cycle.
                reEnablePinnedServices(context, missing + toCycle)
            }
            synchronized(rebindLock) {
                cyclingServices.removeAll(toCycleSet)
            }
        }
    }

    // -----------------------------------------------------------------
    // Helpers
    // -----------------------------------------------------------------

    private fun getInstalledPinnedServices(
        context: Context,
        systemManager: android.view.accessibility.AccessibilityManager? =
            context.getSystemService(android.view.accessibility.AccessibilityManager::class.java)
    ): Set<ComponentName>? {
        systemManager ?: return null
        val pinnedRaw = AccessibilityKeepAliveStore.getKeepAliveIds()
        if (pinnedRaw.isEmpty()) return emptySet()

        val installed = systemManager.installedAccessibilityServiceList.map {
            val service = it.resolveInfo.serviceInfo
            ComponentName(service.packageName, service.name)
        }.toSet()

        return pinnedRaw.mapNotNull(ComponentName::unflattenFromString)
            .filter { it in installed }
            .toSet()
    }

    private fun getActiveServices(
        systemManager: android.view.accessibility.AccessibilityManager
    ): Set<ComponentName>? {
        return try {
            systemManager.getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_ALL_MASK)
                .mapNotNull { info ->
                    val service = info.resolveInfo?.serviceInfo ?: return@mapNotNull null
                    ComponentName(service.packageName, service.name)
                }
                .toSet()
        } catch (e: RuntimeException) {
            Log.w(TAG, "Failed to query active accessibility services: ${e.message}")
            null
        }
    }

    private fun reEnablePinnedServices(
        context: Context,
        candidates: List<ComponentName>
    ): List<String> {
        val currentPinned = AccessibilityKeepAliveStore.getKeepAliveIds()
            .mapNotNull(ComponentName::unflattenFromString)
            .toSet()
        val toRestore = candidates
            .distinct()
            .filter { it in currentPinned }
        if (toRestore.isEmpty()) return emptyList()

        val currentEnabled = getEnabledServices(context).toMutableSet()
        currentEnabled.addAll(toRestore)
        return if (writeServices(context, currentEnabled)) {
            ensureAccessibilityEnabled(context)
            toRestore.map { it.flattenToString() }
        } else {
            Log.w(TAG, "Failed to re-enable pinned accessibility services: $toRestore")
            emptyList()
        }
    }

    private fun ensureAccessibilityEnabled(context: Context) {
        try {
            if (Settings.Secure.getInt(context.contentResolver, ENABLED_FLAG, 0) != 1) {
                Settings.Secure.putInt(context.contentResolver, ENABLED_FLAG, 1)
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed to enable accessibility master flag: ${e.message}")
        }
    }

    // -----------------------------------------------------------------
    // Low-level write
    // -----------------------------------------------------------------

    /**
     * Writes the full set of enabled services to Settings.Secure.
     */
    private fun writeServices(context: Context, services: Set<ComponentName>): Boolean {
        val value = services.joinToString(":") { it.flattenToString() }
        val ok = try {
            Settings.Secure.putString(context.contentResolver, KEY, value)
        } catch (e: Exception) {
            Log.w(TAG, "Failed to write enabled accessibility services: ${e.message}")
            false
        }
        if (ok) {
            Log.d(TAG, "Wrote enabled accessibility services (${services.size})")
        }
        return ok
    }
}

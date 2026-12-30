package moe.shizuku.manager.errorprotect

import android.content.Context
import android.os.IBinder
import android.os.Parcel
import java.util.concurrent.atomic.AtomicBoolean
import moe.shizuku.manager.ShizukuSettings
import moe.shizuku.manager.accessibility.AccessibilityKeepAliveStore
import moe.shizuku.manager.accessibility.AccessibilityManager
import moe.shizuku.manager.utils.Logger.Companion.LOGGER
import rikka.shizuku.Shizuku
import rikka.shizuku.ShizukuApiConstants
import rikka.shizuku.server.ServerConstants

object ErrorProtectClient {

    private const val KEY_ERROR_PROTECT_ENABLED = "shizuku_error_protect"
    private const val KEY_ERROR_PROTECT_PENDING_SYNC = "errorprotect_pending_sync"

    private val initialized = AtomicBoolean(false)

    private val binderReceivedListener = Shizuku.OnBinderReceivedListener {
        syncWithServer()
    }

    fun init() {
        if (!initialized.compareAndSet(false, true)) return
        Shizuku.addBinderReceivedListenerSticky(binderReceivedListener)
    }

    internal fun recoverPinnedAccessibility(context: Context): List<String> {
        if (!AccessibilityKeepAliveStore.isKeepAliveEnabled()) return emptyList()
        return try {
            AccessibilityManager.restorePinnedServices(context)
        } catch (e: RuntimeException) {
            LOGGER.w(e, "ErrorProtect: accessibility recovery failed")
            emptyList()
        }
    }

    internal suspend fun recoverPinnedAccessibilityAsync(context: Context): List<String> {
        if (!AccessibilityKeepAliveStore.isKeepAliveEnabled()) return emptyList()
        return try {
            AccessibilityManager.restorePinnedServicesAsync(context)
        } catch (e: RuntimeException) {
            LOGGER.w(e, "ErrorProtect: accessibility recovery failed")
            emptyList()
        }
    }

    fun isServerAvailable(): Boolean {
        return try {
            Shizuku.pingBinder()
        } catch (_: Throwable) {
            false
        }
    }

    fun isEnabled(): Boolean {
        val prefs = try {
            ShizukuSettings.getPreferences()
        } catch (_: Throwable) {
            null
        }
        val cached = prefs?.getBoolean(KEY_ERROR_PROTECT_ENABLED, true) ?: true
        val pendingSync = prefs?.getBoolean(KEY_ERROR_PROTECT_PENDING_SYNC, false) ?: false

        val binder = Shizuku.getBinder()
        if (binder == null || !binder.pingBinder()) {
            return cached
        }

        if (pendingSync && sendSetEnabledTransaction(binder, cached)) {
            prefs?.edit()?.putBoolean(KEY_ERROR_PROTECT_PENDING_SYNC, false)?.apply()
            return cached
        }

        val remoteEnabled = sendGetEnabledTransaction(binder) ?: return cached
        prefs?.edit()
            ?.putBoolean(KEY_ERROR_PROTECT_ENABLED, remoteEnabled)
            ?.putBoolean(KEY_ERROR_PROTECT_PENDING_SYNC, false)
            ?.apply()
        return remoteEnabled
    }

    fun setEnabled(enabled: Boolean): Boolean {
        val prefs = try {
            ShizukuSettings.getPreferences()
        } catch (_: Throwable) {
            null
        }

        val binder = Shizuku.getBinder()
        val appliedToServer = if (binder != null && binder.pingBinder()) {
            sendSetEnabledTransaction(binder, enabled)
        } else {
            false
        }

        prefs?.edit()
            ?.putBoolean(KEY_ERROR_PROTECT_ENABLED, enabled)
            ?.putBoolean(KEY_ERROR_PROTECT_PENDING_SYNC, !appliedToServer)
            ?.apply()

        return appliedToServer
    }

    fun syncWithServer() {
        val prefs = try {
            ShizukuSettings.getPreferences()
        } catch (_: Throwable) {
            return
        }
        val binder = Shizuku.getBinder()
        if (binder == null || !binder.pingBinder()) return

        val pendingSync = prefs.getBoolean(KEY_ERROR_PROTECT_PENDING_SYNC, false)
        if (pendingSync) {
            val desired = prefs.getBoolean(KEY_ERROR_PROTECT_ENABLED, true)
            if (sendSetEnabledTransaction(binder, desired)) {
                prefs.edit().putBoolean(KEY_ERROR_PROTECT_PENDING_SYNC, false).apply()
            }
        } else {
            val remoteEnabled = sendGetEnabledTransaction(binder) ?: return
            prefs.edit().putBoolean(KEY_ERROR_PROTECT_ENABLED, remoteEnabled).apply()
        }
    }

    private fun sendGetEnabledTransaction(binder: IBinder): Boolean? {
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        return try {
            data.writeInterfaceToken(ShizukuApiConstants.BINDER_DESCRIPTOR)
            val ok = binder.transact(ServerConstants.BINDER_TRANSACTION_getErrorProtectEnabled, data, reply, 0)
            if (!ok) return null
            reply.readException()
            reply.readInt() != 0
        } catch (t: Throwable) {
            LOGGER.w(t, "ErrorProtectClient: getErrorProtectEnabled failed")
            null
        } finally {
            data.recycle()
            reply.recycle()
        }
    }

    private fun sendSetEnabledTransaction(binder: IBinder, enabled: Boolean): Boolean {
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        return try {
            data.writeInterfaceToken(ShizukuApiConstants.BINDER_DESCRIPTOR)
            data.writeInt(if (enabled) 1 else 0)
            val ok = binder.transact(ServerConstants.BINDER_TRANSACTION_setErrorProtectEnabled, data, reply, 0)
            if (!ok) return false
            reply.readException()
            true
        } catch (t: Throwable) {
            LOGGER.w(t, "ErrorProtectClient: setErrorProtectEnabled(%s) failed", enabled.toString())
            false
        } finally {
            data.recycle()
            reply.recycle()
        }
    }
}

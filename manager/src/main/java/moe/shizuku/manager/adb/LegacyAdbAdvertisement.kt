package moe.shizuku.manager.adb

import android.app.Application
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import android.util.Log
import androidx.annotation.RequiresApi
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import moe.shizuku.manager.ShizukuSettings
import moe.shizuku.manager.utils.EnvironmentUtils
import rikka.shizuku.Shizuku
import java.util.UUID

object LegacyAdbAdvertisement {
    const val LOCAL_NETWORK_PERMISSION = "android.permission.ACCESS_LOCAL_NETWORK"
    private const val ENABLED = "legacy_adb_advertisement"
    private const val INSTANCE_NAME = "legacy_adb_instance_name"
    private const val TAG = "LegacyAdbAdvertisement"
    private val advertisedName = MutableStateFlow<String?>(null)
    val serviceName = advertisedName.asStateFlow()

    fun isEnabled(): Boolean = ShizukuSettings.getPreferences().getBoolean(ENABLED, false)

    fun setEnabled(enabled: Boolean) {
        ShizukuSettings.getPreferences().edit().putBoolean(ENABLED, enabled).apply()
    }

    fun init(app: Application) {
        if (Build.VERSION.SDK_INT < 33 || Application.getProcessName() != app.packageName) return
        Publisher(app).start()
    }

    @RequiresApi(33)
    private class Publisher(private val app: Application) :
        SharedPreferences.OnSharedPreferenceChangeListener {
        private val connectivity = app.getSystemService(ConnectivityManager::class.java)
        private val nsd = app.getSystemService(NsdManager::class.java)
        private val preferences = ShizukuSettings.getPreferences()
        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        private var monitor: Job? = null
        private var registration: Registration? = null

        fun start() {
            preferences.registerOnSharedPreferenceChangeListener(this)
            Shizuku.addBinderReceivedListenerSticky { updateMonitoring() }
            Shizuku.addBinderDeadListener { updateMonitoring() }
            updateMonitoring()
        }

        override fun onSharedPreferenceChanged(preferences: SharedPreferences, key: String?) {
            if (key == ENABLED || key == ShizukuSettings.TCP_MODE || key == null) updateMonitoring()
        }

        private fun updateMonitoring() {
            scope.launch {
                if (!shouldAdvertise()) {
                    monitor?.cancel()
                    monitor = null
                    registration?.withdraw()
                } else if (monitor?.isActive != true) {
                    monitor = launch {
                        while (isActive) {
                            reconcile(withContext(Dispatchers.IO) { endpoint() })
                            delay(5_000)
                        }
                    }
                }
            }
        }

        private fun shouldAdvertise(): Boolean =
            isEnabled() && ShizukuSettings.isTcpMode() && Shizuku.pingBinder() &&
                ShizukuSettings.getLastLaunchMode() == ShizukuSettings.LaunchMethod.ADB

        private fun endpoint(): Endpoint? {
            if (!shouldAdvertise()) return null
            if (Build.VERSION.SDK_INT >= 37 && app.checkSelfPermission(
                    LOCAL_NETWORK_PERMISSION
                ) != PackageManager.PERMISSION_GRANTED
            ) return null
            val network = connectivity.activeNetwork ?: return null
            val capabilities = connectivity.getNetworkCapabilities(network) ?: return null
            if (!capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) &&
                !capabilities.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
            ) return null
            val port = EnvironmentUtils.getAdbTcpPort()
            if (port !in 1..65535 || port != ShizukuSettings.getLastAdbPort() ||
                !EnvironmentUtils.isAdbPortLive(port)
            ) return null
            return Endpoint(network, port)
        }

        private fun reconcile(endpoint: Endpoint?) {
            val active = registration
            if (active != null) {
                if (active.endpoint != endpoint || active.withdrawing) active.withdraw()
                return
            }
            if (endpoint == null || !shouldAdvertise()) return
            val name = preferences.getString(INSTANCE_NAME, null) ?: (
                "shevery-" + UUID.randomUUID().toString().take(8)
            ).also { preferences.edit().putString(INSTANCE_NAME, it).apply() }
            val info = NsdServiceInfo().apply {
                serviceName = name
                serviceType = "_adb._tcp"
                network = endpoint.network
                port = endpoint.port
            }
            val listener = Registration(endpoint)
            registration = listener
            try {
                nsd.registerService(info, NsdManager.PROTOCOL_DNS_SD, app.mainExecutor, listener)
            } catch (e: RuntimeException) {
                registration = null
                Log.w(TAG, "Unable to register Legacy ADB service", e)
            }
        }

        private inner class Registration(val endpoint: Endpoint) : NsdManager.RegistrationListener {
            var withdrawing = false
                private set

            fun withdraw() {
                advertisedName.value = null
                if (withdrawing) return
                withdrawing = true
                try {
                    nsd.unregisterService(this)
                } catch (e: IllegalArgumentException) {
                    clear()
                }
            }

            override fun onServiceRegistered(info: NsdServiceInfo) {
                if (registration === this && !withdrawing && shouldAdvertise()) {
                    advertisedName.value = info.serviceName
                }
            }

            override fun onRegistrationFailed(info: NsdServiceInfo, errorCode: Int) {
                Log.w(TAG, "Legacy ADB registration failed: $errorCode")
                clear()
            }

            override fun onServiceUnregistered(info: NsdServiceInfo) = clear()

            override fun onUnregistrationFailed(info: NsdServiceInfo, errorCode: Int) {
                Log.w(TAG, "Legacy ADB withdrawal failed: $errorCode")
                clear()
            }

            private fun clear() {
                if (registration === this) {
                    advertisedName.value = null
                    registration = null
                }
            }
        }

        private data class Endpoint(val network: Network, val port: Int)
    }
}

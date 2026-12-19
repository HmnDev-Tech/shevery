package moe.shizuku.manager.lab

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorManager
import android.os.Build
import android.provider.Settings
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import moe.shizuku.manager.BuildConfig
import moe.shizuku.manager.R
import moe.shizuku.manager.ShizukuSettings
import moe.shizuku.manager.accessibility.AccessibilityKeepAliveStore
import moe.shizuku.manager.about.VersionWelcome
import moe.shizuku.manager.adb.AdbArm
import moe.shizuku.manager.app.ThemeHelper
import moe.shizuku.manager.guide.LocalShakeGuideActive
import moe.shizuku.manager.guide.ShakeDetector
import moe.shizuku.manager.guide.ShakeSensitivity
import moe.shizuku.manager.logs.DiagnosticReportDialog
import moe.shizuku.manager.module.ModuleSettings
import moe.shizuku.manager.ui.compose.ExpressiveSegmentedItem
import moe.shizuku.manager.ui.compose.ExpressiveSegmentedSection
import moe.shizuku.manager.ui.compose.ExpressiveSegmentedToggle
import rikka.shizuku.Shizuku

internal fun diagnosticBundle(vararg lines: String) = lines.joinToString("\n")

internal fun debuggingStatusLabel(raw: Int?): Int = when (raw) {
    1 -> R.string.lab_status_enabled
    0 -> R.string.lab_status_disabled
    else -> R.string.lab_status_unavailable
}

private fun deviceInformation(context: Context): String = diagnosticBundle(
    context.getString(R.string.lab_device_model, Build.MANUFACTURER, Build.MODEL),
    context.getString(R.string.lab_device_android, Build.VERSION.RELEASE, Build.VERSION.SDK_INT),
    context.getString(R.string.lab_device_abis, Build.SUPPORTED_ABIS.joinToString()),
    context.getString(R.string.lab_device_app, BuildConfig.VERSION_NAME, BuildConfig.VERSION_CODE),
    context.getString(R.string.lab_device_package, context.packageName)
)

private fun debuggingStatus(context: Context): String {
    fun status(setting: String): String {
        val raw = runCatching { Settings.Global.getInt(context.contentResolver, setting) }.getOrNull()
        return context.getString(debuggingStatusLabel(raw))
    }

    val unavailable = context.getString(R.string.lab_status_unavailable)
    val wireless = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
        status(AdbArm.ADB_WIFI_ENABLED)
    } else {
        unavailable
    }
    val tcp = context.getString(debuggingStatusLabel(if (ShizukuSettings.isTcpMode()) 1 else 0))
    return diagnosticBundle(
        context.getString(R.string.lab_debug_usb, status(Settings.Global.ADB_ENABLED)),
        context.getString(R.string.lab_debug_wireless, wireless),
        context.getString(R.string.lab_debug_tcp, tcp),
        context.getString(R.string.lab_debug_configured_port, ShizukuSettings.getTcpModePort())
    )
}

@Composable
internal fun LabContent(calibrating: Boolean, onCalibratingChange: (Boolean) -> Unit) {
    val context = LocalContext.current
    var sensitivity by remember { mutableIntStateOf(ShizukuSettings.shakeSensitivity()) }
    var hits by remember { mutableIntStateOf(0) }
    var report by rememberSaveable { mutableStateOf<Pair<Int, String>?>(null) }
    var black by remember { mutableStateOf(ThemeHelper.isBlackNightTheme(context)) }
    var reduced by remember { mutableStateOf(ShizukuSettings.reducedExpressiveMotion()) }
    var welcome by remember { mutableStateOf(VersionWelcome.isEnabled()) }
    var quickCheck by remember { mutableStateOf(AccessibilityKeepAliveStore.isQuickCheckEnabled()) }
    var embeddedRish by remember { mutableStateOf(ShizukuSettings.isEmbeddedRishEnabled()) }
    val detector = remember(context, sensitivity) {
        ShakeDetector(context.applicationContext, ShakeSensitivity.entries[sensitivity]) { hits++ }
    }
    val hasSensor = remember(context) {
        context.getSystemService(SensorManager::class.java)?.getDefaultSensor(Sensor.TYPE_ACCELEROMETER) != null
    }
    val listening = calibrating && LocalShakeGuideActive.current && LocalWindowInfo.current.isWindowFocused
    LifecycleResumeEffect(listening, detector) {
        if (listening) detector.start()
        onPauseOrDispose { detector.stop() }
    }
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        ExpressiveSegmentedSection(stringResource(R.string.lab_calibration)) {
            val choices = listOf(R.string.lab_shake_low, R.string.lab_shake_medium, R.string.lab_shake_high)
            choices.forEachIndexed { index, label ->
                val preset = ShakeSensitivity.entries[index]
                ExpressiveSegmentedToggle(
                    index, choices.size + 1, icon = null, title = stringResource(label), checked = index == sensitivity,
                    summary = stringResource(R.string.lab_shake_preset, preset.threshold, preset.peaks),
                    onCheckedChange = {
                        sensitivity = index
                        ShizukuSettings.setShakeSensitivity(index)
                    }
                )
            }
            ExpressiveSegmentedItem(3, 4, null, stringResource(if (calibrating) R.string.lab_test_stop else R.string.lab_test_start),
                enabled = hasSensor,
                summary = if (hasSensor) stringResource(R.string.lab_test_hits, hits)
                else stringResource(R.string.guide_shake_unavailable),
                onClick = { if (!calibrating) hits = 0; onCalibratingChange(!calibrating) })
        }
        ExpressiveSegmentedSection(stringResource(R.string.settings_appearance)) {
            ExpressiveSegmentedToggle(0, 2, null, stringResource(R.string.settings_black_night_theme), black, onCheckedChange = {
                black = it
                ShizukuSettings.getPreferences().edit().putBoolean(ThemeHelper.KEY_BLACK_NIGHT_THEME, it).apply()
            }, summary = stringResource(R.string.settings_black_night_theme_summary))
            ExpressiveSegmentedToggle(1, 2, null, stringResource(R.string.lab_reduced_motion), reduced, onCheckedChange = {
                reduced = it
                ShizukuSettings.setReducedExpressiveMotion(it)
            }, summary = stringResource(R.string.lab_reduced_motion_summary))
        }
        ExpressiveSegmentedSection(stringResource(R.string.lab_behavior_title)) {
            ExpressiveSegmentedToggle(
                0, 2, null, stringResource(R.string.lab_version_welcome), welcome,
                summary = stringResource(R.string.lab_version_welcome_summary),
                onCheckedChange = { welcome = it; VersionWelcome.setEnabled(it) }
            )
            ExpressiveSegmentedToggle(
                1, 2, null, stringResource(R.string.lab_accessibility_quick_check), quickCheck,
                summary = stringResource(R.string.lab_accessibility_quick_check_summary),
                onCheckedChange = { quickCheck = it; AccessibilityKeepAliveStore.setQuickCheckEnabled(it) }
            )
        }
        ExpressiveSegmentedSection(stringResource(R.string.comput_local)) {
            ExpressiveSegmentedToggle(
                0, 1, null, stringResource(R.string.lab_embedded_rish), embeddedRish,
                summary = stringResource(R.string.lab_embedded_rish_summary),
                onCheckedChange = { embeddedRish = it; ShizukuSettings.setEmbeddedRishEnabled(it) }
            )
        }
        ExpressiveSegmentedSection(stringResource(R.string.home_diagnostics_title)) {
            ExpressiveSegmentedItem(0, 3, R.drawable.ic_baseline_link_24, stringResource(R.string.lab_ipc_title),
                summary = stringResource(R.string.lab_ipc_summary),
                onClick = {
                    onCalibratingChange(false)
                    val connected = Shizuku.pingBinder()
                    val binder = if (connected) context.getString(R.string.lab_binder_connected,
                        runCatching { Shizuku.getUid() }.getOrDefault(-1)) else context.getString(R.string.lab_binder_disconnected)
                    val sheveryBinder = context.getString(if (com.hamondev.shevery.api.SheveryPrivilege.pingBinder())
                        R.string.lab_shevery_connected else R.string.lab_shevery_disconnected)
                    report = R.string.lab_ipc_title to diagnosticBundle(binder, sheveryBinder, context.getString(
                        if (ModuleSettings.isConnectorEnabled()) R.string.lab_connectors_on else R.string.lab_connectors_off))
                })
            ExpressiveSegmentedItem(
                index = 1, count = 3,
                icon = R.drawable.ic_system_icon,
                title = stringResource(R.string.lab_device_info_title),
                summary = stringResource(R.string.lab_device_info_summary),
                onClick = {
                    onCalibratingChange(false)
                    report = R.string.lab_device_info_title to deviceInformation(context)
                }
            )
            ExpressiveSegmentedItem(
                index = 2, count = 3,
                icon = R.drawable.ic_adb_24dp,
                title = stringResource(R.string.lab_debug_status_title),
                summary = stringResource(R.string.lab_debug_status_summary),
                onClick = {
                    onCalibratingChange(false)
                    report = R.string.lab_debug_status_title to debuggingStatus(context)
                }
            )
        }
    }
    report?.let { (title, body) ->
        DiagnosticReportDialog(stringResource(title), body, onDismiss = { report = null })
    }
}

package moe.shizuku.manager.logs

import android.content.Context
import android.os.Build
import android.os.Process
import moe.shizuku.manager.BuildConfig
import moe.shizuku.manager.ShizukuSettings
import moe.shizuku.manager.module.ModuleSettings
import moe.shizuku.manager.service.WatchdogManager
import rikka.shizuku.Shizuku
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

internal fun collectSheveryLogs(context: Context): LogReport {
    val timestampFormat = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS Z", Locale.US)
    val timestamp = timestampFormat.format(Date())
    val versionName = runCatching {
        context.packageManager.getPackageInfo(context.packageName, 0).versionName ?: BuildConfig.VERSION_NAME
    }.getOrDefault(BuildConfig.VERSION_NAME)

    val myPid = Process.myPid()
    val myUid = Process.myUid()
    val diagnostics = buildString {
        appendLine("Generated: $timestamp")
        appendLine("Package: ${context.packageName}")
        appendLine("Version: $versionName (${BuildConfig.VERSION_CODE}, ${BuildConfig.BUILD_TYPE})")
        appendLine("Process: pid=$myPid uid=$myUid")
        appendLine("Device: ${Build.MANUFACTURER} ${Build.MODEL} (${Build.DEVICE})")
        appendLine("Android: ${Build.VERSION.RELEASE} (SDK ${Build.VERSION.SDK_INT}, ${Build.SUPPORTED_ABIS.joinToString()})")
        appendLine(
            "Settings: tcpMode=${ShizukuSettings.isTcpMode()} (port=${ShizukuSettings.getTcpModePort()}), " +
                "classicNav=${ShizukuSettings.isClassicNav()}, " +
                "motionBlur=${ShizukuSettings.isMotionBlurEnabled()}, " +
                "autoscaleApp=${ShizukuSettings.isAutoscaleAppEnabled()}, " +
                "verboseLogging=${ModuleSettings.isVerboseLogging()}, " +
                "watchdog=${ModuleSettings.isWatchdogEnabled()}"
        )
        val binderAlive = runCatching { Shizuku.pingBinder() }.getOrDefault(false)
        val serverUid = if (binderAlive) runCatching { Shizuku.getUid() }.getOrNull() else null
        val serverApi = if (binderAlive) runCatching { Shizuku.getVersion() }.getOrNull() else null
        appendLine("Binder: ${if (binderAlive) "alive (uid=$serverUid, api=$serverApi)" else "stopped"}")
        WatchdogManager.lastBinderLossDiagnostic?.let {
            appendLine(formatBinderLossDiagnostic(it, timestampFormat))
        }
    }.trimEnd()

    val lines = readLogcatLines()
    return LogReport(diagnostics, parseSheveryLogs(lines.orEmpty(), myPid), logcatAvailable = lines != null)
}

internal fun formatBinderLossDiagnostic(
    loss: WatchdogManager.BinderLossDiagnostic,
    timestampFormat: SimpleDateFormat
): String {
    val launchMode = when (loss.lastLaunchMode) {
        ShizukuSettings.LaunchMethod.ADB -> "ADB"
        ShizukuSettings.LaunchMethod.ROOT -> "root"
        else -> "unknown"
    }
    return "Last unexpected Binder loss observed by manager: ${timestampFormat.format(Date(loss.timestampMillis))}, " +
        "interactive=${loss.interactive ?: "unknown"}, keyguardLocked=${loss.keyguardLocked ?: "unknown"}, " +
        "lastLaunchMode=$launchMode, tcpMode=${loss.tcpMode}"
}

private fun readLogcatLines(): List<String>? {
    val commands = listOf(
        listOf("logcat", "-b", "main,system,crash", "-d", "-v", "threadtime", "-t", "1200"),
        listOf("logcat", "-d", "-v", "threadtime", "-t", "1200")
    )
    for (cmd in commands) {
        val output = runCatching {
            val process = ProcessBuilder(cmd)
                .redirectErrorStream(true)
                .start()
            val lines = process.inputStream.bufferedReader().useLines { seq ->
                seq.filter { it.isNotBlank() && !it.startsWith("--------- beginning of") }.toList()
            }
            val exitCode = process.waitFor()
            if (exitCode == 0) lines else null
        }.getOrNull()
        if (output != null) return output
    }
    return null
}

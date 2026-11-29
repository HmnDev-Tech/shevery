package moe.shizuku.manager.comput.agent

import android.content.Context
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import com.hamondev.shevery.api.SheveryPrivilege
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ensureActive
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import moe.shizuku.manager.authorization.AuthorizationManager
import moe.shizuku.manager.module.AdbModuleManager
import moe.shizuku.server.IShizukuService
import rikka.shizuku.Shizuku

/**
 * Executes agent steps on the device. Shell commands run as the privileged
 * ADB shell user through the Shevery/Shizuku service; module steps go through
 * [AdbModuleManager]; app steps are limited to the connected (authorized)
 * packages so the model cannot invent package names.
 */
object AgentTools {

    data class Output(val text: String, val failed: Boolean)

    private const val MAX_OUTPUT_CHARS = 20_000
    private const val SHELL_TIMEOUT_SECONDS = 120L

    suspend fun loadModules(context: Context): List<AgentModuleInfo> =
        withContext(Dispatchers.IO) {
            runCatching {
                AdbModuleManager.listModules(context).map { module ->
                    AgentModuleInfo(
                        id = module.id,
                        name = module.name,
                        description = module.description.orEmpty(),
                        hasService = module.hasService,
                        hasAction = module.hasAction,
                        enabled = module.enabled,
                    )
                }
            }.getOrDefault(emptyList())
        }

    suspend fun loadConnectedApps(context: Context): List<AgentAppInfo> =
        withContext(Dispatchers.IO) {
            runCatching {
                val pm = context.packageManager
                AuthorizationManager.getPackages().mapNotNull { info ->
                    val appInfo = info.applicationInfo ?: return@mapNotNull null
                    val packageName = info.packageName ?: return@mapNotNull null
                    val label = runCatching {
                        appInfo.loadLabel(pm).toString()
                    }.getOrDefault(packageName)
                    AgentAppInfo(
                        packageName = packageName,
                        label = label.ifBlank { packageName },
                        uid = appInfo.uid,
                        granted = runCatching {
                            AuthorizationManager.granted(packageName, appInfo.uid)
                        }.getOrDefault(false),
                        versionName = info.versionName,
                    )
                }.distinctBy { it.packageName }
                    .sortedBy { it.label.lowercase() }
            }.getOrDefault(emptyList())
        }

    suspend fun prepare(context: Context, step: AgentStep): AgentStep = withContext(Dispatchers.IO) {
        when (step.kind) {
            AgentStepKind.SHELL -> {
                val command = normalizeAdb(step.target)
                require(command.isNotBlank() && '\u0000' !in command) { "Invalid shell command." }
                step.copy(target = command)
            }
            AgentStepKind.MODULE_SERVICE, AgentStepKind.MODULE_ACTION -> {
                val module = AdbModuleManager.listModules(context).firstOrNull { it.id == step.target }
                    ?: error("Module not found: ${step.target}")
                check(module.enabled) { "Module is disabled: ${step.target}" }
                step.copy(script = AdbModuleManager.readAgentScript(module, step.kind == AgentStepKind.MODULE_ACTION))
            }
            AgentStepKind.APP -> {
                val pkg = step.target
                require(pkg.matches(Regex("[A-Za-z0-9_.]+")) &&
                    loadConnectedApps(context).any { it.packageName == pkg }) { "Unknown connected app: $pkg" }
                val command = appCommand(pkg, step.appOperation.orEmpty())
                step.copy(kind = AgentStepKind.SHELL, target = command, appOperation = null)
            }
        }
    }

    suspend fun run(context: Context, step: AgentStep): Output = try {
        when (step.kind) {
            AgentStepKind.SHELL -> runShell(step.target)
            AgentStepKind.MODULE_SERVICE, AgentStepKind.MODULE_ACTION -> {
                val module = AdbModuleManager.listModules(context).firstOrNull { it.id == step.target }
                    ?: error("Module no longer installed: ${step.target}")
                val result = AdbModuleManager.runApprovedScript(
                    module, step.kind == AgentStepKind.MODULE_ACTION, checkNotNull(step.script),
                )
                Output("Exit code: ${result.exitCode}\n${result.combinedOutput.take(MAX_OUTPUT_CHARS)}",
                    result.exitCode != 0)
            }
            AgentStepKind.APP -> error("The app action must be converted to a shell command before approval.")
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Output("Execution failed: ${e.message ?: e.javaClass.simpleName}", true)
    }

    private fun appCommand(pkg: String, operation: String): String {
        val op = operation.trim().lowercase().ifBlank { "launch" }
        return when (op) {
            "launch", "start", "open" ->
                "monkey -p $pkg -c android.intent.category.LAUNCHER 1"
            "stop", "force-stop", "kill" -> "am force-stop $pkg"
            "info", "details", "inspect" -> "dumpsys package $pkg"
            "clear", "clear-data", "reset" -> "pm clear $pkg"
            "enable" -> "pm enable $pkg"
            "disable", "freeze" -> "pm disable-user --user 0 $pkg"
            "settings", "app-settings" ->
                "am start -a android.settings.APPLICATION_DETAILS_SETTINGS -d package:$pkg"
            else -> error("Unknown app operation: $operation")
        }
    }

    private suspend fun runShell(command: String): Output = withContext(Dispatchers.IO) {
        val binder = SheveryPrivilege.getBinder() ?: Shizuku.getBinder()
        check(binder != null && binder.pingBinder()) { "Shevery service is not running." }
        val service = IShizukuService.Stub.asInterface(binder)
        ensureActive()

        var destroyProcess: (() -> Unit)? = null
        var input: ParcelFileDescriptor? = null
        var errors: ParcelFileDescriptor? = null
        try {
            val remote = service.newProcess(arrayOf("sh", "-c", command), null, null)
            destroyProcess = { runCatching { remote.destroy() } }
            ParcelFileDescriptor.AutoCloseOutputStream(remote.getOutputStream()).close()
            val stdoutPfd = remote.getInputStream().also { input = it }
            val stderrPfd = remote.getErrorStream().also { errors = it }
            var stdout = ""
            var stderr = ""
            val stdoutThread = Thread {
                runCatching { stdout = readTail(stdoutPfd) }
            }
            val stderrThread = Thread {
                runCatching { stderr = readTail(stderrPfd) }
            }
            stdoutThread.start()
            stderrThread.start()

            val deadline = SystemClock.elapsedRealtime() + SHELL_TIMEOUT_SECONDS * 1000
            var finished = false
            while (SystemClock.elapsedRealtime() < deadline) {
                ensureActive()
                if (remote.waitForTimeout(1L, TimeUnit.SECONDS.name)) {
                    finished = true
                    break
                }
            }
            val exitCode = if (finished) {
                remote.exitValue()
            } else {
                runCatching { remote.destroy() }
                runCatching { stdoutPfd.close() }
                runCatching { stderrPfd.close() }
                124
            }
            stdoutThread.join(1_000)
            stderrThread.join(1_000)

            ensureActive()
            val text = buildString {
                append("Exit code: ").append(exitCode)
                if (!finished) append("\nCommand timed out after $SHELL_TIMEOUT_SECONDS s.")
                if (stdout.isNotBlank()) append("\n").append(stdout.takeLast(MAX_OUTPUT_CHARS / 2))
                if (stderr.isNotBlank()) append("\n[stderr] ").append(stderr.takeLast(MAX_OUTPUT_CHARS / 2))
            }
            Output(text, exitCode != 0)
        } finally {
            destroyProcess?.invoke()
            runCatching { input?.close() }
            runCatching { errors?.close() }
        }
    }

    private fun readTail(pfd: ParcelFileDescriptor): String {
        ParcelFileDescriptor.AutoCloseInputStream(pfd).use { input ->
            val buffer = ByteArray(8_192)
            val builder = StringBuilder()
            while (true) {
                val read = input.read(buffer)
                if (read <= 0) break
                builder.append(String(buffer, 0, read, Charsets.UTF_8))
                if (builder.length > MAX_OUTPUT_CHARS * 2) {
                    builder.delete(0, builder.length - MAX_OUTPUT_CHARS)
                }
            }
            return builder.toString().takeLast(MAX_OUTPUT_CHARS)
        }
    }

    /** Converts host notation to the on-device command shown for approval. */
    fun normalizeAdb(raw: String): String {
        val command = raw.trim()
        if (!command.matches(Regex("(?s)adb(\\s.*)?"))) return command
        val rest = command.removePrefix("adb").trimStart()
        val parts = rest.split(Regex("\\s+"), limit = 2)
        val arguments = parts.getOrElse(1) { "" }
        return when (parts.first()) {
            "shell" -> arguments
            "install" -> "pm install $arguments"
            "uninstall" -> "pm uninstall $arguments"
            else -> error("Unsupported on-device ADB form: ${parts.first()}. Use a local shell command.")
        }
    }
}

internal fun stepTarget(step: AgentStep): String = when (step.kind) {
    AgentStepKind.SHELL -> step.target
    AgentStepKind.MODULE_SERVICE -> "service.sh · ${step.target}"
    AgentStepKind.MODULE_ACTION -> "action.sh · ${step.target}"
    AgentStepKind.APP -> "${step.target} · ${step.appOperation.orEmpty()}"
}

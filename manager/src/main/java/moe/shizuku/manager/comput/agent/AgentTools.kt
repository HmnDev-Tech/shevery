package moe.shizuku.manager.comput.agent

import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.os.Process
import android.os.UserHandle
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import com.hamondev.shevery.api.SheveryPrivilege
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ensureActive
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import moe.shizuku.manager.R
import moe.shizuku.manager.authorization.AuthorizationManager
import moe.shizuku.manager.module.AdbModule
import moe.shizuku.manager.module.AdbModuleManager
import moe.shizuku.manager.module.ModuleSettings
import moe.shizuku.manager.module.discovery.DiscoveredModule
import moe.shizuku.manager.module.discovery.ModuleDiscoveryManager
import moe.shizuku.manager.module.update.ModuleInstaller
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
                        blocked = modulePolicy(module),
                        hasWebUi = module.hasWebUi,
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
                    if (UserHandle.getUserHandleForUid(appInfo.uid) != Process.myUserHandle()) return@mapNotNull null
                    val granted = runCatching {
                        AuthorizationManager.granted(packageName, appInfo.uid)
                    }.getOrDefault(false)
                    val label = runCatching {
                        appInfo.loadLabel(pm).toString()
                    }.getOrDefault(packageName)
                    AgentAppInfo(
                        packageName = packageName,
                        label = label.ifBlank { packageName },
                        uid = appInfo.uid,
                        granted = granted,
                        agentActions = if (granted) appActions(context, packageName) else emptyList(),
                        versionName = info.versionName,
                    )
                }.distinctBy { it.packageName }
                    .sortedBy { it.label.lowercase() }
            }.getOrDefault(emptyList())
        }

    private fun modulePolicy(module: AdbModule): String? = if (!module.enabled) "disabled in Modules"
        else listOfNotNull(
            "action.sh blocked by module access mode".takeIf { module.hasAction && !ModuleSettings.canRunAction(module) },
            "service.sh blocked by module access mode".takeIf { module.hasService && !ModuleSettings.canRunService(module) },
            "service.sh requires permission for background actions or a trusted module".takeIf {
                module.hasService && !ModuleSettings.canRunBackground(module)
            },
        ).joinToString("; ").ifBlank { null }

    private fun appActions(context: Context, pkg: String): List<String> {
        val provider = context.packageManager.resolveContentProvider("$pkg.shevery.agent", PackageManager.GET_META_DATA)
            ?: return emptyList()
        if (!provider.exported || provider.packageName != pkg ||
            provider.readPermission != "com.hamondev.shevery.permission.AGENT_APP_ACTION") return emptyList()
        return provider.metaData?.getString("com.hamondev.shevery.agent.ACTIONS").orEmpty()
            .split(',').map(String::trim).filter { it.matches(Regex("[a-z][a-z0-9_.-]{0,63}")) }.take(20)
    }

    private suspend fun findModule(context: Context, id: String): AdbModule =
        AdbModuleManager.listModules(context).firstOrNull { it.id == id } ?: error(context.getString(R.string.agent_module_missing, id))

    private suspend fun findCatalogModule(context: Context, id: String): DiscoveredModule =
        ModuleDiscoveryManager.getInstance(context).loadCached()
            .filter { it.isValid && it.moduleId == id }.singleOrNull()
            ?: error(context.getString(R.string.agent_catalog_ambiguous, id))

    private fun source(module: DiscoveredModule): String = buildString {
        append("https://github.com/").append(module.repoFullName)
        module.subPath?.takeIf(String::isNotBlank)?.let { append(" · ").append(it) }
    }

    suspend fun prepare(context: Context, step: AgentStep): AgentStep = withContext(Dispatchers.IO) {
        when (step.kind) {
            AgentStepKind.SHELL -> {
                val command = normalizeAdb(step.target)
                require(command.isNotBlank() && '\u0000' !in command) { context.getString(R.string.agent_command_invalid) }
                step.copy(target = command)
            }
            AgentStepKind.MODULE_SERVICE, AgentStepKind.MODULE_ACTION -> {
                val module = findModule(context, step.target)
                check(module.enabled) { context.getString(R.string.agent_module_disabled, module.id) }
                val action = step.kind == AgentStepKind.MODULE_ACTION &&
                    (step.appOperation != "auto" || module.hasAction)
                if (action) {
                    check(module.hasAction) { context.getString(R.string.agent_module_script_missing, module.id, "action.sh") }
                    check(ModuleSettings.canRunAction(module)) {
                        context.getString(R.string.agent_module_action_blocked)
                    }
                } else {
                    check(module.hasService) { context.getString(R.string.agent_module_script_missing, module.id, "service.sh") }
                    check(ModuleSettings.canRunService(module)) {
                        context.getString(R.string.agent_module_service_blocked)
                    }
                    check(ModuleSettings.canRunBackground(module)) {
                        context.getString(R.string.agent_module_background)
                    }
                }
                step.copy(kind = if (action) AgentStepKind.MODULE_ACTION else AgentStepKind.MODULE_SERVICE,
                    appOperation = null, script = AdbModuleManager.readAgentScript(module, action))
            }
            AgentStepKind.MODULE_SEARCH -> step
            AgentStepKind.MODULE_INSTALL -> {
                val module = findCatalogModule(context, step.target)
                check(AdbModuleManager.listModules(context).none { it.id == module.moduleId }) {
                    context.getString(R.string.agent_module_already_installed, module.moduleId)
                }
                step.copy(script = source(module))
            }
            AgentStepKind.MODULE_DELETE -> {
                val module = findModule(context, step.target)
                step.copy(script = "${module.name} · ${module.version.orEmpty()} · ${module.directory.absolutePath}")
            }
            AgentStepKind.TERMUX_RUN, AgentStepKind.TERMUX_TYPE -> {
                check(context.packageManager.getLaunchIntentForPackage(AgentTermux.PACKAGE) != null) {
                    context.getString(R.string.agent_termux_missing)
                }
                require(step.target.isNotBlank() && '\u0000' !in step.target) { context.getString(R.string.agent_command_invalid) }
                if (step.kind == AgentStepKind.TERMUX_TYPE) {
                    require(step.target.none(Char::isISOControl)) { context.getString(R.string.agent_termux_one_line) }
                }
                step
            }
            AgentStepKind.APP_ACTION -> {
                val app = loadConnectedApps(context).firstOrNull { it.granted && it.packageName == step.target }
                check(app != null && step.appOperation in app.agentActions) {
                    context.getString(R.string.agent_app_action_unavailable)
                }
                step
            }
            AgentStepKind.APP -> {
                val pkg = step.target
                require(pkg.matches(Regex("[A-Za-z0-9_.]+")) &&
                    loadConnectedApps(context).any { it.packageName == pkg }) { context.getString(R.string.agent_app_unknown, pkg) }
                val command = appCommand(pkg, step.appOperation.orEmpty())
                step.copy(kind = AgentStepKind.SHELL, target = command, appOperation = null)
            }
        }
    }

    suspend fun run(context: Context, step: AgentStep): Output = try {
        when (step.kind) {
            AgentStepKind.SHELL -> runShell(context, step.target)
            AgentStepKind.TERMUX_RUN -> AgentTermux.run(context, step.target)
            AgentStepKind.TERMUX_TYPE -> AgentTermux.type(context, step.target)
            AgentStepKind.MODULE_SEARCH -> {
                val query = step.target
                val catalog = ModuleDiscoveryManager.getInstance(context)
                val matches = catalog.getModules().filter { it.isValid && (query.isBlank() ||
                    it.moduleId.contains(query, true) || it.moduleName.contains(query, true) ||
                    it.repoFullName.contains(query, true))
                }.take(15)
                Output(matches.joinToString("\n") {
                    "${it.moduleId} · ${it.moduleName} · ${source(it)}"
                }.ifBlank { catalog.error.value ?: context.getString(R.string.agent_catalog_empty) }, matches.isEmpty())
            }
            AgentStepKind.MODULE_INSTALL -> {
                val module = findCatalogModule(context, step.target)
                check(source(module) == step.script) { context.getString(R.string.agent_catalog_changed) }
                check(AdbModuleManager.listModules(context).none { it.id == module.moduleId }) {
                    context.getString(R.string.agent_module_already_installed, module.moduleId)
                }
                val (owner, repo) = module.repoFullName.split('/', limit = 2)
                val result = ModuleInstaller.getInstance().installModule(
                    context, module.moduleId, owner, repo, module.subPath,
                    expectedModuleId = module.moduleId, replaceExisting = false,
                ).getOrThrow()
                Output(context.getString(R.string.agent_module_installed, result.id, result.version.orEmpty()), false)
            }
            AgentStepKind.MODULE_DELETE -> {
                val module = findModule(context, step.target)
                check(step.script == "${module.name} · ${module.version.orEmpty()} · ${module.directory.absolutePath}") {
                    context.getString(R.string.agent_module_changed)
                }
                AdbModuleManager.delete(module)
                check(!module.directory.exists()) { context.getString(R.string.agent_module_remove_failed, module.id) }
                Output(context.getString(R.string.agent_module_removed, module.id), false)
            }
            AgentStepKind.APP_ACTION -> withContext(Dispatchers.IO) {
                val app = loadConnectedApps(context).firstOrNull { it.granted && it.packageName == step.target }
                check(app != null && step.appOperation in app.agentActions) { context.getString(R.string.agent_app_action_unavailable) }
                val uri = Uri.Builder().scheme("content").authority("${step.target}.shevery.agent").build()
                val result = context.contentResolver.call(uri, "run", step.appOperation, Bundle.EMPTY)
                    ?: error(context.getString(R.string.agent_app_no_result))
                Output(result.getString("output").orEmpty().take(MAX_OUTPUT_CHARS), !result.getBoolean("success"))
            }
            AgentStepKind.MODULE_SERVICE, AgentStepKind.MODULE_ACTION -> {
                val module = AdbModuleManager.listModules(context).firstOrNull { it.id == step.target }
                    ?: error(context.getString(R.string.agent_module_missing, step.target))
                val result = AdbModuleManager.runApprovedScript(
                    module, step.kind == AgentStepKind.MODULE_ACTION, checkNotNull(step.script),
                )
                val output = buildString {
                    append(context.getString(R.string.agent_exit_code, result.exitCode))
                    if (result.stdout.isNotBlank()) append("\n").append(result.stdout.takeLast(MAX_OUTPUT_CHARS / 2))
                    if (result.stderr.isNotBlank()) append("\n[stderr] ").append(result.stderr.takeLast(MAX_OUTPUT_CHARS / 2))
                }
                Output(output, result.exitCode != 0)
            }
            AgentStepKind.APP -> error("The app action must be converted to a shell command before approval.")
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Output(context.getString(R.string.agent_execution_error, e.localizedMessage ?: e.javaClass.simpleName), true)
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

    private suspend fun runShell(context: Context, command: String): Output = withContext(Dispatchers.IO) {
        val binder = SheveryPrivilege.getBinder() ?: Shizuku.getBinder()
        check(binder != null && binder.pingBinder()) { context.getString(R.string.agent_service_off) }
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
                append(context.getString(R.string.agent_exit_code, exitCode))
                if (!finished) append("\n").append(context.getString(R.string.agent_shell_timeout, SHELL_TIMEOUT_SECONDS))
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

internal fun stepTarget(context: Context, step: AgentStep): String = when (step.kind) {
    AgentStepKind.SHELL -> step.target
    AgentStepKind.MODULE_SERVICE -> context.getString(R.string.agent_action_service, step.target)
    AgentStepKind.MODULE_ACTION -> context.getString(R.string.agent_action_script, step.target)
    AgentStepKind.APP, AgentStepKind.APP_ACTION ->
        context.getString(R.string.agent_action_app, step.target, step.appOperation.orEmpty())
    AgentStepKind.MODULE_SEARCH -> if (step.target.isBlank()) context.getString(R.string.agent_action_browse)
        else context.getString(R.string.agent_action_search, step.target)
    AgentStepKind.MODULE_INSTALL -> context.getString(R.string.agent_action_install, step.target)
    AgentStepKind.MODULE_DELETE -> context.getString(R.string.agent_action_delete, step.target)
    AgentStepKind.TERMUX_RUN -> context.getString(R.string.agent_action_termux_run, step.target)
    AgentStepKind.TERMUX_TYPE -> context.getString(R.string.agent_action_termux_type, step.target)
}

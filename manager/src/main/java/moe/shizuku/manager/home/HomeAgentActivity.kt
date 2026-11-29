@file:OptIn(androidx.compose.material3.ExperimentalMaterial3ExpressiveApi::class)

package moe.shizuku.manager.home

import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.ParcelFileDescriptor
import java.util.concurrent.TimeUnit
import moe.shizuku.server.IShizukuService
import androidx.activity.compose.setContent
import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.TextButton
import androidx.compose.material3.Button
import androidx.compose.material3.LinearWavyProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import moe.shizuku.manager.R
import moe.shizuku.manager.app.AppActivity
import moe.shizuku.manager.commandium.AiProviderRepository
import moe.shizuku.manager.module.AdbModuleManager
import moe.shizuku.manager.ui.compose.ExpressiveSegmentedItem
import moe.shizuku.manager.ui.compose.ExpressiveSegmentedSection
import moe.shizuku.manager.ui.compose.GroupDivider
import moe.shizuku.manager.ui.compose.SettingsGroup
import moe.shizuku.manager.ui.compose.ShizukuExpressiveTheme
import moe.shizuku.manager.ui.compose.ShizukuLazyScaffold
import moe.shizuku.manager.ui.compose.SwitchSettingsRow
import moe.shizuku.manager.utils.AiClient
import rikka.shizuku.Shizuku

class HomeAgentActivity : AppActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            val state by HomeAgentSession.state.collectAsState()
            val provider = AiProviderRepository.getActive()
            val ready = provider != null && provider.model.isNotBlank() &&
                AiProviderRepository.getKey(provider.id).isNotBlank()

            ShizukuExpressiveTheme {
                ShizukuLazyScaffold(
                    title = stringResource(R.string.home_agent_title),
                    onNavigateUp = { finish() },
                    maxContentWidth = 680.dp,
                    verticalArrangement = Arrangement.spacedBy(16.dp)
                ) {
                    item {
                        Surface(
                            modifier = Modifier.fillMaxWidth(),
                            shape = MaterialTheme.shapes.extraLarge,
                            color = MaterialTheme.colorScheme.primaryContainer,
                            contentColor = MaterialTheme.colorScheme.onPrimaryContainer
                        ) {
                            Column(
                                modifier = Modifier.padding(20.dp),
                                verticalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                Text(
                                    text = if (provider != null && ready) {
                                        "${provider.name} · ${provider.model}"
                                    } else {
                                        stringResource(R.string.comput_ai_error_hint)
                                    },
                                    style = MaterialTheme.typography.titleMedium
                                )
                                Text(
                                    stringResource(R.string.home_agent_review_advice),
                                    style = MaterialTheme.typography.bodyMedium
                                )
                            }
                        }
                    }
                    item {
                        SettingsGroup(title = stringResource(R.string.home_agent_diagnostics)) {
                            SwitchSettingsRow(
                                icon = R.drawable.ic_terminal_24,
                                title = stringResource(R.string.home_agent_service_details),
                                summary = stringResource(R.string.home_agent_service_details_summary),
                                checked = state.includeService,
                                enabled = !state.running,
                                onCheckedChange = HomeAgentSession::includeService
                            )
                            GroupDivider()
                            SwitchSettingsRow(
                                icon = R.drawable.ic_adb_24dp,
                                title = stringResource(R.string.home_agent_module_details),
                                summary = stringResource(R.string.home_agent_module_details_summary),
                                checked = state.includeModules,
                                enabled = !state.running,
                                onCheckedChange = HomeAgentSession::includeModules
                            )
                        }
                    }
                    item {
                        Surface(
                            modifier = Modifier.fillMaxWidth().animateContentSize(),
                            shape = MaterialTheme.shapes.extraLarge,
                            color = MaterialTheme.colorScheme.surfaceContainerLow
                        ) {
                            Column(
                                modifier = Modifier.padding(16.dp),
                                verticalArrangement = Arrangement.spacedBy(12.dp)
                            ) {
                                OutlinedTextField(
                                    value = state.prompt,
                                    onValueChange = HomeAgentSession::edit,
                                    label = { Text(stringResource(R.string.home_agent_prompt)) },
                                    enabled = !state.running,
                                    minLines = 2,
                                    modifier = Modifier.fillMaxWidth()
                                )
                                Button(
                                    onClick = { HomeAgentSession.send(applicationContext) },
                                    enabled = ready && !state.running && state.prompt.isNotBlank()
                                ) { Text(stringResource(R.string.home_agent_send)) }
                                if (state.running) {
                                    LinearWavyProgressIndicator(Modifier.fillMaxWidth())
                                    Text(stringResource(R.string.home_agent_working))
                                }
                                if (state.failed) {
                                    Text(stringResource(R.string.comput_ai_error_hint))
                                }
                                if (state.answer.isNotBlank()) {
                                    SelectionContainer { Text(state.answer) }
                                }
                            }
                        }
                    }
                    state.actionOutput?.let { output ->
                        item {
                            SettingsGroup(title = stringResource(R.string.home_agent_action_output)) {
                                SelectionContainer {
                                    Text(output, modifier = Modifier.padding(16.dp))
                                }
                            }
                        }
                    }
                    item {
                        ExpressiveSegmentedSection(stringResource(R.string.home_tool_actions)) {
                            ExpressiveSegmentedItem(
                                0, 2, R.drawable.ic_terminal_24,
                                stringResource(R.string.comput_title),
                                summary = stringResource(R.string.home_agent_console_summary)
                            ) { openTool(DESTINATION_CONSOLE) }
                            ExpressiveSegmentedItem(
                                1, 2, R.drawable.ic_adb_24dp,
                                stringResource(R.string.modules_title),
                                summary = stringResource(R.string.home_agent_modules_summary)
                            ) { openTool(DESTINATION_MODULES) }
                        }
                    }
                }
                val action = state.pendingAction
                if (action != null) {
                    AlertDialog(
                        onDismissRequest = HomeAgentSession::decline,
                        title = { Text(stringResource(R.string.comput_agent_approve_title)) },
                        text = { Text(action.argv?.joinToString(" ") ?: stringResource(R.string.home_agent_module_details)) },
                        confirmButton = {
                            TextButton(onClick = { HomeAgentSession.approve(applicationContext, action) }) {
                                Text(stringResource(R.string.home_agent_run_action))
                            }
                        },
                        dismissButton = {
                            TextButton(onClick = HomeAgentSession::decline) {
                                Text(stringResource(android.R.string.cancel))
                            }
                        }
                    )
                }

            }
        }
    }

    private fun openTool(destination: String) {
        setResult(RESULT_OK, Intent().putExtra(EXTRA_DESTINATION, destination))
        finish()
    }

    companion object {
        const val EXTRA_DESTINATION = "agent_destination"
        const val DESTINATION_MODULES = "modules"
        const val DESTINATION_CONSOLE = "console"
    }
}

private enum class AgentAction(val argv: List<String>?) {
    UPTIME(listOf("/system/bin/uptime")),
    STORAGE(listOf("/system/bin/df", "-k", "/data")),
    MODULE_SUMMARY(null)
}

private object HomeAgentSession {
    data class State(
        val prompt: String = "",
        val includeService: Boolean = false,
        val includeModules: Boolean = false,
        val running: Boolean = false,
        val answer: String = "",
        val pendingAction: AgentAction? = null,
        val actionOutput: String? = null,
        val failed: Boolean = false
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    val state = MutableStateFlow(State())

    fun edit(prompt: String) = editState { it.copy(prompt = prompt) }
    fun includeService(include: Boolean) = editState { it.copy(includeService = include) }
    fun includeModules(include: Boolean) = editState { it.copy(includeModules = include) }

    private fun editState(edit: (State) -> State) {
        if (!state.value.running) state.value = edit(state.value)
    }

    fun send(context: Context) {
        val current = state.value
        if (current.running || current.prompt.isBlank()) return
        val provider = AiProviderRepository.getActive() ?: return
        val credential = AiProviderRepository.getKey(provider.id)
        if (provider.model.isBlank() || credential.isBlank()) return
        state.value = current.copy(running = true, answer = "", pendingAction = null, actionOutput = null, failed = false)
        scope.launch {
            try {
                val contextSummary = collectDiagnostics(context, current)
                val request = if (contextSummary.isBlank()) current.prompt.trim() else {
                    "${current.prompt.trim()}\n\nDevice diagnostics selected by the user:\n$contextSummary"
                }
                val result = AiClient.chatCompletion(
                    baseUrl = provider.baseUrl,
                    apiKey = credential,
                    model = provider.model,
                    systemPrompt = "You help with Shevery on Android. If the user needs a device tool, " +
                        "respond with exactly one line: ACTION:UPTIME for device uptime, ACTION:STORAGE for /data space, " +
                        "or ACTION:MODULE_SUMMARY for installed module counts. Otherwise answer normally.",
                    userPrompt = request
                )
                val response = result.getOrDefault("").trim()
                val action = AgentAction.entries.firstOrNull { response == "ACTION:${it.name}" }
                state.value = current.copy(
                    answer = if (action == null) response else "",
                    pendingAction = action,
                    actionOutput = null,
                    failed = result.isFailure
                )
            } catch (e: CancellationException) {
                state.value = current
                throw e
            } catch (_: Exception) {
                state.value = current.copy(answer = "", failed = true)
            }
        }
    }

    fun decline() = editState { it.copy(pendingAction = null) }

    fun approve(context: Context, action: AgentAction) {
        val current = state.value
        if (current.running || current.pendingAction != action) return
        state.value = current.copy(pendingAction = null, running = true)
        scope.launch {
            val output = try {
                val argv = action.argv
                if (argv == null) {
                    collectDiagnostics(context, State(includeModules = true))
                } else {
                    runDeviceCheck(argv)
                }
            } catch (e: CancellationException) {
                state.value = current.copy(pendingAction = null)
                throw e
            } catch (_: Exception) {
                context.getString(R.string.home_agent_action_failed)
            }
            state.value = current.copy(pendingAction = null, actionOutput = output)
        }
    }

    private suspend fun runDeviceCheck(argv: List<String>): String = withContext(Dispatchers.IO) {
        val binder = checkNotNull(Shizuku.getBinder())
        val process = IShizukuService.Stub.asInterface(binder).newProcess(argv.toTypedArray(), null, null)
        try {
            check(process.waitForTimeout(3, TimeUnit.SECONDS.name) && process.exitValue() == 0)
            ParcelFileDescriptor.AutoCloseInputStream(process.inputStream).use { input ->
                val buffer = ByteArray(4096)
                val size = input.read(buffer)
                check(size > 0)
                String(buffer, 0, size, Charsets.UTF_8).trim()
            }
        } finally {
            runCatching { process.destroy() }
        }
    }

    private suspend fun collectDiagnostics(context: Context, request: State): String {
        val service = if (request.includeService) {
            withContext(Dispatchers.IO) {
                val binder = try {
                    if (Shizuku.pingBinder()) {
                        "running (UID ${Shizuku.getUid()}, API ${Shizuku.getVersion()})"
                    } else {
                        "stopped"
                    }
                } catch (_: Exception) {
                    "unavailable"
                }
                "Android SDK ${Build.VERSION.SDK_INT}; Shevery service: $binder."
            }
        } else null
        val modules = if (request.includeModules) {
            try {
                val installed = AdbModuleManager.listModules(context)
                "ADB modules: ${installed.size} installed, ${installed.count { it.enabled }} enabled, " +
                    "${installed.count { it.hasService }} with a service script."
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                "ADB module counts unavailable."
            }
        } else null
        return listOfNotNull(service, modules).joinToString("\n")
    }
}

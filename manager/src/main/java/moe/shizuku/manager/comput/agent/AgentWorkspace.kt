@file:OptIn(
    androidx.compose.material3.ExperimentalMaterial3Api::class,
    androidx.compose.material3.ExperimentalMaterial3ExpressiveApi::class,
)

package moe.shizuku.manager.comput.agent

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.provider.Settings
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearWavyProgressIndicator
import androidx.compose.material3.MaterialShapes
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.toPath
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.graphics.shapes.Morph
import moe.shizuku.manager.R
import moe.shizuku.manager.commandium.AiProviderRepository
import moe.shizuku.manager.module.ModuleSettings

@Composable
fun AgentWorkspace(
    modifier: Modifier = Modifier,
    showHeader: Boolean = true,
    onClose: (() -> Unit)? = null,
    onConfigureProvider: () -> Unit = {},
    onCopy: ((String) -> Unit)? = null,
) {
    val context = LocalContext.current
    val task by AgentTaskService.state.collectAsState()
    var goal by rememberSaveable { mutableStateOf("") }
    var maxSteps by remember { mutableStateOf(ModuleSettings.getAgentMaxSteps()) }
    var editingLimit by rememberSaveable { mutableStateOf(false) }
    var historyOpen by rememberSaveable { mutableStateOf(false) }
    var error by rememberSaveable { mutableStateOf<String?>(null) }
    var notificationBlocked by remember { mutableStateOf(false) }
    var starting by remember { mutableStateOf(false) }
    val provider = AiProviderRepository.getActive()
    val ready = provider != null && AiProviderRepository.getActiveKey().isNotBlank()
    val termuxIntent = remember(context) { context.packageManager.getLaunchIntentForPackage(AgentTermux.PACKAGE) }
    val termuxPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        error = if (granted) null else context.getString(R.string.agent_termux_permission_missing)
    }

    fun start() {
        if (goal.isBlank() || starting || AgentTaskService.state.value.active) return
        error = null
        notificationBlocked = !NotificationManagerCompat.from(context).areNotificationsEnabled()
        runCatching { AgentTaskService.start(context, goal.trim()) }
            .onSuccess { starting = true }
            .onFailure { error = it.localizedMessage }
    }

    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        start()
    }

    LaunchedEffect(Unit) {
        val saved = AgentTaskService.restore(context)
        if (saved.active) runCatching { AgentTaskService.resume(context) }
            .onFailure { error = it.localizedMessage }
    }
    LaunchedEffect(task.id) {
        if (starting && task.id.isNotEmpty()) {
            starting = false
            goal = ""
        }
    }

    Column(modifier.fillMaxSize().imePadding(), horizontalAlignment = Alignment.CenterHorizontally) {
        if (showHeader) {
            Row(
                Modifier.widthIn(max = 680.dp).fillMaxWidth().padding(horizontal = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (onClose != null) {
                    IconButton(onClick = onClose) {
                        Icon(painterResource(R.drawable.ic_arrow_back_24), stringResource(android.R.string.cancel))
                    }
                }
                Text(
                    stringResource(R.string.home_agent_title),
                    Modifier.weight(1f).padding(horizontal = 8.dp, vertical = 12.dp),
                    style = MaterialTheme.typography.titleLarge,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                IconButton(onClick = { historyOpen = true }) {
                    Icon(
                        painterResource(R.drawable.ic_settings_backup_restore_24dp),
                        contentDescription = stringResource(R.string.comput_agent_history),
                    )
                }
            }
        }
        LazyColumn(
            Modifier.weight(1f).widthIn(max = 680.dp).fillMaxWidth(),
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item {
                Surface(color = MaterialTheme.colorScheme.primaryContainer, shape = MaterialTheme.shapes.extraLarge) {
                    Column(Modifier.fillMaxWidth().padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        AgentShape(task.active)
                        Text(
                            task.goal.ifBlank { stringResource(R.string.comput_agent_goal_label) },
                            style = MaterialTheme.typography.headlineSmall,
                        )
                        Text(
                            if (task.active) task.model.ifBlank { provider?.name.orEmpty() }
                            else provider?.let { listOf(it.name, it.model).filter(String::isNotBlank).joinToString(" · ") }
                                ?: stringResource(R.string.comput_ai_no_provider_title),
                            style = MaterialTheme.typography.bodyMedium,
                        )
                        AnimatedVisibility(task.phase == AgentPhase.THINKING || task.phase == AgentPhase.RUNNING) {
                            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                LinearWavyProgressIndicator(Modifier.fillMaxWidth())
                                Text(stringResource(
                                    if (task.phase == AgentPhase.RUNNING) R.string.agent_executing_action
                                    else R.string.agent_thinking,
                                ))
                            }
                        }
                        if (task.active) Text(stringResource(
                            R.string.agent_step_count, task.runs.size,
                        ) + if (task.limit > 0) " / ${task.limit}" else "")
                    }
                }
            }
            if (task.phase == AgentPhase.RUNNING && task.runs.lastOrNull()?.step?.kind == AgentStepKind.TERMUX_TYPE) {
                item {
                    AgentPanel(MaterialTheme.colorScheme.tertiaryContainer) {
                        Text(stringResource(R.string.agent_termux_open_terminal))
                        if (termuxIntent != null) Button(onClick = { context.startActivity(termuxIntent) }) {
                            Text(stringResource(R.string.agent_termux_open))
                        }
                    }
                }
            }
            if (task.phase == AgentPhase.APPROVAL) {
                item(key = "approval-${task.token}") {
                    val run = task.runs.last()
                    AgentPanel(MaterialTheme.colorScheme.tertiaryContainer) {
                        Text(stringResource(R.string.comput_agent_approve_title), style = MaterialTheme.typography.titleLarge)
                        ActionPreview(run.step)
                        Button(
                            onClick = { AgentTaskService.respond(context, task, true) },
                            modifier = Modifier.fillMaxWidth(),
                        ) { Text(stringResource(R.string.comput_agent_allow)) }
                        OutlinedButton(
                            onClick = { AgentTaskService.respond(context, task, false) },
                            modifier = Modifier.fillMaxWidth(),
                        ) { Text(stringResource(R.string.comput_agent_deny)) }
                    }
                }
            }
            if (task.answer.isNotBlank()) {
                item {
                    AgentPanel {
                        Text(stringResource(R.string.comput_agent_final_answer), style = MaterialTheme.typography.titleLarge)
                        SelectionContainer { Text(task.answer) }
                    }
                }
            }
            val failure = error ?: task.error
            if (failure != null) item { AgentPanel(MaterialTheme.colorScheme.errorContainer) { Text(failure) } }
            if (notificationBlocked) item {
                AgentPanel(MaterialTheme.colorScheme.secondaryContainer) {
                    Text(stringResource(R.string.agent_notifications_off))
                }
            }
            if (!task.active) {
                item {
                    AgentPanel {
                        Text(stringResource(R.string.agent_warning))
                        if (termuxIntent != null) {
                            TextButton(onClick = { termuxPermission.launch(AgentTermux.PERMISSION) }) {
                                Text(stringResource(R.string.agent_termux_permission))
                            }
                            if (Build.VERSION.SDK_INT >= 33) {
                                TextButton(onClick = { context.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }) {
                                    Text(stringResource(R.string.agent_termux_accessibility))
                                }
                            }
                        }
                        OutlinedTextField(
                            value = goal,
                            onValueChange = { goal = it },
                            modifier = Modifier.fillMaxWidth(),
                            label = { Text(stringResource(R.string.comput_agent_goal_label)) },
                            minLines = 2,
                            maxLines = 6,
                            shape = MaterialTheme.shapes.large,
                        )
                        val limitLabel = if (maxSteps == 0) stringResource(R.string.comput_agent_max_steps_unlimited)
                            else stringResource(R.string.comput_agent_max_steps_value, maxSteps)
                        FilterChip(
                            selected = false,
                            onClick = { editingLimit = true },
                            label = { Text(stringResource(R.string.comput_agent_max_steps) + " · " + limitLabel) },
                        )
                        if (ready) {
                            Button(
                                enabled = goal.isNotBlank() && !starting,
                                onClick = {
                                    if (Build.VERSION.SDK_INT >= 33 && ContextCompat.checkSelfPermission(
                                            context, Manifest.permission.POST_NOTIFICATIONS,
                                        ) != PackageManager.PERMISSION_GRANTED
                                    ) permission.launch(Manifest.permission.POST_NOTIFICATIONS)
                                    else start()
                                },
                                modifier = Modifier.fillMaxWidth(),
                            ) { Text(stringResource(R.string.comput_agent_run)) }
                        } else {
                            Button(onClick = onConfigureProvider, modifier = Modifier.fillMaxWidth()) {
                                Text(stringResource(R.string.comput_ai_configure_provider))
                            }
                        }
                    }
                }
            }
            items(task.runs.asReversed().filter { it.status != AgentStepStatus.PENDING }, key = { it.id }) { run ->
                AgentPanel {
                    val status = when (run.status) {
                        AgentStepStatus.RUNNING -> R.string.agent_executing_action
                        AgentStepStatus.DENIED -> R.string.comput_agent_denied
                        AgentStepStatus.DONE -> R.string.agent_action_done
                        AgentStepStatus.FAILED -> R.string.agent_action_failed
                        AgentStepStatus.SKIPPED -> R.string.comput_agent_stopped
                        AgentStepStatus.PENDING -> R.string.comput_agent_approve_title
                    }
                    Text(stringResource(R.string.agent_step_count, run.id.toInt()) + " · " + stringResource(status),
                        style = MaterialTheme.typography.titleMedium)
                    ActionPreview(run.step, showScript = false)
                    if (run.output.isNotBlank() && run.status != AgentStepStatus.DENIED) {
                        SelectionContainer { Text(run.output, fontFamily = FontFamily.Monospace) }
                        TextButton(onClick = {
                            val clipboard = context.getSystemService(ClipboardManager::class.java)
                            clipboard?.setPrimaryClip(ClipData.newPlainText("Shevery Agent", run.output))
                            onCopy?.invoke(run.output)
                        }) { Text(stringResource(android.R.string.copy)) }
                    }
                }
            }
        }
        if (task.active) {
            Surface(color = MaterialTheme.colorScheme.surfaceContainer) {
                OutlinedButton(
                    onClick = { AgentTaskService.stop(context, task) },
                    modifier = Modifier.widthIn(max = 680.dp).fillMaxWidth().padding(12.dp),
                ) { Text(stringResource(R.string.comput_agent_stop)) }
            }
        }
    }

    if (historyOpen) {
        var chats by remember { mutableStateOf(AgentChats.load()) }
        AlertDialog(
            onDismissRequest = { historyOpen = false },
            title = { Text(stringResource(R.string.comput_agent_history)) },
            text = {
                if (chats.isEmpty()) Text(stringResource(R.string.comput_agent_history_empty))
                else LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    items(chats, key = { it.id }) { chat ->
                        var expanded by rememberSaveable { mutableStateOf(false) }
                        AgentPanel {
                            TextButton(onClick = { expanded = !expanded }) { Text(chat.title) }
                            if (expanded) {
                                chat.messages.forEach { SelectionContainer { Text(it.content) } }
                                TextButton(onClick = {
                                    chats = AgentChats.load().filterNot { it.id == chat.id }
                                    AgentChats.save(chats)
                                }) { Text(stringResource(R.string.comput_agent_delete_chat)) }
                            }
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { historyOpen = false }) { Text(stringResource(android.R.string.ok)) }
            },
        )
    }

    if (editingLimit) {
        AlertDialog(
            onDismissRequest = { editingLimit = false },
            title = { Text(stringResource(R.string.comput_agent_max_steps)) },
            text = {
                LazyColumn {
                    items(listOf(5, 10, 25, 50, 100, 0)) { limit ->
                        FilterChip(
                            selected = limit == maxSteps,
                            onClick = {
                                ModuleSettings.setAgentMaxSteps(limit)
                                maxSteps = limit
                                editingLimit = false
                            },
                            label = { Text(if (limit == 0) stringResource(R.string.comput_agent_max_steps_unlimited)
                                else stringResource(R.string.comput_agent_max_steps_value, limit)) },
                        )
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { editingLimit = false }) { Text(stringResource(android.R.string.cancel)) }
            },
        )
    }
}

@Composable
private fun AgentPanel(
    color: androidx.compose.ui.graphics.Color = MaterialTheme.colorScheme.surfaceContainer,
    content: @Composable () -> Unit,
) {
    Surface(
        modifier = Modifier.fillMaxWidth().animateContentSize(),
        color = color,
        shape = RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp, bottomStart = 16.dp, bottomEnd = 16.dp),
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) { content() }
    }
}

@Composable
private fun ActionPreview(step: AgentStep, showScript: Boolean = true) {
    if (step.comment.isNotBlank()) Text(step.comment)
    SelectionContainer {
        Text(
            if (showScript && step.script != null) stepTarget(step) + "\n\n" + step.script
            else stepTarget(step),
            fontFamily = FontFamily.Monospace,
            style = MaterialTheme.typography.bodyMedium,
        )
    }
}

@Composable
private fun AgentShape(active: Boolean) {
    val progress by animateFloatAsState(if (active) 1f else 0f, spring(), label = "Agent task state")
    val morph = remember { Morph(MaterialShapes.Flower, MaterialShapes.Cookie9Sided) }
    val path = remember { Path() }
    val color = MaterialTheme.colorScheme.primary
    Canvas(Modifier.size(48.dp)) {
        path.rewind()
        morph.toPath(progress = progress.coerceIn(0f, 1f), path = path)
        val bounds = path.getBounds()
        val factor = minOf(size.width / bounds.width, size.height / bounds.height)
        withTransform({
            translate(size.width / 2 - bounds.center.x * factor, size.height / 2 - bounds.center.y * factor)
            scale(factor, factor, pivot = androidx.compose.ui.geometry.Offset.Zero)
        }) { drawPath(path, color) }
    }
}

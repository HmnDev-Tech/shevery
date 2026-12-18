package moe.shizuku.manager.comput

import android.content.pm.PackageManager
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.LocalActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Fullscreen
import androidx.compose.material.icons.rounded.FullscreenExit
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import moe.shizuku.manager.R
import moe.shizuku.manager.ui.compose.SectionHeader
import moe.shizuku.manager.ui.compose.ShizukuIcon
import moe.shizuku.manager.utils.CustomTabsHelper
import rikka.core.util.ClipboardUtils

private const val RUN_COMMAND = "com.termux.permission.RUN_COMMAND"

@Composable
internal fun ComputScreen(fullscreen: Boolean, onFullscreenChange: (Boolean) -> Unit) {
    val activity = LocalActivity.current as ComponentActivity
    val vm = remember(activity) { ViewModelProvider(activity)[ComputViewModel::class.java] }
    val state by vm.state.collectAsStateWithLifecycle()
    val termux = state.mode == ComputMode.TERMUX
    val context = LocalContext.current
    val drafts = remember { mutableStateMapOf<ComputMode, TextFieldValue>() }
    val draft = drafts[state.mode] ?: TextFieldValue()
    val invalidCommand = draft.text.length > 16384 || '\u0000' in draft.text
    val canSubmit = !invalidCommand && draft.text.isNotBlank()
    var menu by remember { mutableStateOf(false) }
    var commands by remember { mutableStateOf(false) }
    var setup by remember { mutableStateOf(false) }
    var saving by remember { mutableStateOf(false) }
    var stopWaiting by remember(state.running) { mutableStateOf(false) }
    var filter by remember(state.mode) { mutableStateOf<String?>(null) }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        // Never replay a command automatically after leaving the app to grant access.
        if (granted) Toast.makeText(context, R.string.comput_permission_granted, Toast.LENGTH_LONG).show()
        else setup = true
    }

    fun submit() {
        if (state.running || !canSubmit) return
        if (termux && context.checkSelfPermission(RUN_COMMAND) != PackageManager.PERMISSION_GRANTED) {
            permission.launch(RUN_COMMAND)
            return
        }
        filter = null
        vm.run(draft.text)
        drafts.remove(state.mode)
    }

    val keyboard = WindowInsets.ime.asPaddingValues().calculateBottomPadding() > 0.dp
    val compact = fullscreen || keyboard
    Surface(Modifier.fillMaxSize()) {
        Column(
            Modifier.windowInsetsPadding(WindowInsets.safeDrawing)
                .padding(horizontal = if (fullscreen) 8.dp else 16.dp)
                .padding(bottom = if (compact) 4.dp else 96.dp)
        ) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Row(
                    Modifier.weight(1f).horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    FilterChip(
                        selected = !termux, enabled = !state.running,
                        onClick = { vm.select(ComputMode.ADB) },
                        label = { Text(stringResource(R.string.comput_adb)) }
                    )
                    FilterChip(
                        selected = termux, enabled = !state.running,
                        onClick = { vm.select(ComputMode.TERMUX) },
                        label = { Text(stringResource(R.string.comput_termux)) }
                    )
                }
                IconButton(onClick = { onFullscreenChange(!fullscreen) }) {
                    Icon(
                        if (fullscreen) Icons.Rounded.FullscreenExit else Icons.Rounded.Fullscreen,
                        stringResource(if (fullscreen) R.string.comput_exit_fullscreen else R.string.comput_fullscreen)
                    )
                }
                Box {
                    IconButton(onClick = { menu = true }) {
                        ShizukuIcon(R.drawable.ic_more_vert_24, stringResource(R.string.comput_actions))
                    }
                    DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.comput_save_macro)) },
                            enabled = canSubmit,
                            onClick = { menu = false; saving = true }
                        )
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.comput_filter)) },
                            enabled = state.output.isNotEmpty(),
                            onClick = { menu = false; filter = "" }
                        )
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.comput_copy)) },
                            enabled = state.output.isNotEmpty(),
                            onClick = { menu = false; ClipboardUtils.put(context, state.output) }
                        )
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.comput_clear)) },
                            enabled = !state.running && state.output.isNotEmpty(),
                            onClick = { menu = false; filter = null; vm.clear() }
                        )
                        if (termux) {
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.comput_setup)) },
                                onClick = { menu = false; setup = true }
                            )
                        }
                    }
                }
            }
            if (state.running) LinearProgressIndicator(Modifier.fillMaxWidth())
            Surface(
                modifier = Modifier.fillMaxWidth().weight(1f),
                color = MaterialTheme.colorScheme.surfaceContainer,
                shape = MaterialTheme.shapes.large
            ) {
                key(state.mode) {
                    Transcript(state.output, filter.orEmpty(), termux, compact) { setup = true }
                }
            }
            Spacer(Modifier.height(if (compact) 4.dp else 12.dp))
            if (filter != null) {
                OutlinedTextField(
                    value = filter.orEmpty(), onValueChange = { filter = it },
                    modifier = Modifier.fillMaxWidth(), singleLine = true,
                    label = { Text(stringResource(R.string.comput_filter)) },
                    trailingIcon = {
                        IconButton(onClick = { filter = null }) {
                            ShizukuIcon(R.drawable.ic_close_24, stringResource(android.R.string.cancel))
                        }
                    }
                )
            } else {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    OutlinedTextField(
                        value = draft, onValueChange = { drafts[state.mode] = it },
                        modifier = Modifier.weight(1f),
                        textStyle = MaterialTheme.typography.bodyMedium.copy(fontFamily = FontFamily.Monospace),
                        shape = MaterialTheme.shapes.large,
                        placeholder = { Text(stringResource(R.string.comput_command), maxLines = 1) },
                        leadingIcon = {
                            IconButton(onClick = { commands = true }) {
                                ShizukuIcon(R.drawable.ic_terminal_24, stringResource(R.string.comput_commands))
                            }
                        },
                        isError = invalidCommand,
                        supportingText = if (invalidCommand) {
                            { Text(stringResource(R.string.comput_command_limit)) }
                        } else null,
                        maxLines = if (compact) 2 else 3,
                        keyboardOptions = KeyboardOptions(
                            keyboardType = KeyboardType.Ascii, autoCorrectEnabled = false, imeAction = ImeAction.Go
                        ),
                        keyboardActions = KeyboardActions(onGo = { submit() })
                    )
                    Spacer(Modifier.width(8.dp))
                    if (state.running) {
                        FilledIconButton(
                            onClick = { if (termux) stopWaiting = true else vm.cancel() },
                            colors = IconButtonDefaults.filledIconButtonColors(
                                containerColor = MaterialTheme.colorScheme.error,
                                contentColor = MaterialTheme.colorScheme.onError
                            )
                        ) {
                            ShizukuIcon(
                                R.drawable.ic_symbol_stop_24,
                                stringResource(if (termux) R.string.comput_stop_waiting else R.string.comput_stop)
                            )
                        }
                    } else {
                        FilledIconButton(enabled = canSubmit, onClick = { submit() }) {
                            ShizukuIcon(R.drawable.ic_outline_play_arrow_24, stringResource(R.string.comput_run))
                        }
                    }
                }
            }
        }
    }
    if (setup) TermuxSetup { setup = false }
    if (commands) {
        CommandPicker(state, onDismiss = { commands = false }, onDelete = { vm.deleteMacro(it) }) { command ->
            drafts[state.mode] = TextFieldValue(command, selection = TextRange(command.length))
            commands = false
        }
    }
    if (saving) {
        SaveMacro(state.macros.keys, onDismiss = { saving = false }) { name ->
            vm.saveMacro(name, draft.text)
            saving = false
        }
    }
    if (stopWaiting) {
        AlertDialog(
            onDismissRequest = { stopWaiting = false },
            text = { Text(stringResource(R.string.comput_stop_warning)) },
            confirmButton = {
                TextButton(onClick = { stopWaiting = false; vm.cancel() }) {
                    Text(stringResource(R.string.comput_stop_waiting))
                }
            },
            dismissButton = {
                TextButton(onClick = { stopWaiting = false }) { Text(stringResource(android.R.string.cancel)) }
            }
        )
    }
}

@Composable
private fun Transcript(output: String, query: String, termux: Boolean, compact: Boolean, onSetup: () -> Unit) {
    val padding = if (compact) 8.dp else 16.dp
    if (output.isEmpty()) {
        Column(Modifier.verticalScroll(rememberScrollState()).padding(padding)) {
            Text(stringResource(R.string.comput_title), style = MaterialTheme.typography.titleLarge)
            Spacer(Modifier.height(8.dp))
            Text(
                stringResource(if (termux) R.string.comput_termux_hint else R.string.comput_adb_hint),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            if (termux) TextButton(onClick = onSetup) { Text(stringResource(R.string.comput_setup)) }
        }
        return
    }
    val lines = remember(output, query) {
        output.removeSuffix("\n").lineSequence().filter { it.contains(query, ignoreCase = true) }.toList()
    }
    val list = rememberLazyListState()
    LaunchedEffect(output, query) {
        if (lines.isNotEmpty()) list.scrollToItem(if (query.isEmpty()) lines.lastIndex else 0)
    }
    SelectionContainer {
        LazyColumn(state = list, contentPadding = PaddingValues(padding), modifier = Modifier.fillMaxSize()) {
            if (lines.isEmpty()) item { Text(stringResource(R.string.comput_no_results)) }
            items(lines) { line ->
                Text(
                    line,
                    fontFamily = FontFamily.Monospace,
                    style = MaterialTheme.typography.bodySmall,
                    color = if (line.startsWith("$ ")) MaterialTheme.colorScheme.primary
                            else MaterialTheme.colorScheme.onSurface
                )
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun CommandPicker(
    state: ComputState,
    onDismiss: () -> Unit,
    onDelete: (String) -> Unit,
    onPick: (String) -> Unit
) {
    val examples = if (state.mode == ComputMode.TERMUX) {
        listOf("pkg update", "pkg upgrade -y", "pkg install -y ", "pkg search ", "pkg list-installed", "pkg show ")
    } else {
        listOf("adb shell id", "pm list packages -3", "getprop ro.build.version.release", "wm size",
            "dumpsys battery", "df -h", "ip addr")
    }
    var deleting by remember { mutableStateOf<String?>(null) }
    deleting?.let { name ->
        AlertDialog(
            onDismissRequest = { deleting = null },
            text = { Text(stringResource(R.string.comput_macro_delete, name)) },
            confirmButton = {
                TextButton(onClick = { onDelete(name); deleting = null }) { Text(stringResource(android.R.string.ok)) }
            },
            dismissButton = {
                TextButton(onClick = { deleting = null }) { Text(stringResource(android.R.string.cancel)) }
            }
        )
    }
    ModalBottomSheet(onDismissRequest = onDismiss) {
        LazyColumn(contentPadding = PaddingValues(bottom = 16.dp)) {
            if (state.macros.isNotEmpty()) {
                item { SectionHeader(stringResource(R.string.comput_macros)) }
                items(state.macros.keys.toList(), key = { it }) { name ->
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f).clickable { onPick(state.macros.getValue(name)) }.padding(16.dp)) {
                            Text(name, style = MaterialTheme.typography.titleSmall)
                            Text(
                                state.macros.getValue(name), fontFamily = FontFamily.Monospace,
                                style = MaterialTheme.typography.bodySmall, maxLines = 2, overflow = TextOverflow.Ellipsis
                            )
                        }
                        IconButton(onClick = { deleting = name }) {
                            ShizukuIcon(R.drawable.ic_delete_24, stringResource(R.string.comput_macro_delete, name))
                        }
                    }
                }
            }
            item { SectionHeader(stringResource(R.string.comput_presets)) }
            items(examples) { CommandRow(it, onPick) }
            if (state.history.isNotEmpty()) {
                item { SectionHeader(stringResource(R.string.comput_history)) }
                items(state.history) { CommandRow(it, onPick) }
            }
        }
    }
}

@Composable
private fun CommandRow(command: String, onPick: (String) -> Unit) {
    Text(
        command, modifier = Modifier.fillMaxWidth().clickable { onPick(command) }.padding(16.dp),
        fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodyMedium,
        maxLines = 3, overflow = TextOverflow.Ellipsis
    )
}

@Composable
private fun SaveMacro(names: Set<String>, onDismiss: () -> Unit, onSave: (String) -> Unit) {
    var name by remember { mutableStateOf("") }
    val duplicate = name.trim() in names
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.comput_save_macro)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Text(stringResource(R.string.comput_macro_hint))
                Spacer(Modifier.height(12.dp))
                OutlinedTextField(
                    value = name, onValueChange = { if (it.length <= 64) name = it },
                    singleLine = true, label = { Text(stringResource(R.string.comput_macro_name)) },
                    supportingText = if (duplicate) {
                        { Text(stringResource(R.string.comput_duplicate)) }
                    } else null,
                    isError = duplicate
                )
            }
        },
        confirmButton = {
            TextButton(enabled = name.isNotBlank() && !duplicate, onClick = { onSave(name.trim()) }) {
                Text(stringResource(android.R.string.ok))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(android.R.string.cancel)) }
        }
    )
}

@Composable
private fun TermuxSetup(onDismiss: () -> Unit) {
    val context = LocalContext.current
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.comput_setup)) },
        text = {
            SelectionContainer {
                Text(stringResource(R.string.comput_instructions), modifier = Modifier.verticalScroll(rememberScrollState()))
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(android.R.string.ok)) }
        },
        dismissButton = {
            TextButton(onClick = {
                CustomTabsHelper.launchUrlOrCopy(context, "https://github.com/termux/termux-app#installation")
            }) { Text(stringResource(R.string.comput_install)) }
        }
    )
}

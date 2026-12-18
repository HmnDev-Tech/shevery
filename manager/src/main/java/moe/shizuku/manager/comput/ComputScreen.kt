@file:OptIn(
    androidx.compose.material3.ExperimentalMaterial3Api::class,
    androidx.compose.material3.ExperimentalMaterial3ExpressiveApi::class
)

package moe.shizuku.manager.comput

import android.content.Intent
import android.content.pm.PackageManager
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.LocalActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.snap
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.PlaylistPlay
import androidx.compose.material.icons.automirrored.rounded.Send
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.launch
import moe.shizuku.manager.R
import moe.shizuku.manager.guide.GuideBottomSheet
import moe.shizuku.manager.guide.GuideTopic
import moe.shizuku.manager.guide.ShakeGuideHost
import moe.shizuku.manager.ui.compose.LocalReducedMotion
import moe.shizuku.manager.ui.compose.ShizukuIcon
import moe.shizuku.manager.ui.compose.ShizukuScaffold
import rikka.core.util.ClipboardUtils

private const val RUN_COMMAND = "com.termux.permission.RUN_COMMAND"

@Composable
internal fun ComputScreen(fullscreen: Boolean, onFullscreenChange: (Boolean) -> Unit) {
    val activity = LocalActivity.current as ComponentActivity
    val vm = remember(activity) { ViewModelProvider(activity)[ComputViewModel::class.java] }
    val state by vm.state.collectAsStateWithLifecycle()
    val termux = state.mode == ComputMode.TERMUX
    val context = LocalContext.current
    val drafts = remember {
        val example = adbCommands.first()
        mutableStateMapOf(ComputMode.ADB to TextFieldValue(example, TextRange(example.length)))
    }
    val draft = drafts[state.mode] ?: TextFieldValue()
    val invalidCommand = draft.text.length > 16384 || '\u0000' in draft.text
    val canSubmit = !invalidCommand && draft.text.isNotBlank()
    var picker by remember { mutableStateOf<Picker?>(null) }
    var setup by remember { mutableStateOf(false) }
    var saving by remember { mutableStateOf(false) }
    var stopWaiting by remember(state.running) { mutableStateOf(false) }
    var filter by remember(state.mode) { mutableStateOf<String?>(null) }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        // Never replay a command automatically after leaving the app to grant access.
        if (granted) Toast.makeText(context, R.string.comput_permission_granted, Toast.LENGTH_LONG).show()
        else setup = true
    }

    val focus = LocalFocusManager.current
    fun submit() {
        if (state.running || !canSubmit) return
        if (termux && context.checkSelfPermission(RUN_COMMAND) != PackageManager.PERMISSION_GRANTED) {
            permission.launch(RUN_COMMAND)
            return
        }
        focus.clearFocus()
        filter = null
        vm.run(draft.text)
        drafts.remove(state.mode)
    }

    fun insert(text: String) {
        drafts[state.mode] = TextFieldValue(text, TextRange(text.length))
        picker = null
    }

    val terminalList = rememberLazyListState()
    LaunchedEffect(state.mode, state.output, filter) {
        if (state.output.isNotEmpty()) {
            val last = state.output.removeSuffix("\n").count { it == '\n' }
            terminalList.scrollToItem(if (filter.isNullOrEmpty()) last else 0)
        }
    }
    val examples = if (termux) termuxCommands else adbCommands
    val editor: @Composable () -> Unit = {
        CommandEditor(
            state, draft, fullscreen, invalidCommand, canSubmit,
            onValueChange = { drafts[state.mode] = it }, onSubmit = ::submit,
            onStop = { if (termux) stopWaiting = true else vm.cancel() }
        )
    }
    val output: @Composable (Modifier) -> Unit = { modifier ->
        OutputCard(
            modifier, state, fullscreen, terminalList, filter,
            onFilter = { filter = it }, onClear = { vm.clear(); filter = null },
            onFullscreenChange = onFullscreenChange, onSetup = { setup = true }
        )
    }
    val colors = MaterialTheme.colorScheme
    ShakeGuideHost(GuideTopic.COMPUT, enabled = !setup && picker == null && !saving && !stopWaiting)
    if (fullscreen) {
        Column(
            Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing)
                .padding(horizontal = 8.dp, vertical = 4.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            output(Modifier.weight(1f))
            if (filter == null || state.running) editor()
        }
    } else {
        ShizukuScaffold(
            title = stringResource(R.string.comput_title),
            actions = {
                IconButton(onClick = { setup = true }) {
                    ShizukuIcon(R.drawable.ic_help_outline_24dp, stringResource(R.string.comput_guide))
                }
            }
        ) { padding ->
            BoxWithConstraints(Modifier.fillMaxSize().padding(padding).navigationBarsPadding().imePadding()) {
                val consoleHeight = (maxHeight - 378.dp).coerceAtLeast(300.dp)
                Column(
                    Modifier.align(Alignment.TopCenter).widthIn(max = 880.dp).fillMaxWidth()
                        .verticalScroll(rememberScrollState()).padding(horizontal = 16.dp)
                        .padding(top = 8.dp, bottom = 104.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Row(
                        Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Tool(Icons.Rounded.Search, R.string.comput_filter, filter != null) {
                            filter = if (filter == null) "" else null
                        }
                        Tool(Icons.Rounded.History, R.string.comput_history) { picker = Picker.HISTORY }
                        Tool(Icons.AutoMirrored.Rounded.PlaylistPlay, R.string.comput_macros) { picker = Picker.MACROS }
                        Tool(Icons.Rounded.Apps, R.string.comput_presets) { picker = Picker.PRESETS }
                        Tool(Icons.Rounded.Clear, R.string.comput_clear, enabled = !state.running) {
                            vm.clear()
                            insert("")
                            filter = null
                        }
                    }
                    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        FilledTonalButton(
                            onClick = { activity.startActivity(Intent(activity, LocalTerminalActivity::class.java)) },
                            modifier = Modifier.heightIn(min = 48.dp)
                        ) {
                            Icon(Icons.Rounded.Terminal, null, Modifier.size(20.dp))
                            Spacer(Modifier.width(8.dp))
                            Text(stringResource(R.string.comput_local))
                        }
                        ComputMode.entries.forEach { mode ->
                            val active = mode == state.mode
                            Surface(
                                onClick = { vm.select(mode) }, selected = active, enabled = !state.running,
                                shape = if (active) CircleShape else MaterialTheme.shapes.medium,
                                color = if (active) colors.primaryContainer else colors.surfaceContainerHigh
                            ) {
                                Row(Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    Icon(if (mode == ComputMode.ADB) Icons.Rounded.Terminal else Icons.Rounded.Code,
                                        null, Modifier.size(20.dp))
                                    Text(stringResource(if (mode == ComputMode.ADB) R.string.comput_shell else R.string.comput_external),
                                        style = MaterialTheme.typography.labelLarge)
                                }
                            }
                        }
                    }
                    editor()
                    key(state.mode) {
                        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            examples.take(5).forEach { example ->
                                FilterChip(
                                    selected = draft.text == example, onClick = { insert(example) },
                                    shape = CircleShape,
                                    label = { Text(example, fontFamily = FontFamily.Monospace) }
                                )
                            }
                        }
                    }
                    output(Modifier.height(consoleHeight))
                }
            }
        }
    }
    if (setup) GuideBottomSheet(GuideTopic.COMPUT, showTermux = termux, onDismiss = { setup = false })
    picker?.let { kind ->
        CommandPicker(
            kind, state, examples, canSubmit, onDismiss = { picker = null },
            onDelete = vm::deleteMacro, onSave = { picker = null; saving = true }, onPick = ::insert
        )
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
private fun CommandEditor(
    state: ComputState,
    draft: TextFieldValue,
    fullscreen: Boolean,
    invalidCommand: Boolean,
    canSubmit: Boolean,
    onValueChange: (TextFieldValue) -> Unit,
    onSubmit: () -> Unit,
    onStop: () -> Unit
) {
    val colors = MaterialTheme.colorScheme
    val termux = state.mode == ComputMode.TERMUX
    val examples = if (termux) termuxCommands else adbCommands
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        OutlinedTextField(
            value = draft,
            onValueChange = onValueChange,
            modifier = Modifier.weight(1f),
            shape = RoundedCornerShape(22.dp),
            textStyle = MaterialTheme.typography.bodyLarge.copy(fontFamily = FontFamily.Monospace),
            label = { Text(stringResource(R.string.comput_command)) },
            placeholder = { Text(examples.first(), maxLines = 1, overflow = TextOverflow.Ellipsis) },
            leadingIcon = {
                Text("$", style = MaterialTheme.typography.titleMedium, color = colors.primary)
            },
            trailingIcon = if (draft.text.isNotEmpty()) {
                { IconButton(onClick = { onValueChange(TextFieldValue()) }) {
                    ShizukuIcon(R.drawable.ic_close_24, stringResource(R.string.comput_clear_input))
                } }
            } else null,
            supportingText = if (invalidCommand) {
                { Text(stringResource(R.string.comput_command_limit)) }
            } else null,
            isError = invalidCommand,
            maxLines = if (fullscreen) 2 else 3,
            keyboardOptions = KeyboardOptions(
                keyboardType = KeyboardType.Ascii, autoCorrectEnabled = false, imeAction = ImeAction.Go
            ),
            keyboardActions = KeyboardActions(onGo = { onSubmit() })
        )
        FilledIconButton(
            onClick = {
                if (state.running) onStop() else onSubmit()
            },
            enabled = state.running || canSubmit,
            modifier = Modifier.size(56.dp),
            shape = if (state.running) CircleShape else MaterialTheme.shapes.large,
            colors = IconButtonDefaults.filledIconButtonColors(
                containerColor = if (state.running) colors.errorContainer else colors.primaryContainer,
                contentColor = if (state.running) colors.onErrorContainer else colors.onPrimaryContainer
            )
        ) {
            if (state.running) {
                ShizukuIcon(R.drawable.ic_symbol_stop_24,
                    stringResource(if (termux) R.string.comput_stop_waiting else R.string.comput_stop))
            } else Icon(Icons.AutoMirrored.Rounded.Send, stringResource(R.string.comput_run))
        }
    }
}

@Composable
private fun OutputCard(
    modifier: Modifier,
    state: ComputState,
    fullscreen: Boolean,
    terminalList: LazyListState,
    filter: String?,
    onFilter: (String?) -> Unit,
    onClear: () -> Unit,
    onFullscreenChange: (Boolean) -> Unit,
    onSetup: () -> Unit
) {
    val colors = MaterialTheme.colorScheme
    val termux = state.mode == ComputMode.TERMUX
    val context = LocalContext.current
    val focus = LocalFocusManager.current
    Surface(modifier.fillMaxWidth(), shape = MaterialTheme.shapes.large, color = colors.surfaceContainerLow) {
        Column {
            Surface(color = colors.surfaceContainerHigh) {
                Row(
                    Modifier.fillMaxWidth().padding(start = 16.dp, end = 4.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        stringResource(if (fullscreen) {
                            if (termux) R.string.comput_external else R.string.comput_adb
                        } else R.string.comput_output),
                        modifier = Modifier.weight(1f), style = MaterialTheme.typography.titleMedium
                    )
                    if (fullscreen) IconButton(onClick = { onFilter(if (filter == null) "" else null) }) {
                        Icon(Icons.Rounded.Search, stringResource(R.string.comput_filter))
                    }
                    IconButton(
                        enabled = state.output.isNotEmpty(),
                        onClick = { ClipboardUtils.put(context, state.output) }
                    ) { ShizukuIcon(R.drawable.ic_content_copy_24, stringResource(R.string.comput_copy)) }
                    if (!fullscreen) IconButton(
                        onClick = onClear,
                        enabled = !state.running && state.output.isNotEmpty()
                    ) { ShizukuIcon(R.drawable.ic_close_24, stringResource(R.string.comput_clear)) }
                    IconButton(onClick = { onFullscreenChange(!fullscreen) }) {
                        Icon(
                            if (fullscreen) Icons.Rounded.FullscreenExit else Icons.Rounded.Fullscreen,
                            stringResource(if (fullscreen) R.string.comput_exit_fullscreen else R.string.comput_fullscreen)
                        )
                    }
                }
            }
            if (state.running) LinearProgressIndicator(Modifier.fillMaxWidth())
            if (filter != null) {
                TextField(
                    value = filter.orEmpty(), onValueChange = { onFilter(it) },
                    modifier = Modifier.fillMaxWidth(), singleLine = true,
                    placeholder = { Text(stringResource(R.string.comput_filter)) },
                    leadingIcon = { Icon(Icons.Rounded.Search, null) },
                    trailingIcon = {
                        IconButton(onClick = { onFilter(null); focus.clearFocus() }) {
                            ShizukuIcon(R.drawable.ic_close_24, stringResource(android.R.string.cancel))
                        }
                    }
                )
            }
            Transcript(state.output, filter.orEmpty(), termux, terminalList, onSetup)
        }
    }
}

@Composable
private fun Tool(icon: ImageVector, label: Int, active: Boolean = false, enabled: Boolean = true, onClick: () -> Unit) {
    val source = remember { MutableInteractionSource() }
    val pressed by source.collectIsPressedAsState()
    val radius by animateDpAsState(
        if (pressed || active) 16.dp else 28.dp,
        animationSpec = if (LocalReducedMotion.current) snap() else MaterialTheme.motionScheme.fastSpatialSpec(),
        label = "comput-action-radius"
    )
    FilledIconButton(
        onClick = onClick, enabled = enabled, modifier = Modifier.size(52.dp),
        shape = RoundedCornerShape(radius), interactionSource = source,
        colors = IconButtonDefaults.filledIconButtonColors(
            containerColor = if (active) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.primaryContainer,
            contentColor = if (active) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onPrimaryContainer
        )
    ) { Icon(icon, stringResource(label)) }
}

@Composable
private fun Transcript(output: String, query: String, termux: Boolean, list: LazyListState, onSetup: () -> Unit) {
    if (output.isEmpty()) {
        Column(Modifier.verticalScroll(rememberScrollState()).padding(16.dp)) {
            Text(
                stringResource(if (termux) R.string.comput_termux_hint else R.string.comput_adb_hint),
                style = MaterialTheme.typography.bodyMedium, fontFamily = FontFamily.Monospace,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            if (termux) TextButton(onClick = onSetup) { Text(stringResource(R.string.comput_setup)) }
        }
        return
    }
    val lines = remember(output, query) {
        output.removeSuffix("\n").lineSequence().filter { it.contains(query, ignoreCase = true) }.toList()
    }
    val scope = rememberCoroutineScope()
    val reduced = LocalReducedMotion.current
    Box(Modifier.fillMaxSize()) {
        SelectionContainer {
            LazyColumn(state = list, contentPadding = PaddingValues(12.dp), modifier = Modifier.fillMaxSize()) {
                if (lines.isEmpty()) item { Text(stringResource(R.string.comput_no_results)) }
                items(lines) { line ->
                    val colors = MaterialTheme.colorScheme
                    val color = when {
                        line.startsWith("$ ") -> colors.primary
                        line == "[exit 0]" -> colors.tertiary
                        line.startsWith("[exit ") || line.startsWith("E: ") -> colors.error
                        else -> colors.onSurface
                    }
                    val highlighted = buildAnnotatedString {
                        append(line)
                        if (query.isNotEmpty()) {
                            var pos = line.indexOf(query, ignoreCase = true)
                            while (pos >= 0) {
                                addStyle(SpanStyle(background = colors.tertiaryContainer, color = colors.onTertiaryContainer),
                                    pos, pos + query.length)
                                pos = line.indexOf(query, pos + query.length, ignoreCase = true)
                            }
                        }
                    }
                    Text(highlighted, fontFamily = FontFamily.Monospace,
                        style = MaterialTheme.typography.bodyMedium, color = color)
                }
            }
        }
        if (list.canScrollForward && lines.isNotEmpty()) {
            SmallFloatingActionButton(
                modifier = Modifier.align(Alignment.BottomEnd).padding(12.dp),
                onClick = {
                    scope.launch {
                        if (reduced) list.scrollToItem(lines.lastIndex) else list.animateScrollToItem(lines.lastIndex)
                    }
                }
            ) { Icon(Icons.Rounded.ArrowDownward, stringResource(R.string.comput_bottom)) }
        }
    }
}

private enum class Picker(val title: Int) {
    HISTORY(R.string.comput_history), MACROS(R.string.comput_macros), PRESETS(R.string.comput_presets)
}

private val adbCommands = listOf(
    "pm list packages -3", "dumpsys battery", "logcat -d -t 100", "adb shell id", "wm size",
    "wm density", "pm list packages -s", "pm list packages -d", "getprop ro.product.model",
    "getprop ro.build.version.release", "df -h", "ls -la /sdcard", "du -sh /sdcard/Download", "ip addr"
)
private val termuxCommands = listOf(
    "pkg update", "pkg upgrade -y", "pkg install -y ", "pkg search ", "pkg list-installed",
    "pkg show ", "apt list --upgradable", "pwd", "ls -la", "uname -a"
)

@Composable
private fun CommandPicker(
    kind: Picker, state: ComputState, examples: List<String>, canSave: Boolean,
    onDismiss: () -> Unit, onDelete: (String) -> Unit, onSave: () -> Unit, onPick: (String) -> Unit
) {
    val entries = when (kind) {
        Picker.MACROS -> state.macros.keys.toList()
        Picker.HISTORY -> state.history
        Picker.PRESETS -> examples
    }
    ModalBottomSheet(onDismissRequest = onDismiss, containerColor = MaterialTheme.colorScheme.surfaceContainerLow) {
        LazyColumn(
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(ListItemDefaults.SegmentedGap)
        ) {
            item {
                Text(stringResource(kind.title), style = MaterialTheme.typography.headlineSmall,
                    modifier = Modifier.padding(vertical = 12.dp))
            }
            if (kind == Picker.MACROS) item {
                FilledTonalButton(onClick = onSave, enabled = canSave, modifier = Modifier.fillMaxWidth()) {
                    Text(stringResource(R.string.comput_save_macro))
                }
            }
            if (entries.isEmpty()) item {
                Text(stringResource(if (kind == Picker.MACROS) R.string.comput_empty_macros else R.string.comput_empty_history),
                    modifier = Modifier.padding(vertical = 16.dp))
            }
            itemsIndexed(entries) { index, key ->
                val macro = kind == Picker.MACROS
                val command = if (macro) state.macros.getValue(key) else key
                val top = if (index == 0) 24.dp else 4.dp
                val bottom = if (index == entries.lastIndex) 24.dp else 4.dp
                Surface(
                    onClick = { onPick(command) }, color = MaterialTheme.colorScheme.surfaceContainerHigh,
                    shape = RoundedCornerShape(top, top, bottom, bottom)
                ) {
                    Row(Modifier.fillMaxWidth().padding(start = 18.dp, end = 8.dp),
                        verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f).padding(vertical = 16.dp)) {
                            if (macro) Text(key, style = MaterialTheme.typography.titleSmall)
                            Text(command, style = MaterialTheme.typography.bodyMedium,
                                fontFamily = FontFamily.Monospace, maxLines = 3, overflow = TextOverflow.Ellipsis)
                        }
                        if (macro) IconButton(onClick = { onDelete(key) }) {
                            ShizukuIcon(R.drawable.ic_delete_24, stringResource(R.string.comput_macro_delete, key))
                        }
                    }
                }
            }
        }
    }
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

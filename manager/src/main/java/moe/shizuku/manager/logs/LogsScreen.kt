@file:OptIn(androidx.compose.material3.ExperimentalMaterial3ExpressiveApi::class)

package moe.shizuku.manager.logs

import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.snap
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.IconButton
import androidx.compose.material3.LoadingIndicator
import androidx.compose.material3.MaterialShapes
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.toShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import moe.shizuku.manager.R
import moe.shizuku.manager.guide.GuideTopic
import moe.shizuku.manager.guide.ShakeGuideHost
import moe.shizuku.manager.ui.compose.LocalReducedMotion
import moe.shizuku.manager.ui.compose.SectionHeader
import moe.shizuku.manager.ui.compose.ShizukuIcon
import moe.shizuku.manager.ui.compose.ShizukuLazyScaffold
import rikka.core.util.ClipboardUtils
import java.io.File

@Composable
internal fun LogsScreen(onNavigateUp: () -> Unit) {
    val context = LocalContext.current
    var refresh by remember { mutableIntStateOf(0) }
    var refreshing by remember { mutableStateOf(true) }
    var report by remember { mutableStateOf<LogReport?>(null) }
    var query by rememberSaveable { mutableStateOf("") }
    var issuesOnly by rememberSaveable { mutableStateOf(false) }
    val entries = remember(report, query, issuesOnly) {
        report?.matchingEntries(query, issuesOnly).orEmpty()
    }

    LaunchedEffect(refresh) {
        report = withContext(Dispatchers.IO) { collectSheveryLogs(context.applicationContext) }
        refreshing = false
    }
    val refreshLogs: () -> Unit = {
        if (!refreshing) {
            refreshing = true
            refresh++
        }
    }
    ShakeGuideHost(GuideTopic.FAQ)
    ShizukuLazyScaffold(
        title = stringResource(R.string.logs_title),
        onNavigateUp = onNavigateUp,
        maxContentWidth = 880.dp,
        isRefreshing = refreshing && report != null,
        onRefresh = refreshLogs,
        actions = {
            IconButton(onClick = refreshLogs, enabled = !refreshing) {
                ShizukuIcon(R.drawable.ic_server_restart, contentDescription = stringResource(R.string.home_refresh))
            }
        }
    ) {
        item(key = "report") {
            LogsReportCard(report, refreshing)
        }
        report?.let { snapshot ->
            item(key = "filters") {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    SectionHeader(stringResource(R.string.logs_entries))
                    OutlinedTextField(
                        value = query,
                        onValueChange = { query = it },
                        modifier = Modifier.fillMaxWidth(),
                        label = { Text(stringResource(R.string.logs_search)) },
                        singleLine = true,
                        shape = MaterialTheme.shapes.large,
                        trailingIcon = if (query.isNotEmpty()) {
                            {
                                IconButton(onClick = { query = "" }) {
                                    ShizukuIcon(
                                        R.drawable.ic_close_24,
                                        contentDescription = stringResource(R.string.logs_clear_search)
                                    )
                                }
                            }
                        } else null
                    )
                    FilterChip(
                        selected = issuesOnly,
                        onClick = { issuesOnly = !issuesOnly },
                        label = { Text(stringResource(R.string.logs_issues_only)) }
                    )
                }
            }
            if (entries.isEmpty()) {
                item(key = "empty") {
                    val message = when {
                        !snapshot.logcatAvailable -> R.string.logs_unavailable
                        snapshot.entries.isEmpty() -> R.string.logs_empty
                        else -> R.string.logs_no_match
                    }
                    LogText(stringResource(message), monospace = false)
                }
            }
            items(entries.size, contentType = { "entry" }) { index ->
                val entry = entries[index]
                LogText(entry.exportText(), isIssue = entry.issue)
            }
            item(key = "diagnostics") {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    SectionHeader(stringResource(R.string.home_diagnostics_title))
                    LogText(snapshot.diagnostics)
                }
            }
        }
    }
}

@Composable
private fun LogsReportCard(report: LogReport?, refreshing: Boolean) {
    val reducedMotion = LocalReducedMotion.current
    val motion = MaterialTheme.motionScheme
    val reportText = remember(report) { report?.exportText() }
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.extraLarge,
        color = MaterialTheme.colorScheme.secondaryContainer
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(14.dp)
            ) {
                Box(Modifier.size(52.dp), contentAlignment = Alignment.Center) {
                    Crossfade(
                        targetState = refreshing,
                        animationSpec = if (reducedMotion) snap() else motion.fastEffectsSpec(),
                        label = "logs-refresh"
                    ) { loading ->
                        Box(Modifier.size(52.dp), contentAlignment = Alignment.Center) {
                            if (loading) {
                                if (reducedMotion) {
                                    CircularProgressIndicator(Modifier.size(28.dp))
                                } else {
                                    LoadingIndicator(Modifier.size(44.dp))
                                }
                            } else {
                                Box(
                                    Modifier.size(52.dp).background(
                                        MaterialTheme.colorScheme.primary,
                                        MaterialShapes.Cookie9Sided.toShape()
                                    ),
                                    contentAlignment = Alignment.Center
                                ) {
                                    ShizukuIcon(
                                        R.drawable.ic_logs_24,
                                        tint = MaterialTheme.colorScheme.onPrimary
                                    )
                                }
                            }
                        }
                    }
                }
                Text(
                    text = stringResource(if (refreshing) R.string.logs_loading else R.string.logs_subtitle),
                    style = MaterialTheme.typography.titleMedium
                )
            }
            ReportActions(text = if (refreshing) null else reportText)
        }
    }
}

@Composable
private fun LogText(text: String, monospace: Boolean = true, isIssue: Boolean = false) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        color = if (isIssue) MaterialTheme.colorScheme.tertiaryContainer
            else MaterialTheme.colorScheme.surfaceContainerHigh,
        shape = MaterialTheme.shapes.medium
    ) {
        SelectionContainer {
            Text(
                text,
                modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                style = MaterialTheme.typography.bodySmall,
                fontFamily = if (monospace) FontFamily.Monospace else null
            )
        }
    }
}

@OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
@Composable
private fun ReportActions(text: String?) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var pendingExport by rememberSaveable { mutableStateOf<String?>(null) }
    var preparingExport by remember { mutableStateOf(false) }
    val save = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/plain")) { uri ->
        val snapshot = pendingExport?.let { File(context.cacheDir, it) }
        pendingExport = null
        if (snapshot != null) {
            scope.launch {
                val saved = withContext(Dispatchers.IO) {
                    try {
                        uri != null && runCatching {
                            checkNotNull(context.contentResolver.openOutputStream(uri)).use { output ->
                                snapshot.inputStream().use { it.copyTo(output) }
                            }
                        }.isSuccess
                    } finally {
                        snapshot.delete()
                    }
                }
                if (uri != null) {
                    Toast.makeText(context, if (saved) R.string.logs_saved else R.string.logs_save_failed, Toast.LENGTH_SHORT).show()
                }
            }
        }
    }
    FlowRow(
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        Button(
            enabled = !text.isNullOrBlank(),
            onClick = {
                text?.let { ClipboardUtils.put(context, it) }
                Toast.makeText(context, R.string.logs_copied, Toast.LENGTH_SHORT).show()
            }
        ) {
            Text(stringResource(R.string.logs_copy))
        }
        FilledTonalButton(
            enabled = !text.isNullOrBlank() && pendingExport == null && !preparingExport,
            onClick = {
                if (text != null) {
                    preparingExport = true
                    scope.launch {
                        val file = withContext(Dispatchers.IO) {
                            runCatching {
                                File.createTempFile("shevery_report_", ".log", context.cacheDir).also {
                                    try {
                                        it.writeText(text)
                                    } catch (e: Exception) {
                                        it.delete()
                                        throw e
                                    }
                                }
                            }.getOrNull()
                        }
                        preparingExport = false
                        if (file == null) {
                            Toast.makeText(context, R.string.logs_save_failed, Toast.LENGTH_SHORT).show()
                        } else {
                            pendingExport = file.name
                            save.launch("shevery_report_${System.currentTimeMillis()}.log")
                        }
                    }
                }
            }
        ) {
            Text(stringResource(R.string.logs_save))
        }
    }
}

@Composable
internal fun DiagnosticReportDialog(title: String, report: String, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Box(Modifier.heightIn(max = 240.dp).verticalScroll(rememberScrollState())) {
                    LogText(report)
                }
                ReportActions(report)
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.accessibility_close)) }
        }
    )
}

@file:OptIn(androidx.compose.material3.ExperimentalMaterial3ExpressiveApi::class)

package moe.shizuku.manager.shell

import android.net.Uri
import android.os.Bundle
import android.provider.DocumentsContract
import android.util.Log
import android.widget.Toast
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import moe.shizuku.manager.Helps
import moe.shizuku.manager.R
import moe.shizuku.manager.app.AppActivity
import moe.shizuku.manager.ui.compose.ExpressiveCard
import moe.shizuku.manager.ui.compose.HtmlText
import moe.shizuku.manager.ui.compose.ShizukuExpressiveTheme
import moe.shizuku.manager.ui.compose.ShizukuIcon
import moe.shizuku.manager.ui.compose.ShizukuLazyScaffold
import moe.shizuku.manager.ui.compose.StepRow
import moe.shizuku.manager.utils.CustomTabsHelper
import rikka.core.util.ClipboardUtils

class ShellTutorialActivity : AppActivity() {

    companion object {
        private const val SH_NAME = "rish"
        private const val DEX_NAME = "rish_shizuku.dex"
    }

    private var exporting by mutableStateOf(false)

    private val openDocumentsTree =
        registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { tree: Uri? ->
            if (tree == null) return@registerForActivityResult
            exporting = true
            lifecycleScope.launch {
                val result = withContext(Dispatchers.IO) {
                    runCatching { exportFiles(tree) }
                }
                exporting = false
                result.exceptionOrNull()?.let { Log.w("ShellTutorial", "rish export failed", it) }
                Toast.makeText(
                    this@ShellTutorialActivity,
                    if (result.isSuccess) R.string.rish_export_success else R.string.rish_export_failed,
                    Toast.LENGTH_LONG
                ).show()
            }
        }

    private fun exportFiles(tree: Uri) {
        val cr = contentResolver
        val directoryId = DocumentsContract.getTreeDocumentId(tree)
        val doc = DocumentsContract.buildDocumentUriUsingTree(tree, directoryId)
        val child = DocumentsContract.buildChildDocumentsUriUsingTree(tree, directoryId)
        val existing = mutableMapOf<String, Uri>()

        val cursor = checkNotNull(cr.query(
            child,
            arrayOf(
                DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                DocumentsContract.Document.COLUMN_MIME_TYPE
            ),
            null, null, null
        ))
        cursor.use {
            while (it.moveToNext()) {
                val name = it.getString(1)
                if (name == SH_NAME || name == DEX_NAME) {
                    check(it.getString(2) != DocumentsContract.Document.MIME_TYPE_DIR)
                    check(!existing.containsKey(name))
                    existing[name] = DocumentsContract.buildDocumentUriUsingTree(tree, it.getString(0))
                }
            }
        }

        for (name in listOf(SH_NAME, DEX_NAME)) {
            assets.open(name).use { input ->
                val target = existing[name] ?: checkNotNull(
                    DocumentsContract.createDocument(cr, doc, "application/octet-stream", name)
                )
                // Some providers rename newly created documents; do not report success in that case.
                checkNotNull(cr.query(
                    target, arrayOf(DocumentsContract.Document.COLUMN_DISPLAY_NAME), null, null, null
                )).use { metadata ->
                    check(metadata.moveToFirst() && metadata.getString(0) == name)
                }
                checkNotNull(cr.openOutputStream(target, "wt")).use { output ->
                    check(input.copyTo(output) > 0)
                }
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        setContent {
            var termux by rememberSaveable { mutableStateOf(true) }
            ShizukuExpressiveTheme {
                ShizukuLazyScaffold(
                    title = stringResource(R.string.home_terminal_title),
                    onNavigateUp = { finish() }
                ) {
                    item(key = "mode") {
                        Row(
                            Modifier.horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            FilterChip(
                                selected = termux,
                                onClick = { termux = true },
                                label = { Text(stringResource(R.string.comput_external)) },
                                leadingIcon = { ShizukuIcon(R.drawable.ic_terminal_24, modifier = Modifier.size(18.dp)) }
                            )
                            FilterChip(
                                selected = !termux,
                                onClick = { termux = false },
                                label = { Text(stringResource(R.string.rish_other_terminals)) },
                                leadingIcon = { ShizukuIcon(R.drawable.ic_code_24dp, modifier = Modifier.size(18.dp)) }
                            )
                        }
                    }
                    if (termux) {
                        externalTermuxGuide { ExportButton() }
                    } else {
                        item(key = "other-intro") {
                            ExpressiveCard(
                                icon = R.drawable.ic_help_outline_24dp,
                                title = stringResource(R.string.home_terminal_title),
                                body = HtmlText(R.string.rish_description, SH_NAME)
                            ) {
                                FilledTonalButton(
                                    onClick = { CustomTabsHelper.launchUrlOrCopy(this@ShellTutorialActivity, Helps.RISH.get()) }
                                ) { Text(stringResource(R.string.home_adb_button_view_help)) }
                            }
                        }
                        item(key = "other-export") {
                            StepRow(
                                number = 1,
                                title = HtmlText(R.string.terminal_tutorial_1, SH_NAME, DEX_NAME),
                                body = stringResource(R.string.rish_export_replace),
                                action = { ExportButton() }
                            )
                        }
                        item(key = "other-package") {
                            StepRow(
                                number = 2,
                                title = HtmlText(R.string.terminal_tutorial_2, SH_NAME),
                                body = HtmlText(R.string.terminal_tutorial_2_description, "Termux", "PKG", "com.termux", "com.termux")
                            )
                        }
                        item(key = "other-finish") {
                            StepRow(
                                number = 3,
                                title = HtmlText(R.string.terminal_tutorial_3, "sh $SH_NAME"),
                                body = HtmlText(R.string.terminal_tutorial_3_description, SH_NAME, "PATH")
                            )
                        }
                    }
                }
            }
        }
    }

    @Composable
    private fun ExportButton() {
        Button(onClick = { openDocumentsTree.launch(null) }, enabled = !exporting) {
            Text(stringResource(if (exporting) R.string.rish_exporting else R.string.terminal_export_files))
        }
    }
}

private fun LazyListScope.externalTermuxGuide(exportButton: @Composable () -> Unit) {
    item(key = "termux-intro") {
        ExpressiveCard(
            icon = R.drawable.ic_terminal_24,
            title = stringResource(R.string.rish_external_title),
            body = stringResource(R.string.rish_external_intro)
        )
    }
    item(key = "termux-steps") {
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            RishStep(1, R.string.rish_step_prepare, R.string.rish_step_prepare_body) {
                val context = LocalContext.current
                FilledTonalButton(onClick = {
                    CustomTabsHelper.launchUrlOrCopy(context, "https://github.com/termux/termux-app#installation")
                }) { Text(stringResource(R.string.comput_install)) }
            }
            RishStep(2, R.string.rish_step_export, R.string.rish_step_export_body) {
                Text(stringResource(R.string.rish_export_replace), style = MaterialTheme.typography.bodySmall)
                exportButton()
            }
            RishStep(3, R.string.rish_step_storage, R.string.rish_step_storage_body) {
                RishSnippet("termux-setup-storage")
                Text(stringResource(R.string.rish_check_files), style = MaterialTheme.typography.bodyMedium)
                RishSnippet("ls -l \"\$HOME/storage/downloads/Shevery-rish/\"")
            }
            RishStep(4, R.string.rish_step_install, R.string.rish_step_install_body) {
                RishSnippet(RISH_INSTALL_COMMAND)
            }
            RishStep(5, R.string.rish_step_authorize, R.string.rish_step_authorize_body) {
                RishSnippet("rish -c 'id'")
                Surface(
                    color = MaterialTheme.colorScheme.secondaryContainer,
                    shape = MaterialTheme.shapes.medium
                ) {
                    Column(Modifier.fillMaxWidth().padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(stringResource(R.string.rish_expected_output), style = MaterialTheme.typography.labelLarge)
                        Text("uid=2000(shell)", fontFamily = FontFamily.Monospace)
                        Text(stringResource(R.string.rish_root_output), style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
            RishStep(6, R.string.rish_step_use, R.string.rish_step_use_body) {
                RishSnippet("rish")
                RishSnippet("exit")
            }
        }
    }
    item(key = "termux-troubleshooting") {
        ExpressiveCard(
            icon = R.drawable.ic_outline_info_24,
            title = stringResource(R.string.rish_troubleshoot_title),
            body = stringResource(R.string.rish_troubleshoot_body)
        )
    }
}

// Keep both exported files adjacent (the launcher resolves the DEX relative to itself).
// install(1) replaces an existing read-only DEX on subsequent installations.
internal val RISH_INSTALL_COMMAND = """
    src="${'$'}HOME/storage/downloads/Shevery-rish"
    test -s "${'$'}src/rish" && test -s "${'$'}src/rish_shizuku.dex" &&
    install -m 700 "${'$'}src/rish" "${'$'}PREFIX/bin/rish" &&
    install -m 400 "${'$'}src/rish_shizuku.dex" "${'$'}PREFIX/bin/rish_shizuku.dex" &&
    sed -i 's/"PKG"/"com.termux"/g' "${'$'}PREFIX/bin/rish" &&
    chmod 700 "${'$'}PREFIX/bin/rish"
""".trimIndent()

@Composable
private fun RishStep(number: Int, title: Int, body: Int, content: @Composable ColumnScope.() -> Unit) {
    val top = if (number == 1) 24.dp else 4.dp
    val bottom = if (number == 6) 24.dp else 4.dp
    Surface(
        modifier = Modifier.fillMaxWidth(),
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        shape = RoundedCornerShape(top, top, bottom, bottom)
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Surface(shape = CircleShape, color = MaterialTheme.colorScheme.primaryContainer) {
                    Box(Modifier.sizeIn(minWidth = 36.dp, minHeight = 36.dp), contentAlignment = Alignment.Center) {
                        Text(number.toString(), style = MaterialTheme.typography.titleMedium)
                    }
                }
                Text(stringResource(title), modifier = Modifier.semantics { heading() },
                    style = MaterialTheme.typography.titleMedium)
            }
            Text(stringResource(body), style = MaterialTheme.typography.bodyMedium)
            content()
        }
    }
}

@Composable
private fun RishSnippet(code: String) {
    val context = LocalContext.current
    Surface(
        onClick = {
            ClipboardUtils.put(context, code)
            Toast.makeText(context, R.string.guide_section_copied, Toast.LENGTH_SHORT).show()
        },
        shape = MaterialTheme.shapes.medium,
        color = MaterialTheme.colorScheme.surface
    ) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 12.dp).heightIn(min = 48.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Text(code, Modifier.weight(1f).padding(vertical = 12.dp),
                fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall)
            ShizukuIcon(R.drawable.ic_content_copy_24, stringResource(R.string.comput_copy_code),
                modifier = Modifier.size(20.dp))
        }
    }
}

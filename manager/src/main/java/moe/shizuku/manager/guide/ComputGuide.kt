@file:OptIn(androidx.compose.material3.ExperimentalMaterial3ExpressiveApi::class)

package moe.shizuku.manager.guide

import android.widget.Toast
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.snap
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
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
import moe.shizuku.manager.R
import moe.shizuku.manager.ui.compose.LocalReducedMotion
import moe.shizuku.manager.ui.compose.ShizukuIcon
import moe.shizuku.manager.utils.CustomTabsHelper
import rikka.core.util.ClipboardUtils

internal const val TERMUX_SETUP = """(mkdir -p ~/.termux && cd ~/.termux && touch termux.properties && sed --follow-symlinks -i -E 's/^[[:space:]]*allow-external-apps([[:space:]:=].*)?$/allow-external-apps=true/' termux.properties && (grep -qx 'allow-external-apps=true' termux.properties || printf '\nallow-external-apps=true\n' >> termux.properties))"""

@Composable
internal fun ComputGuide(showTermux: Boolean) {
    var termux by rememberSaveable { mutableStateOf(showTermux) }
    val context = LocalContext.current
    val motion = MaterialTheme.motionScheme
    val reduced = LocalReducedMotion.current
    val colors = MaterialTheme.colorScheme
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(stringResource(R.string.comput_guide_overview), style = MaterialTheme.typography.bodyLarge)
        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FilterChip(
                selected = !termux, onClick = { termux = false }, shape = CircleShape,
                label = { Text(stringResource(R.string.comput_shell)) },
                leadingIcon = { ShizukuIcon(R.drawable.ic_terminal_24, modifier = Modifier.size(18.dp)) }
            )
            FilterChip(
                selected = termux, onClick = { termux = true }, shape = CircleShape,
                label = { Text(stringResource(R.string.comput_external)) },
                leadingIcon = { ShizukuIcon(R.drawable.ic_code_24dp, modifier = Modifier.size(18.dp)) }
            )
        }
        AnimatedContent(
            targetState = termux,
            transitionSpec = {
                if (reduced) fadeIn(snap()) togetherWith fadeOut(snap())
                else fadeIn(motion.defaultEffectsSpec()) togetherWith fadeOut(motion.defaultEffectsSpec())
            },
            label = "comput-guide-mode"
        ) { packages ->
            Column(verticalArrangement = Arrangement.spacedBy(ListItemDefaults.SegmentedGap)) {
                if (packages) {
                    Step(1, R.string.comput_guide_install, R.string.comput_guide_open) {
                        FilledTonalButton(onClick = {
                            CustomTabsHelper.launchUrlOrCopy(context, "https://github.com/termux/termux-app#installation")
                        }) { Text(stringResource(R.string.comput_install)) }
                    }
                    Step(2, R.string.comput_guide_access, R.string.comput_guide_properties) {
                        Snippet(TERMUX_SETUP)
                        Text(stringResource(R.string.comput_guide_reload), style = MaterialTheme.typography.bodyMedium)
                        Snippet("termux-reload-settings")
                    }
                    Step(3, R.string.comput_guide_packages, R.string.comput_guide_permission) {
                        Snippet("pkg update")
                        Snippet("pkg install -y hello")
                        Snippet("hello")
                    }
                } else {
                    Step(1, R.string.comput_guide_service, R.string.comput_guide_connect) {
                        Snippet("adb shell id")
                    }
                    Step(2, R.string.comput_guide_try, R.string.comput_guide_run) {
                        Snippet("dumpsys battery")
                    }
                    Step(3, R.string.comput_guide_read, R.string.comput_guide_output)
                }
            }
        }
        Surface(color = colors.tertiaryContainer, shape = MaterialTheme.shapes.large) {
            Row(Modifier.fillMaxWidth().padding(16.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                ShizukuIcon(R.drawable.ic_outline_info_24)
                Text(stringResource(if (termux) R.string.comput_guide_caution else R.string.comput_guide_limits),
                    style = MaterialTheme.typography.bodyMedium)
            }
        }
    }
}

@Composable
private fun Step(number: Int, title: Int, description: Int, content: @Composable ColumnScope.() -> Unit = {}) {
    val top = if (number == 1) 24.dp else 4.dp
    val bottom = if (number == 3) 24.dp else 4.dp
    Surface(
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        shape = RoundedCornerShape(top, top, bottom, bottom)
    ) {
        Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Surface(shape = CircleShape, color = MaterialTheme.colorScheme.primaryContainer) {
                    Box(Modifier.sizeIn(minWidth = 36.dp, minHeight = 36.dp), contentAlignment = Alignment.Center) {
                        Text(number.toString(), style = MaterialTheme.typography.titleMedium)
                    }
                }
                Text(stringResource(title), style = MaterialTheme.typography.titleMedium,
                    modifier = Modifier.semantics { heading() })
            }
            Text(stringResource(description), style = MaterialTheme.typography.bodyMedium)
            content()
        }
    }
}

@Composable
private fun Snippet(code: String) {
    val context = LocalContext.current
    Surface(
        shape = MaterialTheme.shapes.medium, color = MaterialTheme.colorScheme.surface,
        onClick = {
            ClipboardUtils.put(context, code)
            Toast.makeText(context, R.string.guide_section_copied, Toast.LENGTH_SHORT).show()
        }
    ) {
        Row(Modifier.fillMaxWidth().padding(start = 12.dp, end = 12.dp).heightIn(min = 48.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(code, Modifier.weight(1f).padding(vertical = 8.dp), fontFamily = FontFamily.Monospace,
                style = MaterialTheme.typography.bodyMedium)
            ShizukuIcon(R.drawable.ic_content_copy_24, stringResource(R.string.comput_copy_code),
                modifier = Modifier.size(20.dp))
        }
    }
}

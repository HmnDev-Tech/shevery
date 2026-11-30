package moe.shizuku.manager.about

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import moe.shizuku.manager.BuildConfig
import moe.shizuku.manager.R
import moe.shizuku.manager.ShizukuSettings
import moe.shizuku.manager.ui.compose.ShizukuIcon
import moe.shizuku.manager.ui.compose.ShizukuLazyScaffold

internal object VersionWelcome {
    private const val LAST_SEEN = "last_seen_shevery_version"
    private const val ENABLED = "show_version_welcome"

    fun isEnabled(): Boolean = ShizukuSettings.getPreferences().getBoolean(ENABLED, true)

    fun setEnabled(enabled: Boolean) {
        ShizukuSettings.getPreferences().edit().putBoolean(ENABLED, enabled).apply()
    }

    fun shouldShow(): Boolean = isEnabled() &&
        ShizukuSettings.getPreferences().getString(LAST_SEEN, null) != BuildConfig.VERSION_NAME

    fun markSeen() {
        ShizukuSettings.getPreferences().edit().putString(LAST_SEEN, BuildConfig.VERSION_NAME).apply()
    }

    @Composable
    fun Screen(onContinue: () -> Unit, onChangelog: () -> Unit) {
        BackHandler(onBack = onContinue)
        ShizukuLazyScaffold(
            title = stringResource(R.string.app_name),
            onNavigateUp = null,
            maxContentWidth = 520.dp
        ) {
            item {
                Surface(
                    shape = MaterialTheme.shapes.extraLarge,
                    color = MaterialTheme.colorScheme.primaryContainer,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier.padding(24.dp),
                        verticalArrangement = Arrangement.spacedBy(16.dp)
                    ) {
                        Surface(
                            color = MaterialTheme.colorScheme.primary,
                            shape = MaterialTheme.shapes.large,
                            modifier = Modifier.size(64.dp)
                        ) {
                            Box(contentAlignment = Alignment.Center) {
                                ShizukuIcon(R.drawable.ic_system_icon, modifier = Modifier.size(32.dp))
                            }
                        }
                        Text(BuildConfig.VERSION_NAME, style = MaterialTheme.typography.labelLarge)
                        Text(
                            stringResource(R.string.version_welcome_title),
                            style = MaterialTheme.typography.displaySmall
                        )
                        Text(stringResource(R.string.version_welcome_body), style = MaterialTheme.typography.bodyLarge)
                    }
                }
            }
            item {
                Column(Modifier.fillMaxWidth().padding(top = 8.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                    Button(onClick = onContinue, modifier = Modifier.widthIn(min = 180.dp)) {
                        Text(stringResource(R.string.version_welcome_continue))
                    }
                    TextButton(onClick = onChangelog) { Text(stringResource(R.string.version_changelog_title)) }
                }
            }
        }
    }
}

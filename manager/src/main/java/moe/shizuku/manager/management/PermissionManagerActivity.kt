@file:OptIn(androidx.compose.material3.ExperimentalMaterial3ExpressiveApi::class)

package moe.shizuku.manager.management

import android.content.Intent
import android.os.Bundle
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.LoadingIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import moe.shizuku.manager.R
import moe.shizuku.manager.app.AppActivity
import moe.shizuku.manager.ui.compose.SettingsRow
import moe.shizuku.manager.ui.compose.ShizukuExpressiveTheme
import moe.shizuku.manager.ui.compose.ShizukuLazyScaffold
import moe.shizuku.manager.utils.UserHandleCompat
import rikka.shizuku.Shizuku
import java.text.Collator

class PermissionManagerActivity : AppActivity() {

    private data class InstalledApp(val packageName: String, val label: String)

    private val binderDeadListener = Shizuku.OnBinderDeadListener { finish() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (!Shizuku.pingBinder()) {
            finish()
            return
        }
        Shizuku.addBinderDeadListener(binderDeadListener)

        setContent {
            var query by rememberSaveable { mutableStateOf("") }
            var reload by remember { mutableIntStateOf(0) }
            val apps by produceState<Result<List<InstalledApp>>?>(null, reload) {
                value = null
                value = withContext(Dispatchers.IO) {
                    runCatching {
                        val collator = Collator.getInstance()
                        packageManager.getInstalledApplications(0)
                            .map { app ->
                                InstalledApp(
                                    packageName = app.packageName,
                                    label = app.loadLabel(packageManager).toString().ifBlank { app.packageName }
                                )
                            }
                            .sortedWith(compareBy<InstalledApp, String>(collator) { it.label })
                    }
                }
            }
            val filteredApps = remember(apps, query) {
                val term = query.trim()
                apps?.getOrNull().orEmpty().filter {
                    it.label.contains(term, ignoreCase = true) ||
                        it.packageName.contains(term, ignoreCase = true)
                }
            }

            ShizukuExpressiveTheme {
                ShizukuLazyScaffold(
                    title = stringResource(R.string.permission_manager_title),
                    onNavigateUp = { finish() },
                    maxContentWidth = 680.dp,
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    item {
                        OutlinedTextField(
                            value = query,
                            onValueChange = { query = it },
                            label = { Text(stringResource(R.string.app_management_search_hint)) },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp)
                        )
                    }

                    when {
                        apps == null -> item {
                            Column(
                                modifier = Modifier.fillMaxWidth().padding(24.dp),
                                horizontalAlignment = Alignment.CenterHorizontally
                            ) {
                                LoadingIndicator(Modifier.size(36.dp))
                            }
                        }
                        apps?.isFailure == true -> item {
                            Column(
                                modifier = Modifier.fillMaxWidth().padding(16.dp),
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                Text(stringResource(R.string.permission_manager_load_failed))
                                FilledTonalButton(onClick = { reload++ }) {
                                    Text(stringResource(R.string.permission_manager_retry))
                                }
                            }
                        }
                        filteredApps.isEmpty() -> item {
                            Text(
                                text = stringResource(R.string.permission_manager_no_results),
                                modifier = Modifier.padding(16.dp)
                            )
                        }
                    }

                    items(filteredApps, key = { it.packageName }) { app ->
                        Surface(
                            shape = MaterialTheme.shapes.medium,
                            color = MaterialTheme.colorScheme.surfaceContainerLow
                        ) {
                            SettingsRow(
                                icon = null,
                                title = app.label,
                                summary = app.packageName,
                                onClick = {
                                    startActivity(
                                        Intent(this@PermissionManagerActivity, AppDetailActivity::class.java)
                                            .putExtra(AppDetailActivity.EXTRA_PACKAGE_NAME, app.packageName)
                                            .putExtra(AppDetailActivity.EXTRA_USER_ID, UserHandleCompat.myUserId())
                                            .putExtra(AppDetailActivity.EXTRA_PERMISSIONS_ONLY, true)
                                    )
                                }
                            )
                        }
                    }
                }
            }
        }
    }

    override fun onDestroy() {
        Shizuku.removeBinderDeadListener(binderDeadListener)
        super.onDestroy()
    }
}

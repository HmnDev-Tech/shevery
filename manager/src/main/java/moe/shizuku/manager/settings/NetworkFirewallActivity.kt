package moe.shizuku.manager.settings

import android.os.Build
import android.os.Bundle
import android.os.Process
import android.widget.Toast
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Clear
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import moe.shizuku.manager.R
import moe.shizuku.manager.guide.GuideTopic
import moe.shizuku.manager.guide.ShakeGuideHost
import moe.shizuku.manager.app.AppActivity
import moe.shizuku.manager.ui.compose.GroupDivider
import moe.shizuku.manager.ui.compose.SettingsGroup
import moe.shizuku.manager.ui.compose.ShizukuExpressiveTheme
import moe.shizuku.manager.ui.compose.ShizukuLazyScaffold
import moe.shizuku.manager.ui.compose.SwitchSettingsRow
import rikka.shizuku.Shizuku

private data class FirewallApp(val packageName: String, val label: String, val uid: Int) {
    val isSystemUid: Boolean
        get() = (uid % 100000) < Process.FIRST_APPLICATION_UID
}

class NetworkFirewallActivity : AppActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            val context = LocalContext.current
            val scope = rememberCoroutineScope()
            var refresh by remember { mutableStateOf(0) }
            var apps by remember { mutableStateOf(emptyList<FirewallApp>()) }
            var blocked by remember { mutableStateOf(emptySet<String>()) }
            var savedBlocks by remember { mutableStateOf(emptySet<String>()) }
            val ruleChanges by NetworkFirewallManager.ruleChanges.collectAsStateWithLifecycle()
            var autoFirewallOnInstall by remember {
                mutableStateOf(NetworkFirewallManager.isAutoFirewallOnInstall())
            }
            var searchQuery by rememberSaveable { mutableStateOf("") }
            var changing by remember { mutableStateOf(emptySet<String>()) }
            LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
                autoFirewallOnInstall = NetworkFirewallManager.isAutoFirewallOnInstall()
                refresh++
            }
            LaunchedEffect(refresh, ruleChanges) {
                val (installed, effectiveRules, savedRules) = withContext(Dispatchers.IO) {
                    val installed = loadApps()
                    val rules = NetworkFirewallManager.effectiveBlockedPackages(
                        installed.map { it.packageName }.toSet()
                    )
                    Triple(installed, rules, NetworkFirewallManager.savedBlockedPackages())
                }
                apps = installed
                blocked = effectiveRules
                savedBlocks = savedRules
            }
            val filteredApps = remember(apps, savedBlocks, searchQuery) {
                val query = searchQuery.trim()
                val matching = if (query.isEmpty()) {
                    apps
                } else {
                    apps.filter {
                        it.label.contains(query, ignoreCase = true) ||
                            it.packageName.contains(query, ignoreCase = true)
                    }
                }
                matching.sortedWith(
                    compareByDescending<FirewallApp> { it.packageName in savedBlocks }
                        .thenBy { it.isSystemUid }
                        .thenBy { it.label.lowercase() }
                )
            }
            val supported = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R
            val serverRunning = Shizuku.pingBinder()

            ShizukuExpressiveTheme {
                ShakeGuideHost(GuideTopic.FIREWALL)
                ShizukuLazyScaffold(
                    title = stringResource(R.string.network_firewall_title),
                    onNavigateUp = { finish() }
                ) {
                    item {
                        SettingsGroup(title = stringResource(R.string.network_firewall_title)) {
                            Text(
                                stringResource(
                                    if (!supported) R.string.network_firewall_unsupported
                                    else R.string.network_firewall_summary
                                ),
                                modifier = Modifier.padding(16.dp)
                            )
                            if (supported && !serverRunning) {
                                GroupDivider()
                                Text(
                                    stringResource(R.string.network_firewall_server_required),
                                    modifier = Modifier.padding(16.dp)
                                )
                            }
                            GroupDivider()
                            SwitchSettingsRow(
                                icon = R.drawable.ic_security_24dp,
                                title = stringResource(R.string.network_firewall_auto_on_install_title),
                                summary = stringResource(R.string.network_firewall_auto_on_install_summary),
                                checked = autoFirewallOnInstall,
                                enabled = supported,
                                onCheckedChange = { enabled ->
                                    NetworkFirewallManager.setAutoFirewallOnInstall(enabled)
                                    autoFirewallOnInstall = enabled
                                }
                            )
                        }
                    }
                    item {
                        SettingsGroup(title = stringResource(R.string.network_firewall_apps)) {
                            TextField(
                                value = searchQuery,
                                onValueChange = { searchQuery = it },
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 16.dp, vertical = 8.dp),
                                placeholder = { Text(stringResource(R.string.app_management_search_hint)) },
                                leadingIcon = {
                                    Icon(
                                        imageVector = Icons.Rounded.Search,
                                        contentDescription = null,
                                        tint = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                },
                                trailingIcon = {
                                    if (searchQuery.isNotEmpty()) {
                                        IconButton(
                                            onClick = { searchQuery = "" },
                                            modifier = Modifier.size(48.dp)
                                        ) {
                                            Icon(
                                                imageVector = Icons.Rounded.Clear,
                                                contentDescription = stringResource(R.string.app_management_clear_search)
                                            )
                                        }
                                    }
                                },
                                singleLine = true,
                                shape = MaterialTheme.shapes.extraLarge,
                                colors = TextFieldDefaults.colors(
                                    focusedContainerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                                    unfocusedContainerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                                    focusedIndicatorColor = Color.Transparent,
                                    unfocusedIndicatorColor = Color.Transparent
                                )
                            )
                        }
                    }
                    items(filteredApps, key = { it.packageName }) { app ->
                        SwitchSettingsRow(
                            icon = R.drawable.ic_security_24dp,
                            title = app.label,
                            summary = when {
                                app.isSystemUid -> "${app.packageName} · ${stringResource(R.string.network_firewall_system_uid_unsupported)}"
                                app.packageName in savedBlocks && app.packageName !in blocked ->
                                    "${app.packageName} · ${stringResource(R.string.network_firewall_block_unconfirmed)}"
                                else -> app.packageName
                            },
                            checked = app.packageName in savedBlocks,
                            enabled = supported && serverRunning && !app.isSystemUid && app.packageName !in changing,
                            onCheckedChange = { enabled ->
                                changing = changing + app.packageName
                                scope.launch {
                                    val applied = withContext(Dispatchers.IO) {
                                        NetworkFirewallManager.setBlocked(app.packageName, enabled)
                                    }
                                    changing = changing - app.packageName
                                    if (!applied) {
                                        Toast.makeText(
                                            context,
                                            R.string.network_firewall_change_failed,
                                            Toast.LENGTH_SHORT
                                        ).show()
                                    }
                                }
                            }
                        )
                    }
                }
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun loadApps(): List<FirewallApp> =
        packageManager.getInstalledApplications(0)
            .asSequence()
            .filter { it.packageName != packageName }
            .map { FirewallApp(it.packageName, it.loadLabel(packageManager).toString(), it.uid) }
            .sortedBy { it.label.lowercase() }
            .toList()
}

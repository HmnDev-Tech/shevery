@file:OptIn(
    androidx.compose.material3.ExperimentalMaterial3Api::class,
    androidx.compose.material3.ExperimentalMaterial3ExpressiveApi::class
)

package moe.shizuku.manager.module.update

import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExposedDropdownMenu
import androidx.compose.material3.ExposedDropdownMenuAnchorType
import androidx.compose.material3.ExposedDropdownMenuBox
import androidx.compose.material3.ExposedDropdownMenuDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import moe.shizuku.manager.R
import moe.shizuku.manager.module.ModuleSettings
import moe.shizuku.manager.module.catalog.GitHubAccountSettings
import moe.shizuku.manager.ui.compose.GroupDivider
import moe.shizuku.manager.ui.compose.SettingsGroup
import moe.shizuku.manager.ui.compose.SettingsRow
import moe.shizuku.manager.ui.compose.ShizukuExpressiveTheme
import moe.shizuku.manager.ui.compose.ShizukuLazyScaffold
import moe.shizuku.manager.ui.compose.SwitchSettingsRow

@Composable
fun UpdateSettingsScreen(
    onNavigateUp: () -> Unit
) {
    // Module Update state
    var catalogEnabled by remember { mutableStateOf(ModuleSettings.isCatalogEnabled()) }
    var updateFrequency by remember { mutableStateOf(ModuleSettings.getUpdateFrequency()) }
    var installMode by remember { mutableStateOf(ModuleSettings.getInstallMode()) }
    ShizukuExpressiveTheme {
        ShizukuLazyScaffold(
            title = stringResource(R.string.update_settings_title),
            onNavigateUp = onNavigateUp
        ) {
            // Group: Module Catalog & Updates
            item {
                SettingsGroup(title = stringResource(R.string.shevery_update_modules_group_title)) {
                    SwitchSettingsRow(
                        icon = R.drawable.ic_outline_notifications_active_24,
                        title = stringResource(R.string.update_settings_catalog_enabled),
                        summary = stringResource(R.string.update_settings_catalog_enabled_summary),
                        checked = catalogEnabled,
                        onCheckedChange = {
                            catalogEnabled = it
                            ModuleSettings.setCatalogEnabled(it)
                        }
                    )
                    GroupDivider()
                    UpdateFrequencyDropdown(
                        selected = updateFrequency,
                        onSelect = {
                            updateFrequency = it
                            ModuleSettings.setUpdateFrequency(it)
                        }
                    )
                    GroupDivider()
                    InstallModeDropdown(
                        selected = installMode,
                        onSelect = {
                            installMode = it
                            ModuleSettings.setInstallMode(it)
                        }
                    )
                }
            }
            item { GitHubAccountSettings() }
        }
    }
}

@Composable
internal fun UpdateFrequencyDropdown(
    selected: ModuleSettings.UpdateFrequency,
    onSelect: (ModuleSettings.UpdateFrequency) -> Unit
) {
    var expanded by remember { mutableStateOf(false) }

    ExposedDropdownMenuBox(
        expanded = expanded,
        onExpandedChange = { expanded = !expanded }
    ) {
        SettingsRow(
            modifier = Modifier.menuAnchor(ExposedDropdownMenuAnchorType.PrimaryNotEditable),
            icon = R.drawable.ic_outline_notifications_active_24,
            title = stringResource(R.string.update_settings_frequency_label),
            summary = stringResource(when (selected) {
                ModuleSettings.UpdateFrequency.MANUAL -> R.string.update_settings_frequency_manual
                ModuleSettings.UpdateFrequency.DAILY -> R.string.update_settings_frequency_daily
                ModuleSettings.UpdateFrequency.WEEKLY -> R.string.update_settings_frequency_weekly
            }),
            onClick = { expanded = true },
            trailing = {
                ExposedDropdownMenuDefaults.TrailingIcon(expanded = expanded)
            }
        )

        ExposedDropdownMenu(
            expanded = expanded,
            onDismissRequest = { expanded = false }
        ) {
            DropdownMenuItem(
                text = { Text(stringResource(R.string.update_settings_frequency_manual)) },
                onClick = {
                    onSelect(ModuleSettings.UpdateFrequency.MANUAL)
                    expanded = false
                }
            )
            DropdownMenuItem(
                text = { Text(stringResource(R.string.update_settings_frequency_daily)) },
                onClick = {
                    onSelect(ModuleSettings.UpdateFrequency.DAILY)
                    expanded = false
                }
            )
            DropdownMenuItem(
                text = { Text(stringResource(R.string.update_settings_frequency_weekly)) },
                onClick = {
                    onSelect(ModuleSettings.UpdateFrequency.WEEKLY)
                    expanded = false
                }
            )
        }
    }
}

@Composable
private fun InstallModeDropdown(
    selected: ModuleSettings.InstallMode,
    onSelect: (ModuleSettings.InstallMode) -> Unit
) {
    var expanded by remember { mutableStateOf(false) }

    ExposedDropdownMenuBox(
        expanded = expanded,
        onExpandedChange = { expanded = !expanded }
    ) {
        SettingsRow(
            modifier = Modifier.menuAnchor(ExposedDropdownMenuAnchorType.PrimaryNotEditable),
            icon = R.drawable.ic_system_update_24,
            title = stringResource(R.string.update_settings_install_mode_label),
            summary = stringResource(when (selected) {
                ModuleSettings.InstallMode.SOURCES -> R.string.update_settings_install_mode_sources
                ModuleSettings.InstallMode.RELEASE -> R.string.update_settings_install_mode_release
            }),
            onClick = { expanded = true },
            trailing = {
                ExposedDropdownMenuDefaults.TrailingIcon(expanded = expanded)
            }
        )

        ExposedDropdownMenu(
            expanded = expanded,
            onDismissRequest = { expanded = false }
        ) {
            DropdownMenuItem(
                text = { Text(stringResource(R.string.update_settings_install_mode_sources)) },
                onClick = {
                    onSelect(ModuleSettings.InstallMode.SOURCES)
                    expanded = false
                }
            )
            DropdownMenuItem(
                text = { Text(stringResource(R.string.update_settings_install_mode_release)) },
                onClick = {
                    onSelect(ModuleSettings.InstallMode.RELEASE)
                    expanded = false
                }
            )
        }
    }
}


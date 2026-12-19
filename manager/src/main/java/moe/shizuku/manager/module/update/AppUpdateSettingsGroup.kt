@file:OptIn(
    androidx.compose.material3.ExperimentalMaterial3Api::class,
    androidx.compose.material3.ExperimentalMaterial3ExpressiveApi::class
)

package moe.shizuku.manager.module.update

import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.SharedPreferences
import android.provider.DocumentsContract
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExposedDropdownMenu
import androidx.compose.material3.ExposedDropdownMenuAnchorType
import androidx.compose.material3.ExposedDropdownMenuBox
import androidx.compose.material3.ExposedDropdownMenuDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.LoadingIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import java.io.File
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import moe.shizuku.manager.BuildConfig
import moe.shizuku.manager.R
import moe.shizuku.manager.ShizukuSettings
import moe.shizuku.manager.module.ModuleSettings
import moe.shizuku.manager.ui.compose.GroupDivider
import moe.shizuku.manager.ui.compose.SettingsGroup
import moe.shizuku.manager.ui.compose.SettingsRow
import moe.shizuku.manager.ui.compose.SwitchSettingsRow
import moe.shizuku.manager.utils.CustomTabsHelper

@Composable
fun AppUpdateSettingsGroup() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    var appUpdateChannel by remember { mutableStateOf(ModuleSettings.getAppUpdateChannel()) }
    var appAutoCheck by remember { mutableStateOf(ModuleSettings.isAppUpdateAutoCheckEnabled()) }
    var appUpdateFrequency by remember { mutableStateOf(ModuleSettings.getAppUpdateFrequency()) }
    var isCheckingAppUpdate by remember { mutableStateOf(false) }
    var appUpdateResult by rememberSaveable(stateSaver = appUpdateResultSaver) {
        mutableStateOf<SheveryAppUpdateResult?>(null)
    }
    var useDeviceInstaller by remember { mutableStateOf(ModuleSettings.useDeviceUpdateInstaller()) }

    val pendingUpdate by rememberPendingAppUpdate()
    val showPendingInstall = rememberSaveable { mutableStateOf(false) }
    pendingUpdate?.let { pending ->
        if (showPendingInstall.value) {
            SheveryAppUpdateDialog(
                result = pending.toDialogResult(),
                onDismiss = { showPendingInstall.value = false },
            )
        }
        Surface(
            shape = MaterialTheme.shapes.extraLarge,
            color = MaterialTheme.colorScheme.primaryContainer,
            tonalElevation = 2.dp,
            modifier = Modifier.fillMaxWidth()
        ) {
            Row(
                modifier = Modifier.fillMaxWidth().clickable { showPendingInstall.value = true }.padding(16.dp),
                horizontalArrangement = Arrangement.spacedBy(16.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(
                    painter = painterResource(R.drawable.ic_outline_info_24),
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onPrimaryContainer
                )
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = stringResource(R.string.home_update_available_title, pending.version),
                        style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.onPrimaryContainer
                    )
                    Text(
                        text = stringResource(R.string.home_update_available_body),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onPrimaryContainer
                    )
                }
            }
        }
    }

    SettingsGroup(title = stringResource(R.string.shevery_update_group_title)) {
        SettingsRow(
            icon = R.drawable.ic_server_restart,
            title = stringResource(R.string.shevery_update_check_title),
            summary = stringResource(R.string.shevery_update_check_summary) + " (${BuildConfig.VERSION_NAME})",
            onClick = {
                scope.launch {
                    isCheckingAppUpdate = true
                    try {
                        val channel = ModuleSettings.getAppUpdateChannel()
                        val result = SheveryUpdateChecker.getInstance().checkAppUpdate(context, channel)
                        if (ModuleSettings.recordAppUpdateCheck(channel, result)) {
                            appUpdateResult = result
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        appUpdateResult = SheveryAppUpdateResult(
                            hasUpdate = false,
                            currentVersion = BuildConfig.VERSION_NAME,
                            latestVersion = null,
                            releaseTitle = null,
                            releaseNotes = null,
                            downloadUrl = null,
                            htmlUrl = null,
                            isPreRelease = false,
                            publishedAt = null,
                            error = e.message ?: "check_failed"
                        )
                    } finally {
                        isCheckingAppUpdate = false
                    }
                }
            }
        )
        GroupDivider()
        AppUpdateChannelDropdown(
            selected = appUpdateChannel,
            onSelect = {
                if (appUpdateChannel != it) {
                    appUpdateChannel = it
                    appUpdateResult = null
                    showPendingInstall.value = false
                    ModuleSettings.setAppUpdateChannel(it)
                }
            }
        )
        GroupDivider()
        SwitchSettingsRow(
            icon = R.drawable.ic_system_update_24,
            title = stringResource(R.string.shevery_update_device_installer),
            summary = stringResource(R.string.shevery_update_device_installer_summary),
            checked = useDeviceInstaller,
            onCheckedChange = {
                useDeviceInstaller = it
                ModuleSettings.setUseDeviceUpdateInstaller(it)
            }
        )
        GroupDivider()
        SwitchSettingsRow(
            icon = R.drawable.ic_outline_notifications_active_24,
            title = stringResource(R.string.shevery_update_auto_check),
            summary = stringResource(R.string.shevery_update_auto_check_summary),
            checked = appAutoCheck,
            onCheckedChange = {
                appAutoCheck = it
                ModuleSettings.setAppUpdateAutoCheckEnabled(it)
                SheveryAutoUpdateWorker.maybeSchedule(context)
            }
        )
        if (appAutoCheck) {
            GroupDivider()
            UpdateFrequencyDropdown(
                selected = appUpdateFrequency,
                onSelect = {
                    appUpdateFrequency = it
                    ModuleSettings.setAppUpdateFrequency(it)
                    SheveryAutoUpdateWorker.maybeSchedule(context)
                }
            )
        }
    }

    if (isCheckingAppUpdate) {
        AlertDialog(
            onDismissRequest = { isCheckingAppUpdate = false },
            title = { Text(stringResource(R.string.shevery_update_check_title)) },
text = {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(16.dp),
                    modifier = Modifier.padding(vertical =  8.dp),
                ) {
                    LoadingIndicator(modifier = Modifier.size(28.dp))
                    Text(stringResource(R.string.shevery_update_checking))
                }
            },
            confirmButton = {},
            containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
            shape = MaterialTheme.shapes.extraLarge
        )
    }

    appUpdateResult?.let { result ->
        SheveryAppUpdateDialog(
            result = result,
            onDismiss = { appUpdateResult = null }
        )
    }
}

@Composable
internal fun rememberPendingAppUpdate(): State<ModuleSettings.PendingAppUpdate?> {
    fun pending() = ModuleSettings.getPendingUpdate()?.takeIf {
        SheveryUpdateChecker.isTagNewerThanInstalled(it.version)
    }
    val state = remember { mutableStateOf(pending()) }
    val prefs = ShizukuSettings.getPreferences()
    DisposableEffect(prefs) {
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (ModuleSettings.isPendingUpdatePreference(key)) state.value = pending()
        }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        state.value = pending()
        onDispose { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }
    return state
}

internal fun ModuleSettings.PendingAppUpdate.toDialogResult() = SheveryAppUpdateResult(
    hasUpdate = true,
    currentVersion = BuildConfig.VERSION_NAME,
    latestVersion = version,
    releaseTitle = null,
    releaseNotes = null,
    downloadUrl = url,
    htmlUrl = pageUrl,
    isPreRelease = isPreRelease,
    publishedAt = null
)

@Composable
private fun AppUpdateChannelDropdown(
    selected: ModuleSettings.AppUpdateChannel,
    onSelect: (ModuleSettings.AppUpdateChannel) -> Unit
) {
    var expanded by remember { mutableStateOf(false) }
    val entries = ModuleSettings.AppUpdateChannel.entries

    ExposedDropdownMenuBox(
        expanded = expanded,
        onExpandedChange = { expanded = !expanded }
    ) {
        SettingsRow(
            modifier = Modifier.menuAnchor(ExposedDropdownMenuAnchorType.PrimaryNotEditable),
            icon = R.drawable.ic_outline_info_24,
            title = stringResource(R.string.shevery_update_channel),
            summary = stringResource(selected.labelRes),
            onClick = { expanded = true },
            trailing = {
                ExposedDropdownMenuDefaults.TrailingIcon(expanded = expanded)
            }
        )

        ExposedDropdownMenu(
            expanded = expanded,
            onDismissRequest = { expanded = false }
        ) {
            entries.forEach { channel ->
                DropdownMenuItem(
                    text = { Text(stringResource(channel.labelRes)) },
                    onClick = {
                        onSelect(channel)
                        expanded = false
                    }
                )
            }
        }
    }
}

internal val appUpdateResultSaver = Saver<SheveryAppUpdateResult?, String>(
    save = { it?.copy(releaseNotes = it.releaseNotes?.take(401))?.let { result -> Json.encodeToString(result) } },
    restore = { Json.decodeFromString<SheveryAppUpdateResult>(it) }
)

private enum class AppUpdatePhase { Idle, Downloading, Installing, Saving, Failed }

private enum class AppUpdateAction { Session, DeviceInstaller, ChooseInstaller, Save }

@Composable
internal fun SheveryAppUpdateDialog(
    result: SheveryAppUpdateResult,
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val downloadUrl = result.downloadUrl
    val canDownload = result.hasUpdate && downloadUrl != null
    val apkName = AppUpdateApk.displayName(result.latestVersion)
    val primaryAction = if (ModuleSettings.useDeviceUpdateInstaller()) {
        AppUpdateAction.DeviceInstaller
    } else {
        AppUpdateAction.Session
    }

    var phase by remember(result) { mutableStateOf(AppUpdatePhase.Idle) }
    var progress by remember(result) { mutableStateOf(-1f) }
    var errorMessage by remember(result) { mutableStateOf<String?>(null) }
    var lastAction by remember(result) { mutableStateOf(primaryAction) }
    var pendingExport by rememberSaveable(result.downloadUrl) { mutableStateOf<String?>(null) }

    val save = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument(AppUpdateApk.MIME_TYPE)) { uri ->
        val apk = pendingExport?.let { AppUpdateApk.cachedFile(context, it) }
        pendingExport = null
        if (apk != null) {
            if (uri != null) phase = AppUpdatePhase.Saving
            scope.launch {
                if (uri == null) {
                    withContext(Dispatchers.IO) { apk.delete() }
                    return@launch
                }
                try {
                    withContext(Dispatchers.IO) {
                        try {
                            apk.inputStream().use { input ->
                                val output = context.contentResolver.openOutputStream(uri)
                                    ?: throw IOException("Unable to open the selected document")
                                output.use { input.copyTo(it) }
                            }
                        } catch (e: Exception) {
                            runCatching { DocumentsContract.deleteDocument(context.contentResolver, uri) }
                            throw e
                        } finally {
                            apk.delete()
                        }
                    }
                    Toast.makeText(context, R.string.shevery_update_apk_saved, Toast.LENGTH_SHORT).show()
                    onDismiss()
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    phase = AppUpdatePhase.Failed
                    errorMessage = context.getString(R.string.shevery_update_save_failed)
                    lastAction = AppUpdateAction.Save
                }
            }
        }
    }

    fun startDownload(action: AppUpdateAction) {
        val url = downloadUrl ?: return
        lastAction = action
        phase = AppUpdatePhase.Downloading
        progress = -1f
        errorMessage = null
        scope.launch {
            var temporaryApk: File? = null
            var keepApk = false
            try {
                val apk = withContext(Dispatchers.IO) {
                    AppUpdateApk.createTemporaryFile(context).also { temporaryApk = it }
                }
                AppUpdateDownloader.downloadToFile(url, apk) { read, total ->
                    progress = total?.let { read.toFloat() / it } ?: -1f
                }
                if (action != AppUpdateAction.Session) {
                    val signedUpdate = withContext(Dispatchers.IO) {
                        AppUpdateInstaller.isSignedUpdate(context, apk)
                    }
                    if (!signedUpdate) {
                        throw IOException(context.getString(R.string.shevery_update_invalid_apk))
                    }
                }
                when (action) {
                    AppUpdateAction.Session -> {
                        phase = AppUpdatePhase.Installing
                        when (val outcome = AppUpdateInstaller.install(context.applicationContext, apk)) {
                            is AppUpdateInstaller.Result.UserActionRequired -> {
                                try {
                                    context.startActivity(outcome.confirmIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                                } catch (e: Exception) {
                                    withContext(Dispatchers.IO) {
                                        runCatching {
                                            context.packageManager.packageInstaller.abandonSession(outcome.sessionId)
                                        }
                                    }
                                    throw e
                                }
                                onDismiss()
                            }
                            is AppUpdateInstaller.Result.Success -> {
                                Toast.makeText(context, R.string.shevery_update_install_success, Toast.LENGTH_SHORT).show()
                                onDismiss()
                            }
                            is AppUpdateInstaller.Result.Failed -> throw IOException(outcome.message)
                        }
                    }
                    AppUpdateAction.DeviceInstaller, AppUpdateAction.ChooseInstaller -> {
                        val view = AppUpdateApk.viewIntent(context, apk, apkName)
                        val intent = if (action == AppUpdateAction.ChooseInstaller) {
                            Intent.createChooser(view, context.getString(R.string.shevery_update_choose_installer))
                        } else {
                            view
                        }
                        try {
                            context.startActivity(intent)
                        } catch (_: ActivityNotFoundException) {
                            throw IOException(context.getString(R.string.shevery_update_installer_unavailable))
                        }
                        keepApk = true
                        onDismiss()
                    }
                    AppUpdateAction.Save -> {
                        pendingExport = apk.name
                        try {
                            save.launch(apkName)
                        } catch (e: Exception) {
                            pendingExport = null
                            throw e
                        }
                        keepApk = true
                        phase = AppUpdatePhase.Idle
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                phase = AppUpdatePhase.Failed
                errorMessage = e.message ?: e.javaClass.simpleName
            } finally {
                if (!keepApk) temporaryApk?.delete()
            }
        }
    }

    val busy = phase == AppUpdatePhase.Installing || phase == AppUpdatePhase.Saving || pendingExport != null
    AlertDialog(
        onDismissRequest = { if (!busy) onDismiss() },
        title = {
            val title = when (phase) {
                AppUpdatePhase.Idle -> when {
                    result.hasUpdate -> stringResource(R.string.shevery_update_available_title)
                    result.error != null -> stringResource(R.string.shevery_update_check_failed, result.error)
                    else -> stringResource(R.string.shevery_update_up_to_date, result.currentVersion)
                }
                AppUpdatePhase.Downloading -> stringResource(R.string.shevery_update_downloading_title)
                AppUpdatePhase.Installing -> stringResource(R.string.shevery_update_installing)
                AppUpdatePhase.Saving -> stringResource(R.string.shevery_update_saving_apk)
                AppUpdatePhase.Failed -> stringResource(R.string.shevery_update_action_failed)
            }
            Text(title)
        },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                when (phase) {
                    AppUpdatePhase.Idle -> {
                        if (result.hasUpdate && result.latestVersion != null) {
                            Text(
                                stringResource(R.string.shevery_update_available_msg, result.latestVersion, result.currentVersion),
                                style = MaterialTheme.typography.bodyMedium
                            )
                            result.releaseNotes?.takeIf { it.isNotBlank() }?.let { notes ->
                                Text(
                                    if (notes.length > 400) notes.take(400) + "…" else notes,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            if (result.isPreRelease) {
                                Text("⚠ Pre-release / Beta", style = MaterialTheme.typography.labelSmall)
                            }
                        }
                    }
                    AppUpdatePhase.Downloading -> if (progress >= 0f) {
                        LinearProgressIndicator(progress = { progress.coerceIn(0f, 1f) }, modifier = Modifier.fillMaxWidth())
                        Text(stringResource(R.string.shevery_update_download_progress, (progress.coerceIn(0f, 1f) * 100).toInt()))
                    } else {
                        LoadingIndicator(modifier = Modifier.size(28.dp))
                        Text(stringResource(R.string.shevery_update_preparing))
                    }
                    AppUpdatePhase.Installing, AppUpdatePhase.Saving -> LoadingIndicator(modifier = Modifier.size(28.dp))
                    AppUpdatePhase.Failed -> Text(errorMessage.orEmpty())
                }
                if (canDownload && !busy && (phase == AppUpdatePhase.Idle || phase == AppUpdatePhase.Failed)) {
                    TextButton(onClick = { startDownload(AppUpdateAction.ChooseInstaller) }) {
                        Text(stringResource(R.string.shevery_update_choose_installer))
                    }
                    TextButton(onClick = { startDownload(AppUpdateAction.Save) }) {
                        Text(stringResource(R.string.shevery_update_save_apk))
                    }
                }
            }
        },
        confirmButton = {
            if (!busy) {
                when (phase) {
                    AppUpdatePhase.Idle -> if (canDownload) {
                        TextButton(onClick = { startDownload(primaryAction) }) {
                            Text(stringResource(R.string.shevery_update_download_install))
                        }
                    }
                    AppUpdatePhase.Failed -> TextButton(onClick = { startDownload(lastAction) }) {
                        Text(stringResource(R.string.shevery_update_retry))
                    }
                    else -> Unit
                }
            }
        },
        dismissButton = {
            if (!busy) {
                when (phase) {
                    AppUpdatePhase.Idle, AppUpdatePhase.Failed -> {
                        val url = result.htmlUrl ?: downloadUrl?.takeIf { phase == AppUpdatePhase.Failed }
                        if (url != null) {
                            TextButton(onClick = {
                                CustomTabsHelper.launchUrlOrCopy(context, url)
                                onDismiss()
                            }) {
                                val label = if (result.htmlUrl != null) R.string.shevery_update_view_release
                                    else R.string.shevery_update_download_manual
                                Text(stringResource(label))
                            }
                        } else {
                            TextButton(onClick = onDismiss) { Text(stringResource(android.R.string.ok)) }
                        }
                    }
                    AppUpdatePhase.Downloading -> TextButton(onClick = onDismiss) {
                        Text(stringResource(android.R.string.cancel))
                    }
                    else -> Unit
                }
            }
        },
        containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
        shape = MaterialTheme.shapes.extraLarge
    )
}

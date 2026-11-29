package moe.shizuku.manager.settings

import android.widget.Toast
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.Alignment
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import moe.shizuku.manager.R
import moe.shizuku.manager.guide.GuideTopic
import moe.shizuku.manager.guide.ShakeGuideHost
import moe.shizuku.manager.commandium.AiModelPickerScreen
import moe.shizuku.manager.commandium.AiProvider
import moe.shizuku.manager.commandium.AiProviderRepository
import moe.shizuku.manager.commandium.ChatGptSession
import moe.shizuku.manager.ui.compose.GroupDivider
import moe.shizuku.manager.ui.compose.SettingsGroup
import moe.shizuku.manager.ui.compose.SettingsRow
import moe.shizuku.manager.ui.compose.ShizukuExpressiveTheme
import moe.shizuku.manager.ui.compose.ShizukuLazyScaffold
import moe.shizuku.manager.utils.AiClient

/**
 * Full-screen AI provider manager. Lists every configured provider, marks the
 * active one, and offers add (via presets or custom), edit, delete with
 * confirmation, and per-provider connection testing.
 *
 * All buttons stay enabled and labeled so TalkBack never hits a dead end; the
 * delete affordance is hidden (not disabled) when only one provider remains.
 */
@Composable
fun AiManagerScreen(
    onNavigateUp: () -> Unit,
    onChanged: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    var chatGptAccount by remember { mutableStateOf(ChatGptSession.account()) }
    var chatGptBusy by remember { mutableStateOf(false) }
    var chatGptStatus by remember { mutableStateOf<Int?>(null) }
    var providers by remember { mutableStateOf(AiProviderRepository.getProviders()) }
    var activeId by remember { mutableStateOf(AiProviderRepository.getActiveId()) }
    var chatGptModels by remember { mutableStateOf<List<String>?>(null) }
    var loadingChatGptModels by remember { mutableStateOf(false) }
    var showAdd by remember { mutableStateOf(false) }
    var editing by remember { mutableStateOf<AiProvider?>(null) }
    var editingKey by remember { mutableStateOf("") }
    var deleteTarget by remember { mutableStateOf<AiProvider?>(null) }
    var testStatus by remember { mutableStateOf<Map<String, String>>(emptyMap()) }
    var testingId by remember { mutableStateOf<String?>(null) }

    fun refresh() {
        providers = AiProviderRepository.getProviders()
        activeId = AiProviderRepository.getActiveId()
        onChanged()
    }

    fun runTest(provider: AiProvider) {
        scope.launch {
            testingId = provider.id
            testStatus = testStatus - provider.id
            val key = AiProviderRepository.getKey(provider.id)
            if (key.isBlank()) {
                testStatus = testStatus + (provider.id to "nokey")
            } else {
                AiClient.listModels(provider.baseUrl, key)
                    .onSuccess { list -> testStatus = testStatus + (provider.id to "ok:" + list.size) }
                    .onFailure { e -> testStatus = testStatus + (provider.id to "fail:" + (e.message ?: "")) }
            }
            testingId = null
        }
    }

    val modelsToPick = chatGptModels
    val chatGptProvider = providers.firstOrNull { it.id == ChatGptSession.PROVIDER_ID }
    if (modelsToPick != null && chatGptProvider != null) {
        ShizukuExpressiveTheme {
            AiModelPickerScreen(
                providerName = chatGptProvider.name,
                modelOptions = modelsToPick,
                currentModel = chatGptProvider.model,
                onSelect = { model ->
                    AiProviderRepository.update(chatGptProvider.copy(model = model))
                    chatGptModels = null
                    refresh()
                },
                onDismiss = { chatGptModels = null }
            )
        }
        return
    }

    ShizukuExpressiveTheme {
        ShakeGuideHost(GuideTopic.COMMANDIUM)
        ShizukuLazyScaffold(
            title = stringResource(R.string.comput_ai_manager_title),
            onNavigateUp = onNavigateUp,
            actions = {
                TextButton(onClick = { showAdd = true }) {
                    Text(stringResource(R.string.comput_ai_add_provider))
                }
            }
        ) {
            item {
                SettingsGroup(title = "ChatGPT") {
                    SettingsRow(
                        icon = null,
                        title = stringResource(if (chatGptAccount == null) R.string.chatgpt_continue else R.string.chatgpt_disconnect),
                        summary = chatGptAccount ?: stringResource(R.string.chatgpt_plan_description),
                        enabled = !chatGptBusy,
                        onClick = {
                            chatGptBusy = true
                            chatGptStatus = null
                            scope.launch {
                                try {
                                    if (chatGptAccount == null) {
                                        ChatGptSession.signIn(context)
                                    } else {
                                        if (!ChatGptSession.signOut()) chatGptStatus = R.string.chatgpt_revoke_failed
                                        AiProviderRepository.remove(ChatGptSession.PROVIDER_ID)
                                    }
                                } catch (e: CancellationException) {
                                    throw e
                                } catch (_: Exception) {
                                    chatGptStatus = R.string.chatgpt_connection_failed
                                } finally {
                                    chatGptAccount = ChatGptSession.account()
                                    chatGptBusy = false
                                    refresh()
                                }
                                if (chatGptAccount != null) {
                                    val models = AiClient.listModels(ChatGptSession.PROVIDER_URL, ChatGptSession.PROVIDER_ID)
                                        .getOrDefault(emptyList())
                                    AiProviderRepository.selectChatGpt(models.firstOrNull().orEmpty())
                                    AiProviderRepository.setCachedModels(
                                        ChatGptSession.PROVIDER_ID, ChatGptSession.PROVIDER_URL, models
                                    )
                                    refresh()
                                }
                            }
                        }
                    )
                    val status = if (chatGptBusy) R.string.chatgpt_connection_wait else chatGptStatus
                    if (status != null) {
                        Text(stringResource(status), modifier = Modifier.padding(16.dp))
                    }
                }
            }
            item {
                SettingsGroup(title = stringResource(R.string.comput_ai_manager_title)) {
                    if (providers.isEmpty()) {
                        Column(
                            modifier = Modifier.fillMaxWidth().padding(32.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                        ) {
                            Spacer(Modifier.height(16.dp))
                            Icon(
                                imageVector = Icons.Rounded.AutoAwesome,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.size(48.dp),
                            )
                            Spacer(Modifier.height(16.dp))
                            Text(
                                text = stringResource(R.string.comput_ai_empty_title),
                                style = MaterialTheme.typography.titleMedium,
                            )
                            Spacer(Modifier.height(8.dp))
                            Text(
                                text = stringResource(R.string.comput_ai_empty_body),
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            Spacer(Modifier.height(16.dp))
                            Button(onClick = { showAdd = true }) {
                                Text(stringResource(R.string.comput_ai_add_provider))
                            }
                        }
                    } else {
                        providers.forEachIndexed { index, provider ->
                        if (index > 0) GroupDivider()
                        val isActive = provider.id == activeId
                        val hasKey = AiProviderRepository.getKey(provider.id).isNotBlank()
                        val summary = buildString {
                                                    if (provider.model.isNotBlank()) append(provider.model)
                                                    if (provider.model.isNotBlank()) append(" - ")
                                                    append(
                                                        if (provider.id == ChatGptSession.PROVIDER_ID) chatGptAccount.orEmpty()
                                                        else if (hasKey) stringResource(R.string.comput_ai_key_saved)
                                                        else stringResource(R.string.comput_ai_key_missing)
                                                    )
                                                }
                        SettingsRow(
                            icon = null,
                            title = provider.name.ifBlank { provider.baseUrl },
                            summary = summary,
                            stateDescription = if (isActive) stringResource(R.string.comput_ai_active) else null,
                            onClick = {
                                AiProviderRepository.setActive(provider.id)
                                refresh()
                            },
                            trailing = {
                                RadioButton(
                                    selected = isActive,
                                    onClick = {
                                        AiProviderRepository.setActive(provider.id)
                                        refresh()
                                    }
                                )
                            }
                        )
                        Row(modifier = Modifier.fillMaxWidth()) {
                            TextButton(onClick = { runTest(provider) }) {
                                Text(stringResource(R.string.comput_ai_test_connection))
                            }
                            if (provider.id == ChatGptSession.PROVIDER_ID) {
                                TextButton(
                                    enabled = chatGptAccount != null && !chatGptBusy && !loadingChatGptModels,
                                    onClick = {
                                        loadingChatGptModels = true
                                        testStatus = testStatus - provider.id
                                        scope.launch {
                                            try {
                                                val fetched = AiClient.listModels(provider.baseUrl, ChatGptSession.PROVIDER_ID)
                                                val fresh = AiProviderRepository.displayModels(provider.baseUrl, fetched.getOrDefault(emptyList()))
                                                if (fresh.isNotEmpty()) {
                                                    AiProviderRepository.setCachedModels(provider.id, provider.baseUrl, fresh)
                                                }
                                                val choices = fresh.ifEmpty { AiProviderRepository.getCachedModels(provider.id, provider.baseUrl) }
                                                if (choices.isEmpty()) {
                                                    testStatus = testStatus + (provider.id to "nomodels")
                                                } else {
                                                    chatGptModels = choices
                                                }
                                            } finally {
                                                loadingChatGptModels = false
                                            }
                                        }
                                    }
                                ) {
                                    Text(stringResource(if (loadingChatGptModels) R.string.comput_ai_model_loading else R.string.comput_ai_pick_model))
                                }
                            } else {
                                TextButton(onClick = {
                                    editing = provider
                                    editingKey = AiProviderRepository.getKey(provider.id)
                                }) {
                                    Text(stringResource(R.string.comput_ai_edit_provider))
                                }
                            }
                            if (provider.id != ChatGptSession.PROVIDER_ID && providers.size > 1) {
                                TextButton(onClick = { deleteTarget = provider }) {
                                    Text(stringResource(R.string.comput_ai_delete_provider))
                                }
                            }
                        }
                        val status = testStatus[provider.id]
                        val testing = testingId == provider.id
                        if (testing || status != null) {
                            Text(
                                text = when {
                                    testing -> stringResource(R.string.comput_ai_test_testing)
                                    status == "nokey" -> stringResource(R.string.comput_ai_test_no_key)
                                    status == "nomodels" -> stringResource(R.string.comput_ai_switch_fail)
                                    status != null && status.startsWith("ok:") ->
                                        stringResource(
                                            R.string.comput_ai_test_ok,
                                            status.removePrefix("ok:").toIntOrNull() ?: 0
                                        )
                                    status != null && status.startsWith("fail:") ->
                                        stringResource(
                                            R.string.comput_ai_test_fail,
                                            status.removePrefix("fail:")
                                        )
                                    else -> ""
                                },
                                style = MaterialTheme.typography.bodySmall,
                                modifier = Modifier.padding(horizontal = 16.dp)
                            )
                            Spacer(Modifier.height(4.dp))
                        }
                    }
                }
                }
            }
        }
    }

    if (showAdd) {
        AiProviderDialog(
            providerId = null,
            currentName = "",
            currentBaseUrl = "",
            currentModel = "",
            currentApiKey = "",
            onDismiss = { showAdd = false },
            onSave = { name, baseUrl, model, apiKey ->
                if (AiProviderRepository.add(name, baseUrl, model, apiKey) == null) {
                    Toast.makeText(context, R.string.comput_ai_key_save_failed, Toast.LENGTH_LONG).show()
                } else {
                    showAdd = false
                    refresh()
                }
            }
        )
    }

    val target = editing
    if (target != null) {
        AiProviderDialog(
            providerId = target.id,
            currentName = target.name,
            currentBaseUrl = target.baseUrl,
            currentModel = target.model,
            currentApiKey = editingKey,
            onDismiss = { editing = null },
            onSave = { name, baseUrl, model, apiKey ->
                if (apiKey != editingKey && !AiProviderRepository.setKey(target.id, apiKey)) {
                    Toast.makeText(context, R.string.comput_ai_key_save_failed, Toast.LENGTH_LONG).show()
                } else {
                    AiProviderRepository.update(target.copy(name = name, baseUrl = baseUrl, model = model))
                    if (apiKey != editingKey) AiProviderRepository.removeModelCache(target.id)
                    editing = null
                    refresh()
                }
            }
        )
    }

    val doomed = deleteTarget
    if (doomed != null) {
        AlertDialog(
            onDismissRequest = { deleteTarget = null },
            title = { Text(stringResource(R.string.comput_ai_delete_confirm_title)) },
            text = {
                Text(
                    stringResource(
                        R.string.comput_ai_delete_confirm_text,
                        doomed.name.ifBlank { doomed.baseUrl }
                    )
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    AiProviderRepository.remove(doomed.id)
                    deleteTarget = null
                    refresh()
                }) {
                    Text(stringResource(R.string.comput_ai_delete_provider))
                }
            },
            dismissButton = {
                TextButton(onClick = { deleteTarget = null }) {
                    Text(stringResource(android.R.string.cancel))
                }
            },
            containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
            shape = MaterialTheme.shapes.extraLarge
        )
    }
}

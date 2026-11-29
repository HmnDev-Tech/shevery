package moe.shizuku.manager.home

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import moe.shizuku.manager.R
import moe.shizuku.manager.commandium.AiProviderRepository
import moe.shizuku.manager.utils.AiClient

@Composable
internal fun HomeAgentDialog(serviceRunning: Boolean, onDismiss: () -> Unit) {
    val scope = rememberCoroutineScope()
    val provider = remember { AiProviderRepository.getActive() }
    val credential = remember(provider) { provider?.let { AiProviderRepository.getKey(it.id) }.orEmpty() }
    val configured = provider != null && provider.model.isNotBlank() && credential.isNotBlank()
    var prompt by remember { mutableStateOf("") }
    var answer by remember { mutableStateOf("") }
    var loading by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.home_agent_title)) },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Text(stringResource(if (serviceRunning) R.string.home_agent_running else R.string.home_agent_stopped))
                if (!configured) {
                    Text(stringResource(R.string.comput_ai_error_hint))
                } else {
                    OutlinedTextField(
                        value = prompt,
                        onValueChange = { prompt = it },
                        label = { Text(stringResource(R.string.home_agent_prompt)) },
                        enabled = !loading,
                        modifier = Modifier.fillMaxWidth()
                    )
                }
                if (loading) Text(stringResource(R.string.home_agent_working))
                if (failed) Text(stringResource(R.string.comput_ai_error_hint))
                if (answer.isNotBlank()) {
                    SelectionContainer { Text(answer) }
                }
            }
        },
        confirmButton = {
            TextButton(
                enabled = configured && !loading && prompt.isNotBlank(),
                onClick = {
                    val selected = provider ?: return@TextButton
                    loading = true
                    failed = false
                    answer = ""
                    scope.launch {
                        try {
                            val question = prompt.trim()
                            val status = if (serviceRunning) "running" else "stopped"
                            AiClient.chatCompletion(
                                baseUrl = selected.baseUrl,
                                apiKey = credential,
                                model = selected.model,
                                systemPrompt = "Help diagnose Shevery on Android. Its service is $status. " +
                                    "You can explain settings and troubleshooting steps. You cannot execute actions.",
                                userPrompt = question
                            ).onSuccess { answer = it }.onFailure { failed = true }
                        } finally {
                            loading = false
                        }
                    }
                }
            ) { Text(stringResource(R.string.home_agent_send)) }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(android.R.string.cancel)) }
        }
    )
}

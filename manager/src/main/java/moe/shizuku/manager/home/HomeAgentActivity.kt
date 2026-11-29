package moe.shizuku.manager.home

import android.os.Bundle
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.Button
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import moe.shizuku.manager.R
import moe.shizuku.manager.app.AppActivity
import moe.shizuku.manager.commandium.AiProviderRepository
import moe.shizuku.manager.ui.compose.ShizukuExpressiveTheme
import moe.shizuku.manager.ui.compose.ShizukuLazyScaffold
import moe.shizuku.manager.utils.AiClient
import rikka.shizuku.Shizuku

class HomeAgentActivity : AppActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            val state by HomeAgentSession.state.collectAsState()
            val provider = AiProviderRepository.getActive()
            val ready = provider != null && provider.model.isNotBlank() &&
                AiProviderRepository.getKey(provider.id).isNotBlank()

            ShizukuExpressiveTheme {
                ShizukuLazyScaffold(
                    title = stringResource(R.string.home_agent_title),
                    onNavigateUp = { finish() }
                ) {
                    item {
                        OutlinedTextField(
                            value = state.prompt,
                            onValueChange = HomeAgentSession::edit,
                            label = { Text(stringResource(R.string.home_agent_prompt)) },
                            enabled = !state.running,
                            modifier = Modifier.fillMaxWidth()
                        )
                    }
                    item {
                        Button(
                            onClick = HomeAgentSession::send,
                            enabled = ready && !state.running && state.prompt.isNotBlank()
                        ) { Text(stringResource(R.string.home_agent_send)) }
                    }
                    if (state.running) {
                        item { Text(stringResource(R.string.home_agent_working)) }
                    }
                    if (state.failed || !ready) {
                        item { Text(stringResource(R.string.comput_ai_error_hint)) }
                    }
                    if (state.answer.isNotBlank()) {
                        item { SelectionContainer { Text(state.answer) } }
                    }
                }
            }
        }
    }
}

private object HomeAgentSession {
    data class State(
        val prompt: String = "",
        val running: Boolean = false,
        val answer: String = "",
        val failed: Boolean = false,
    )

    // The request and its result belong to the app process, independent of the screen lifecycle.
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    val state = MutableStateFlow(State())

    fun edit(prompt: String) {
        if (!state.value.running) state.value = state.value.copy(prompt = prompt)
    }

    fun send() {
        val current = state.value
        if (current.running || current.prompt.isBlank()) return
        val provider = AiProviderRepository.getActive() ?: return
        val credential = AiProviderRepository.getKey(provider.id)
        if (provider.model.isBlank() || credential.isBlank()) return
        state.value = current.copy(running = true, answer = "", failed = false)
        scope.launch {
            val service = if (Shizuku.pingBinder()) "running" else "stopped"
            val result = AiClient.chatCompletion(
                baseUrl = provider.baseUrl,
                apiKey = credential,
                model = provider.model,
                systemPrompt = "Help diagnose Shevery on Android. Its service is $service. " +
                    "You can explain settings and troubleshooting steps. You cannot execute actions.",
                userPrompt = current.prompt.trim()
            )
            state.value = current.copy(answer = result.getOrDefault(""), failed = result.isFailure)
        }
    }
}

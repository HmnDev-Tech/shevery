package moe.shizuku.manager.comput

import android.app.Application
import android.content.Context
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import org.json.JSONObject

internal class ComputViewModel(application: Application) : AndroidViewModel(application) {
    private val preferences = application.getSharedPreferences("comput", Context.MODE_PRIVATE)
    private val sessions = ComputMode.entries.associateWith { mode ->
        ComputState(mode = mode, macros = loadMacros(mode))
    }.toMutableMap()
    private val current = MutableStateFlow(sessions.getValue(ComputMode.ADB))
    val state = current.asStateFlow()
    private var active: Job? = null

    fun select(mode: ComputMode) {
        val previous = current.value
        if (previous.running || previous.mode == mode) return
        sessions[previous.mode] = previous
        current.value = sessions.getValue(mode)
    }

    fun clear() {
        current.value = current.value.copy(output = "")
    }

    fun run(command: String) {
        val session = current.value
        if (session.running) return
        val script = try {
            shellCommand(session.mode, command)
        } catch (error: IllegalArgumentException) {
            current.value = session.finish(error.message.orEmpty())
            return
        }
        current.value = session.start(command)
        active = viewModelScope.launch {
            val stopped = if (session.mode == ComputMode.TERMUX) {
                "Stopped waiting. The command may still be running in Termux."
            } else "Stopped."
            val output = try {
                withTimeout(30 * 60_000L) {
                    when (session.mode) {
                        ComputMode.ADB -> runAdb(script)
                        ComputMode.TERMUX -> runTermux(getApplication(), script)
                    }
                }
            } catch (_: TimeoutCancellationException) {
                "Timeout. $stopped"
            } catch (_: CancellationException) {
                stopped
            } catch (error: Exception) {
                error.message ?: error.javaClass.simpleName
            }
            current.value = current.value.finish(output)
        }
    }

    fun cancel() {
        active?.cancel()
    }

    fun saveMacro(name: String, command: String) {
        if (name.isBlank() || name.length > 64 || command.isBlank() || command.length > 16384) return
        storeMacros(current.value.macros + (name.trim() to command))
    }

    fun deleteMacro(name: String) {
        storeMacros(current.value.macros - name)
    }

    private fun storeMacros(macros: Map<String, String>) {
        val session = current.value
        preferences.edit().putString(session.mode.name, JSONObject(macros).toString()).apply()
        current.value = session.copy(macros = macros)
    }

    // Old Comput stored arrays of commands in settings. Only offer them for
    // manual review in ADB mode. Never replay them on migration or selection.
    private fun loadMacros(mode: ComputMode): Map<String, String> {
        val raw = preferences.getString(mode.name, null) ?: return emptyMap()
        val json = runCatching { JSONObject(raw) }.getOrNull() ?: return emptyMap()
        return buildMap {
            for (name in json.keys()) {
                val lines = json.optJSONArray(name)
                val command = if (lines != null) {
                    (0 until lines.length()).joinToString("\n") { lines.optString(it) }
                } else json.optString(name)
                if (command.isNotBlank()) put(name, command)
            }
        }
    }
}

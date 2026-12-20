package moe.shizuku.manager.starter

import java.util.concurrent.TimeoutException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/** One interactive launch, owned by the ViewModel rather than an Activity observer. */
internal class StarterLaunch(private val nowMillis: () -> Long) {
    enum class Phase { STARTING, STARTED, FAILED }

    data class State(
        val phase: Phase = Phase.STARTING,
        val output: String = "",
        val error: Exception? = null,
        val closeAtMillis: Long? = null,
    )

    private val mutableState = MutableStateFlow(State())
    val state = mutableState.asStateFlow()

    fun appendOutput(output: String) {
        mutableState.update { it.copy(output = it.output + output) }
    }

    fun appendLine(line: String) = appendOutput("$line\n")

    suspend fun waitForRootLaunch(
        runCommand: suspend () -> Int,
        awaitBinder: suspend () -> Boolean,
    ) {
        val exitCode = runCommand()
        check(exitCode == 0) { "Root starter exited with code $exitCode." }

        appendLine("\nWaiting for service...")
        if (!awaitBinder()) {
            throw TimeoutException("Timed out waiting for Shevery service to initialize.")
        }
    }

    suspend fun run(
        operation: suspend () -> Unit,
        onStarted: () -> Unit,
        onFailed: (Exception) -> Unit,
    ) {
        try {
            operation()
            onStarted()
            val closeAt = nowMillis() + 3_000L
            mutableState.update {
                it.copy(
                    phase = Phase.STARTED,
                    output = it.output + "Service started, this window will be automatically closed in 3 seconds\n",
                    closeAtMillis = closeAt,
                )
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            mutableState.update { it.copy(phase = Phase.FAILED, error = error) }
            onFailed(error)
        }
    }
}

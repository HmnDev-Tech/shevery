package moe.shizuku.manager.comput.agent

import android.accessibilityservice.AccessibilityService
import android.app.Activity
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.view.accessibility.AccessibilityEvent
import androidx.annotation.RequiresApi
import java.util.UUID
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import moe.shizuku.manager.R

internal object AgentTermux {
    const val PACKAGE = "com.termux"
    const val PERMISSION = "com.termux.permission.RUN_COMMAND"
    const val SHELL = "/data/data/com.termux/files/usr/bin/sh"
    private const val EXTRA = "com.termux.RUN_COMMAND_"
    private val results = mutableMapOf<String, CompletableDeferred<AgentTools.Output>>()

    suspend fun run(context: Context, command: String): AgentTools.Output {
        check(context.checkSelfPermission(PERMISSION) == PackageManager.PERMISSION_GRANTED) {
            context.getString(R.string.agent_termux_permission_missing)
        }
        val token = UUID.randomUUID().toString()
        val result = CompletableDeferred<AgentTools.Output>()
        results[token] = result
        // Termux must be able to attach its result bundle. The recipient and token are explicit.
        val reply = PendingIntent.getBroadcast(context, 0,
            Intent(context, AgentTermuxResultReceiver::class.java)
                .setData(Uri.Builder().scheme("shevery-agent-result").authority("termux").appendPath(token).build()),
            PendingIntent.FLAG_ONE_SHOT or
                (if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0),
        )
        try {
            val intent = Intent("com.termux.RUN_COMMAND")
                .setClassName(PACKAGE, "com.termux.app.RunCommandService")
                .putExtra(EXTRA + "PATH", SHELL)
                .putExtra(EXTRA + "ARGUMENTS", arrayOf("-c", command))
                .putExtra(EXTRA + "BACKGROUND", true)
                .putExtra(EXTRA + "PENDING_INTENT", reply)
            check(context.startService(intent) != null) { context.getString(R.string.agent_termux_unavailable) }
            return withTimeoutOrNull(120_000) { result.await() }
                ?: AgentTools.Output(context.getString(R.string.agent_termux_no_result), true)
        } finally {
            reply.cancel()
            results.remove(token)
        }
    }

    fun receive(context: Context, intent: Intent) {
        val token = intent.data?.lastPathSegment ?: return
        val result = results[token] ?: return
        val bundle = intent.getBundleExtra("result") ?: return
        val err = bundle.getInt("err", Activity.RESULT_OK)
        val exitCode = bundle.getInt("exitCode", -1)
        val text = buildString {
            if (bundle.containsKey("exitCode")) appendLine(context.getString(R.string.agent_exit_code, exitCode))
            bundle.getString("stdout")?.takeLast(10_000)?.takeIf(String::isNotBlank)?.let { appendLine(it) }
            bundle.getString("stderr")?.takeLast(10_000)?.takeIf(String::isNotBlank)
                ?.let { append("[stderr] ").appendLine(it) }
            bundle.getString("errmsg")?.take(2_000)?.takeIf(String::isNotBlank)?.let { appendLine(it) }
        }
        result.complete(AgentTools.Output(text.trim().ifBlank { context.getString(R.string.comput_agent_no_output) },
            err != Activity.RESULT_OK || exitCode != 0))
    }

    suspend fun type(context: Context, command: String): AgentTools.Output {
        check(Build.VERSION.SDK_INT >= 33) { context.getString(R.string.agent_termux_input_api) }
        check(TermuxInputService.current != null) { context.getString(R.string.agent_termux_input_disabled) }
        val typed = withTimeoutOrNull(45_000) {
            while (TermuxInputService.current?.typeIntoFocusedTerminal(command) != true) delay(150)
            true
        } ?: false
        return if (typed) AgentTools.Output(context.getString(R.string.agent_termux_typed), false)
        else AgentTools.Output(context.getString(R.string.agent_termux_input_timeout), true)
    }
}

class AgentTermuxResultReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) = AgentTermux.receive(context, intent)
}

/** Only the active Termux terminal may receive input. No screen content is collected. */
class TermuxInputService : AccessibilityService() {
    override fun onAccessibilityEvent(event: AccessibilityEvent?) = Unit
    override fun onInterrupt() = Unit

    override fun onServiceConnected() {
        current = this
    }

    override fun onDestroy() {
        if (current === this) current = null
        super.onDestroy()
    }

    @RequiresApi(33)
    internal fun typeIntoFocusedTerminal(command: String): Boolean {
        val editor = inputMethod?.currentInputEditorInfo ?: return false
        if (editor.packageName != AgentTermux.PACKAGE) return false
        val focused = rootInActiveWindow?.findFocus(android.view.accessibility.AccessibilityNodeInfo.FOCUS_INPUT)
            ?: return false
        if (focused.packageName != AgentTermux.PACKAGE || focused.viewIdResourceName != "com.termux:id/terminal_view") {
            return false
        }
        val connection = inputMethod?.currentInputConnection ?: return false
        connection.commitText(command, 1, null)
        return true
    }

    companion object {
        internal var current: TermuxInputService? = null
            private set
    }
}

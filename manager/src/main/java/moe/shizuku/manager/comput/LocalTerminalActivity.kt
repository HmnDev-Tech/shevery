package moe.shizuku.manager.comput

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.IBinder
import android.content.ClipboardManager
import android.graphics.Color
import android.os.Bundle
import android.util.Log
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.inputmethod.InputMethodManager
import androidx.fragment.app.FragmentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Keyboard
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.Alignment
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.core.content.ContextCompat
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import com.termux.terminal.TerminalSession
import com.termux.terminal.TerminalSessionClient
import com.termux.view.TerminalView
import com.termux.view.TerminalViewClient
import moe.shizuku.manager.R
import moe.shizuku.manager.security.AuthManager
import moe.shizuku.manager.ui.compose.ShizukuExpressiveTheme
import rikka.core.util.ClipboardUtils
import java.lang.ref.WeakReference

class LocalTerminalActivity : FragmentActivity() {
    private var unlocked by mutableStateOf(false)
    private var terminal by mutableStateOf<LocalTerminalModel?>(null)
    private var bound = false
    private var startError by mutableStateOf<String?>(null)
    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, binder: IBinder) {
            terminal = (binder as LocalTerminalService.SessionBinder).model
        }

        override fun onServiceDisconnected(name: ComponentName) {
            terminal = null
        }
    }

    private fun startTerminal(retry: Boolean = false) {
        try {
            ContextCompat.startForegroundService(this, Intent(this, LocalTerminalService::class.java).apply {
                action = if (retry) LocalTerminalService.ACTION_RETRY else LocalTerminalService.ACTION_OPEN
            })
            if (!bound) {
                bound = bindService(Intent(this, LocalTerminalService::class.java), connection, Context.BIND_AUTO_CREATE)
                check(bound) { "Unable to bind terminal service" }
            }
            startError = null
        } catch (error: Exception) {
            startError = error.localizedMessage ?: error.toString()
        }
    }

    override fun onResume() {
        super.onResume()
        // A notification can reopen this Activity directly after the app lock expires.
        unlocked = AuthManager.isAppOpenSessionValid()
        if (unlocked && !bound) startTerminal()
    }

    override fun onStop() {
        // Keep the service running, but detach the display until the next auth check.
        unlocked = false
        super.onStop()
    }

    override fun onDestroy() {
        if (bound) unbindService(connection)
        super.onDestroy()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            ShizukuExpressiveTheme {
                Surface {
                    Column(Modifier.fillMaxSize().safeDrawingPadding().imePadding()) {
                        if (!unlocked) {
                            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                                FilledTonalButton(onClick = {
                                    AuthManager.authenticate(
                                        activity = this@LocalTerminalActivity,
                                        title = getString(R.string.security_auth_prompt_title),
                                        subtitle = getString(R.string.security_auth_prompt_app_open)
                                    ) { success ->
                                        if (success) {
                                            unlocked = true
                                            if (!bound) startTerminal()
                                        }
                                    }
                                }) { Text(stringResource(R.string.security_auth_prompt_title)) }
                            }
                            return@Column
                        }
                        Text(
                            stringResource(R.string.comput_local_warning),
                            Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                            style = MaterialTheme.typography.bodySmall
                        )
                        val model = terminal
                        val error = startError ?: model?.error
                        if (model?.stopped == true) {
                            LaunchedEffect(Unit) { finish() }
                            return@Column
                        }
                        if (model == null || model.session == null || error != null) {
                            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                                if (error == null) {
                                    LinearProgressIndicator(Modifier.fillMaxWidth())
                                    Text(stringResource(R.string.comput_local_install))
                                } else {
                                    Text(error)
                                    FilledTonalButton(onClick = { startTerminal(retry = true) }) {
                                        Text(stringResource(R.string.shevery_update_retry))
                                    }
                                }
                            }
                            return@Column
                        }
                        val terminal = model
                        val size = with(LocalDensity.current) { 14.sp.roundToPx() }
                        val session = terminal.session ?: return@Column
                        key(session) {
                            AndroidView(
                                modifier = Modifier.weight(1f).fillMaxWidth(),
                                factory = { context ->
                                    TerminalView(context, null).apply {
                                        isFocusableInTouchMode = true
                                        setBackgroundColor(Color.BLACK)
                                        setTerminalViewClient(terminal)
                                        setTextSize(size)
                                        terminal.display = WeakReference(this)
                                        attachSession(session)
                                        requestFocus()
                                    }
                                },
                                onRelease = { view ->
                                    if (terminal.display.get() === view) terminal.display.clear()
                                }
                            )
                        }
                        if (terminal.exited) {
                            FilledTonalButton(onClick = { startTerminal(retry = true) }, modifier = Modifier.padding(8.dp)) {
                                Text(stringResource(R.string.comput_local_restart))
                            }
                        } else {
                            Row(
                                Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 4.dp),
                                horizontalArrangement = Arrangement.spacedBy(4.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                for (key in TerminalQuickKey.entries) {
                                    FilledTonalButton(
                                        onClick = { session.write(key.sequence) },
                                        modifier = Modifier.weight(if (key == TerminalQuickKey.ENTER) 1.6f else 1f),
                                        shape = RoundedCornerShape(16.dp),
                                        contentPadding = PaddingValues(horizontal = 4.dp)
                                    ) { Text(key.label) }
                                }
                                IconButton(onClick = terminal::keyboard) {
                                    Icon(Icons.Rounded.Keyboard, stringResource(R.string.comput_local_keyboard))
                                }
                            }
                            Row(Modifier.horizontalScroll(rememberScrollState()).padding(horizontal = 4.dp)) {
                                for ((label, sequence) in keys) {
                                    TextButton(onClick = { session.write(sequence) }) { Text(label) }
                                }
                                TextButton(onClick = {
                                    startService(Intent(this@LocalTerminalActivity, LocalTerminalService::class.java)
                                        .setAction(LocalTerminalService.ACTION_STOP))
                                }) { Text(stringResource(R.string.comput_local_stop)) }
                            }
                        }
                    }
                }
            }
        }
    }
}

private val keys = listOf(
    "ESC" to "\u001b", "TAB" to "\t", "Ctrl+C" to "\u0003", "Ctrl+D" to "\u0004",
    "←" to "\u001b[D", "↑" to "\u001b[A", "↓" to "\u001b[B", "→" to "\u001b[C"
)

// The started service owns the session. The view is only a detachable display.
internal class LocalTerminalModel(
    private val onIdle: () -> Unit,
    private val onRestart: () -> Unit
) : TerminalSessionClient, TerminalViewClient {
    var display = WeakReference<TerminalView>(null)
    var exited by mutableStateOf(false)
        private set
    var session by mutableStateOf<TerminalSession?>(null)
        private set
    var error by mutableStateOf<String?>(null)
        private set
    var stopped by mutableStateOf(false)
        private set

    fun preparing() {
        session = null
        exited = false
        error = null
        stopped = false
    }

    fun attach(next: TerminalSession) {
        // Create the PTY even if installation completes after the Activity has left.
        session = next
        next.updateSize(80, 24, 8, 16)
    }

    fun fail(failure: Throwable) {
        error = failure.localizedMessage ?: failure.toString()
        stopProcess()
        onIdle()
    }

    private fun stopProcess() {
        session?.takeIf { it.pid > 0 }?.finishIfRunning()
    }

    fun close() {
        stopped = true
        display.clear()
        stopProcess()
        session = null
    }

    fun keyboard() {
        val view = display.get() ?: return
        view.requestFocus()
        view.context.getSystemService(InputMethodManager::class.java)?.showSoftInput(view, 0)
    }

    override fun onTextChanged(changed: TerminalSession) {
        if (changed === session) display.get()?.onScreenUpdated()
    }

    override fun onSessionFinished(finished: TerminalSession) {
        if (finished === session) {
            exited = true
            if (!stopped) onIdle()
        }
    }

    override fun onCopyTextToClipboard(session: TerminalSession, text: String) {
        display.get()?.let { ClipboardUtils.put(it.context, text) }
    }

    override fun onPasteTextFromClipboard(session: TerminalSession) {
        val context = display.get()?.context ?: return
        val clip = context.getSystemService(ClipboardManager::class.java)?.primaryClip ?: return
        if (clip.itemCount > 0) clip.getItemAt(0).text?.let { session.emulator?.paste(it.toString()) }
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent, session: TerminalSession): Boolean {
        if (!exited || keyCode != KeyEvent.KEYCODE_ENTER) return false
        onRestart()
        return true
    }

    override fun onSingleTapUp(event: MotionEvent) = keyboard()
    override fun onColorsChanged(session: TerminalSession) = onTextChanged(session)
    override fun onTerminalCursorStateChange(state: Boolean) { display.get()?.invalidate() }
    override fun onTitleChanged(session: TerminalSession) = Unit
    override fun onBell(session: TerminalSession) = Unit
    override fun getTerminalCursorStyle(): Int? = null
    override fun onScale(scale: Float) = 1f
    override fun shouldBackButtonBeMappedToEscape() = false
    override fun shouldEnforceCharBasedInput() = false
    override fun shouldUseCtrlSpaceWorkaround() = false
    override fun isTerminalViewSelected() = true
    override fun copyModeChanged(copyMode: Boolean) = Unit
    override fun onKeyUp(keyCode: Int, event: KeyEvent) = false
    override fun onLongPress(event: MotionEvent) = false
    override fun readControlKey() = false
    override fun readAltKey() = false
    override fun readShiftKey() = false
    override fun readFnKey() = false
    override fun onCodePoint(codePoint: Int, ctrlDown: Boolean, session: TerminalSession) = false
    override fun onEmulatorSet() = Unit
    override fun logError(tag: String, message: String) { Log.e(tag, message) }
    override fun logWarn(tag: String, message: String) { Log.w(tag, message) }
    override fun logInfo(tag: String, message: String) = Unit
    override fun logDebug(tag: String, message: String) = Unit
    override fun logVerbose(tag: String, message: String) = Unit
    override fun logStackTraceWithMessage(tag: String, message: String, e: Exception) { Log.e(tag, message, e) }
    override fun logStackTrace(tag: String, e: Exception) { Log.e(tag, "Terminal", e) }
}

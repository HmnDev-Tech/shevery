package moe.shizuku.manager.comput

import android.app.Application
import android.content.ClipboardManager
import android.graphics.Color
import android.os.Bundle
import android.util.Log
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.inputmethod.InputMethodManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.ViewModelProvider
import com.termux.terminal.TerminalSession
import com.termux.terminal.TerminalSessionClient
import com.termux.view.TerminalView
import com.termux.view.TerminalViewClient
import moe.shizuku.manager.R
import moe.shizuku.manager.ui.compose.ShizukuExpressiveTheme
import rikka.core.util.ClipboardUtils
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import java.lang.ref.WeakReference

class LocalTerminalActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val terminal = ViewModelProvider(this)[LocalTerminalModel::class.java]
        setContent {
            ShizukuExpressiveTheme {
                Surface {
                    Column(Modifier.fillMaxSize().safeDrawingPadding().imePadding()) {
                        Text(
                            stringResource(R.string.comput_local_warning),
                            Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                            style = MaterialTheme.typography.bodySmall
                        )
                        val size = with(LocalDensity.current) { 14.sp.roundToPx() }
                        val session = terminal.session
                        if (session == null) {
                            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                                val error = terminal.error
                                if (error == null) {
                                    LinearProgressIndicator(Modifier.fillMaxWidth())
                                    Text(stringResource(R.string.comput_local_install))
                                } else {
                                    Text(error)
                                    FilledTonalButton(onClick = terminal::install) {
                                        Text(stringResource(R.string.shevery_update_retry))
                                    }
                                }
                            }
                            return@Column
                        }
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
                                        post { terminal.keyboard() }
                                    }
                                }
                            )
                        }
                        if (terminal.exited) {
                            FilledTonalButton(onClick = terminal::restart, modifier = Modifier.padding(8.dp)) {
                                Text(stringResource(R.string.comput_local_restart))
                            }
                        } else {
                            Row(Modifier.horizontalScroll(rememberScrollState()).padding(horizontal = 4.dp)) {
                                for ((label, sequence) in keys) {
                                    TextButton(onClick = { session.write(sequence) }) { Text(label) }
                                }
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

// Keep the PTY across configuration changes without retaining the old Activity.
class LocalTerminalModel(app: Application) : AndroidViewModel(app), TerminalSessionClient, TerminalViewClient {
    var display = WeakReference<TerminalView>(null)
    var exited by mutableStateOf(false)
        private set
    private val runtime = TermuxRuntime(app)
    var session by mutableStateOf<TerminalSession?>(null)
        private set
    var error by mutableStateOf<String?>(null)
        private set

    init { install() }

    fun install() {
        error = null
        viewModelScope.launch {
            try {
                runtime.prepare()
                session = runtime.session(this@LocalTerminalModel)
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (failure: Exception) {
                error = failure.localizedMessage ?: failure.toString()
            }
        }
    }

    fun restart() {
        if (!exited) return
        session = runtime.session(this)
        exited = false
    }

    override fun onCleared() {
        display.clear()
        // The PTY is created lazily on layout. Never signal pid 0.
        session?.takeIf { it.pid > 0 }?.finishIfRunning()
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
        if (finished === session) exited = true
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
        restart()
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

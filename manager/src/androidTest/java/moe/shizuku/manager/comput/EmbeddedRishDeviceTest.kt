package moe.shizuku.manager.comput

import android.os.ParcelFileDescriptor
import android.os.Process
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.termux.terminal.TerminalSession
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertTrue
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import rikka.shizuku.Shizuku

/**
 * Real Android integration, no fake id or simulated Binder. Use an isolated
 * emulator with ADB (not root), internet access and the debug APK installed.
 */
@RunWith(AndroidJUnit4::class)
class EmbeddedRishDeviceTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext

    @Test fun uid2000InTheSameTerminalAndReturnToTermux() {
        val info = context.applicationInfo
        // UiAutomation runs this command as the real Android shell user.
        val command = "timeout 30 '${info.nativeLibraryDir}/libshizuku.so' --apk='${info.sourceDir}'"
        ParcelFileDescriptor.AutoCloseInputStream(
            instrumentation.uiAutomation.executeShellCommand(command)
        ).use { stream ->
            val output = stream.bufferedReader().readText()
            android.util.Log.i("ComputRishTest", "Starter: $output")
        }
        eventually("Shevery never attached with UID 2000", 60_000) {
            Shizuku.pingBinder() && runCatching { Shizuku.getUid() == 2000 }.getOrDefault(false)
        }

        val runtime = TermuxRuntime(context)
        runBlocking { runtime.prepare() }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val model = LocalTerminalModel({}, {})
        val bridge = EmbeddedRishBridge(scope)
        lateinit var session: TerminalSession
        try {
            instrumentation.runOnMainSync {
                model.preparing()
                session = runtime.session(model, false, bridge.name)
                model.attach(session)
            }
            send(session, "printf '\\nLOCAL_%s\\n' \"\$(id -u)\"")
            waitFor(session, "LOCAL_${Process.myUid()}")
            send(session, "rish -c 'id -u'; printf '\\nCODE_%s\\n' \"\$?\"")
            waitFor(session, "CODE_0")
            assertTrue(transcript(session), Regex("(?m)^2000\\s*$").containsMatchIn(transcript(session)))

            send(session, "rish -c 'printf stderr_marker >&2; exit 37'; printf '\\nEXIT_%s\\n' \"\$?\"")
            waitFor(session, "EXIT_37")

            send(session, "rish; printf '\\nRISH_RETURN_%s\\n' \"\$?\"")
            waitFor(session, "rish: connected to Shevery")
            send(session, "printf '\\nREMOTE_%s\\n' \"\$(id -u)\"")
            waitFor(session, "REMOTE_2000")
            send(session, "exit")
            waitFor(session, "RISH_RETURN_0")
            send(session, "printf '\\nBACK_%s\\n' \"\$(id -u)\"; command -v pkg")
            waitFor(session, "BACK_${Process.myUid()}")
            waitFor(session, "/data/data/com.termux/files/usr/bin/pkg")
            assertEquals(2000, Shizuku.getUid())

            // Lab's automatic entry must use this very same embedded PTY as well.
            instrumentation.runOnMainSync {
                model.close()
                model.preparing()
                session = runtime.session(model, true, bridge.name)
                model.attach(session)
            }
            waitFor(session, "rish: connected to Shevery")
            send(session, "printf '\\nAUTO_%s\\n' \"\$(id -u)\"")
            waitFor(session, "AUTO_2000")
            send(session, "exit")
            waitFor(session, "~ $")
            send(session, "printf '\\nAFTER_AUTO_%s\\n' \"\$(id -u)\"")
            waitFor(session, "AFTER_AUTO_${Process.myUid()}")
        } finally {
            instrumentation.runOnMainSync { model.close() }
            bridge.close()
            scope.cancel()
        }
    }

    private fun send(session: TerminalSession, command: String) {
        val bytes = (command + "\n").toByteArray()
        instrumentation.runOnMainSync { session.write(bytes, 0, bytes.size) }
    }

    private fun transcript(session: TerminalSession): String {
        var result = ""
        instrumentation.runOnMainSync {
            result = session.emulator?.screen?.transcriptText.orEmpty()
        }
        return result
    }

    private fun waitFor(session: TerminalSession, expected: String) {
        eventually("Missing $expected", 30_000) { expected in transcript(session) }
        android.util.Log.i("ComputRishTest", transcript(session))
    }

    private fun eventually(message: String, timeout: Long, condition: () -> Boolean) {
        val deadline = android.os.SystemClock.elapsedRealtime() + timeout
        while (android.os.SystemClock.elapsedRealtime() < deadline) {
            if (condition()) return
            Thread.sleep(100)
        }
        assertTrue(message, condition())
    }
}

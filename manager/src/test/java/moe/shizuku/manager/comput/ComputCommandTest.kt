package moe.shizuku.manager.comput

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class ComputCommandTest {
    @Test fun stripsOnlyDeviceShellPrefix() {
        val script = "printf '%s' 'adb shell id' | cat"
        assertEquals(script, shellCommand(ComputMode.ADB, "  adb\tshell $script"))
        assertEquals(script, shellCommand(ComputMode.ADB, script))
        assertEquals("adbd", shellCommand(ComputMode.ADB, "adbd"))
    }

    @Test fun rejectsHostCommandsInsteadOfExecutingTheirArguments() {
        for (script in listOf("adb", "adb shell", "adb push a b", "adb install x", "adb devices")) {
            assertThrows(IllegalArgumentException::class.java) { shellCommand(ComputMode.ADB, script) }
        }
    }

    @Test fun termuxReceivesOriginalScriptIncludingQuotesAndNewlines() {
        for (script in listOf("pkg update && pkg upgrade -y", "pkg install -y hello\nhello",
            "apt download hello", "adb shell id", "echo 'a,b'")) {
            assertEquals(script, shellCommand(ComputMode.TERMUX, script))
        }
    }

    @Test fun rejectsInvalidInputInBothModes() {
        for (mode in ComputMode.entries) {
            for (script in listOf("   ", "id\u0000pwd", "x".repeat(16385))) {
                assertThrows(IllegalArgumentException::class.java) { shellCommand(mode, script) }
            }
        }
    }

    @Test fun preservesFailuresAndExitCodes() {
        assertEquals("ok\nfailure\n[exit 42]", formatResult("ok\n", "failure\n", 42))
        assertEquals("[exit 0]", formatResult(null, null, 0))
    }

    @Test fun historyIsBoundedAndDeduplicated() {
        var state = ComputState()
        repeat(51) { state = state.start("echo $it").finish("ok") }
        state = state.start("echo 1")
        assertTrue(state.running)
        assertEquals(50, state.history.size)
        assertEquals("echo 1", state.history.first())
        assertFalse("echo 0" in state.history)
        assertEquals(1, state.history.count { it == "echo 1" })
    }

    @Test fun truncatesOldestOutputAndRetainsExitCode() {
        val state = ComputState().start("cat log").finish(formatResult("x".repeat(100000), "error", 1))
        assertFalse(state.running)
        assertEquals(OUTPUT_LIMIT, state.output.length)
        assertTrue(state.output.endsWith("error\n[exit 1]\n"))
    }
}

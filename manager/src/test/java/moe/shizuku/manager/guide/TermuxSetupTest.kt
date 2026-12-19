package moe.shizuku.manager.guide

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class TermuxSetupTest {
    @get:Rule val home = TemporaryFolder()

    @Test fun guideCommandCreatesAndUpdatesProperties() {
        assumeTrue(System.getProperty("os.name") == "Linux")
        val file = File(home.root, ".termux/termux.properties")
        fun runSetup() {
            val command = ProcessBuilder("bash", "-c", TERMUX_SETUP)
            command.environment()["HOME"] = home.root.absolutePath
            assertEquals(0, command.start().waitFor())
            assertTrue(file.readLines().contains("allow-external-apps=true"))
        }
        runSetup()
        file.writeText("# comment\n allow-external-apps = false\nkey=value")
        runSetup()
        val first = file.readText()
        assertEquals("# comment\nallow-external-apps=true\nkey=value", first)
        runSetup()
        assertEquals(first, file.readText())
    }
}

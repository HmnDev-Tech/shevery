package moe.shizuku.manager.module

import android.app.Application
import android.os.Process
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, application = Application::class)
class ModuleShellWorkspaceTest {
    @get:Rule val temp = TemporaryFolder()

    private fun install(): File = temp.newFolder("fixture").apply {
        resolve("module.prop").writeText("id=fixture\nversionCode=1\n")
        resolve("lib").mkdir()
        resolve("lib/core.sh").writeText("message() { echo ok; }\n")
        resolve("action.sh").writeText($$""". "$MODDIR/lib/core.sh" && message""")
    }

    @Test fun onlyShellUsesTheWorkspace() {
        val module = checkNotNull(AdbModuleManager.readModule(install()))
        assertEquals(module.directory, ModuleShellWorkspace.directory(module, 0))
        assertEquals(module.directory, ModuleShellWorkspace.directory(module, null))
        assertEquals(
            File("/data/local/tmp/shevery-modules-${Process.myUid()}/fixture/files"),
            ModuleShellWorkspace.directory(module, 2000)
        )
        assertThrows(IllegalArgumentException::class.java) {
            ModuleShellWorkspace.directory(module.copy(id = "../other"), 2000)
        }
    }

    @Test fun changesToHelpersInvalidateTheSnapshotEvenAtTheSameVersion() {
        val source = install()
        val before = ModuleSnapshot(source).digest
        source.resolve("logs").mkdir()
        source.resolve("logs/action-last.log").writeText("last run")
        source.resolve(".source.prop").writeText("manager only")
        assertEquals(before, ModuleSnapshot(source).digest)
        source.resolve("lib/core.sh").writeText("message() { echo changed; }\n")
        assertNotEquals(before, ModuleSnapshot(source).digest)
        source.resolve("lib/core.sh").delete()
        assertNotEquals(before, ModuleSnapshot(source).digest)
    }

    @Test fun linksOutsideTheInstallationAreRejected() {
        val source = install()
        val outside = temp.newFolder("other")
        outside.resolve("private").writeText("private")
        val link = source.resolve("lib/link").toPath()
        Files.createSymbolicLink(link, outside.toPath())
        assertThrows(IllegalArgumentException::class.java) { ModuleSnapshot(source) }
        Files.delete(link)
        Files.createSymbolicLink(link, outside.resolve("private").toPath())
        assertThrows(IllegalArgumentException::class.java) { ModuleSnapshot(source) }
    }

    @Test fun shellCanSourceNestedFilesAndRejectPartialUpdates() {
        // Exercise the actual scripts on Unix hosts with cpio. Only emulate Android's stat output.
        assumeTrue(File("/bin/sh").canExecute())
        assumeTrue(ProcessBuilder("sh", "-c", "command -v cpio && command -v sha256sum").start().waitFor() == 0)
        val source = install()
        val root = temp.root.resolve("shell")
        val runtime = root.resolve("fixture/files")
        val asset = "lib/space \$ '中.bin"
        val bytes = ByteArray(300_000) { it.toByte() }
        source.resolve(asset).writeBytes(bytes)
        source.resolve("logs").mkdir()
        source.resolve("logs/service-last.log").writeText("private")
        fun invoke(script: String, digest: String, input: ByteArray = byteArrayOf()): Int {
            val process = ProcessBuilder(
                "sh", "-c", "stat() { echo 2000:700; }\n$script", "sh", root.path, "fixture", digest
            ).redirectErrorStream(true).redirectOutput(temp.root.resolve("shell-output")).start()
            process.outputStream.use { it.write(input) }
            return process.waitFor()
        }
        fun ModuleSnapshot.archive() = ByteArrayOutputStream().also(::writeTo).toByteArray()
        val first = ModuleSnapshot(source)
        assertEquals(0, invoke(ModuleShellWorkspace.stageScript, first.digest, first.archive()))
        assertEquals(0, invoke(ModuleShellWorkspace.checkScript, first.digest))
        assertArrayEquals(bytes, runtime.resolve(asset).readBytes())
        assertFalse(runtime.resolve("logs/service-last.log").exists())
        assertTrue(runtime.resolve("action.sh").canExecute())
        val action = ProcessBuilder("sh", "action.sh").directory(runtime).apply {
            environment()["MODDIR"] = runtime.absolutePath
        }.start()
        assertEquals("ok", action.inputStream.bufferedReader().readText().trim())
        assertEquals(0, action.waitFor())

        source.resolve(asset).delete()
        val next = ModuleSnapshot(source)
        assertNotEquals(0, invoke(ModuleShellWorkspace.checkScript, next.digest))
        assertNotEquals(0, invoke(ModuleShellWorkspace.stageScript, next.digest, next.archive().copyOf(60)))
        assertEquals(0, invoke(ModuleShellWorkspace.checkScript, first.digest))
        assertEquals(0, invoke(ModuleShellWorkspace.stageScript, next.digest, next.archive()))
        assertFalse(runtime.resolve(asset).exists())
        val helper = runtime.resolve("lib/core.sh")
        Files.delete(helper.toPath())
        Files.createSymbolicLink(helper.toPath(), source.resolve("lib/core.sh").toPath())
        assertNotEquals(0, invoke(ModuleShellWorkspace.checkScript, next.digest))
        assertEquals(0, invoke(ModuleShellWorkspace.stageScript, next.digest, next.archive()))
        runtime.resolve("lib/core.sh").writeText("changed")
        assertNotEquals(0, invoke(ModuleShellWorkspace.checkScript, next.digest))
        assertNotEquals("changed", source.resolve("lib/core.sh").readText())
    }
}

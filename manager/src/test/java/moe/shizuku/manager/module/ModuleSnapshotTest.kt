package moe.shizuku.manager.module

import android.app.Application
import android.net.Uri
import android.webkit.WebView
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import moe.shizuku.server.IShizukuService
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, application = Application::class)
class ModuleSnapshotTest {
    @get:Rule val temp = TemporaryFolder()
    private val context get() = RuntimeEnvironment.getApplication()
    private val manager = AdbModuleManager

    private suspend fun install(vararg entries: Pair<String, String>, ax: Boolean = false): AdbModule {
        val zip = temp.newFile()
        ZipOutputStream(zip.outputStream()).use { out ->
            fun add(path: String, text: String) {
                out.putNextEntry(ZipEntry(path))
                out.write(text.toByteArray())
                out.closeEntry()
            }
            add("module.prop", "id=fixture\nversionCode=1\nusesShellBridge=true\n" + if (ax) "axeronPlugin=30000\n" else "")
            for ((path, text) in entries) add(path, text)
        }
        return manager.install(context, Uri.fromFile(zip))
    }

    @Test fun serviceKeepsItsHelpersAndLogAcrossReinstall() = withModuleShell(temp) { shell ->
        val first = install(
            "lib/core.sh" to "echo old",
            "service.sh" to $$"""
                set -e
                echo "$MODDIR" > "$GATE/prepared"
                mv "$GATE/prepared" "$GATE/ready"
                while [ ! -f "$GATE/resume" ]; do sleep 0.02; done
                . ./lib/core.sh
                . "$MODDIR/lib/core.sh"
            """.trimIndent()
        )
        val service = async(Dispatchers.IO) { manager.runService(first) }
        try {
            withTimeout(10_000) {
                while (!shell.resolve("ready").isFile) {
                    if (service.isCompleted) error("Service exited before refresh: ${service.await()}")
                    delay(10)
                }
            }
            val directory = File(shell.resolve("ready").readText().trim())
            assertTrue("fixture" in manager.runningServices.value)
            val second = install("lib/core.sh" to "echo new", "action.sh" to ". ./lib/core.sh")
            val action = manager.runAction(second)
            assertEquals(action.stderr, 0, action.exitCode)
            assertEquals("new", action.stdout.trim())
            assertTrue(directory.resolve("lib/core.sh").isFile)
            second.lastServiceLog.writeText("new log")
            shell.resolve("resume").createNewFile()
            val result = service.await()
            assertEquals(result.stderr, 0, result.exitCode)
            assertEquals("old\nold", result.stdout.trim())
            assertEquals("new log", second.lastServiceLog.readText())
            assertFalse(directory.exists())
        } finally {
            shell.resolve("resume").createNewFile()
        }
    }

    @Test fun staleSelectionRunsTheCurrentEntryAndUsesItsPathForArgvZero() = withModuleShell(temp) {
        val old = install("run.sh" to "echo old")
        val current = install(
            "common/action.sh" to $$"""
                [ "$0" = "$MODDIR/common/action.sh" ] && . "$(dirname "$0")/helper.sh"
            """.trimIndent(),
            "common/helper.sh" to "echo new"
        )
        val result = manager.runAction(old)
        assertEquals(result.stderr, 0, result.exitCode)
        assertEquals("new", result.stdout.trim())
        assertTrue(current.lastActionLog.readText().contains("script=action.sh"))
    }

    @Test fun webUiSeesDirectoryOnlyAndModeOnlyChangesAtTheSameVersion() = withModuleShell(temp) {
        val tool = "tool" to "echo ok"
        val page = "webui/index.html" to "fixture"
        val first = install(page, tool)
        val web = object : WebView(context) {
            override fun post(action: Runnable): Boolean {
                action.run()
                return true
            }
            override fun getUrl() = "https://${moduleWebHost(first.id)}/modules/fixture/index.html"
        }
        val bridge = ModuleJsBridge(first, web) { true }
        fun run(command: String, cwd: String = ".") {
            val reply = JSONObject(bridge.execWithOptions(command, JSONObject().put("cwd", cwd).toString()))
            assertTrue(reply.toString(), reply.getBoolean("ok"))
        }
        run("[ ! -e empty ] && [ ! -x tool ]")
        val next = install(page, tool, "empty/" to "")
        assertEquals(first.versionCode, next.versionCode)
        run($$"""[ "$PWD" = "$MODDIR/empty" ] && [ ! -x ../tool ]""", "empty")
        assertTrue(next.directory.resolve("tool").setExecutable(true, true))
        run("[ -x ../tool ]", "empty")
        assertTrue(next.directory.resolve("tool").setExecutable(false, false))
        run("[ ! -x ../tool ]", "empty")
    }

    @Test fun pluginKeepsPersistentStateAndRevokesStaleGeneration() = withModuleShell(temp) { shell ->
        val first = install(
            "customize.sh" to "test -f \$ZIPFILE && echo installed > count",
            "action.sh" to "cat count; echo changed > count",
            "uninstall.sh" to "touch \$GATE/uninstalled",
            "webroot/index.html" to "<html></html>",
            ax = true
        )
        val initial = manager.runAction(first)
        assertEquals(initial.stderr, 0, initial.exitCode)
        assertEquals("installed", initial.stdout.trim())
        val second = manager.runAction(first)
        assertEquals(second.stderr, 0, second.exitCode)
        assertEquals("changed", second.stdout.trim())
        val web = object : WebView(context) {
            override fun post(action: Runnable): Boolean {
                action.run()
                return true
            }
            override fun getUrl() = "https://${moduleWebHost(first.id)}/index.html"
        }
        val bridge = ModuleJsBridge(first, web) { true }
        val reply = JSONObject(bridge.exec("cat count"))
        assertTrue(reply.toString(), reply.getBoolean("ok"))
        assertEquals("changed", reply.getString("stdout").trim())
        val updated = install("action.sh" to "echo new", "uninstall.sh" to "touch \$GATE/uninstalled", ax = true)
        assertTrue(first.installationToken != updated.installationToken)
        assertTrue(runCatching { manager.runAction(first) }.isFailure)
        assertFalse(JSONObject(bridge.exec("cat count")).getBoolean("ok"))
        assertEquals("new", manager.runAction(updated).stdout.trim())
        manager.delete(updated)
        assertTrue(shell.resolve("uninstalled").isFile)
        assertFalse(shell.walk().any { it.isDirectory && it.name.startsWith("plugin-") })
    }

    @Test fun userUsesTheInstallationDirectly() = runBlocking {
        val module = install("action.sh" to "echo ok")
        val service = object : IShizukuService.Default() {
            override fun getUid() = android.os.Process.myUid()
        }
        val (workspace, id) = ModuleShellWorkspace.prepare(module, service) { it.id }
        workspace.use { assertEquals(module.directory, it.directory) }
        assertEquals(module.id, id)
    }

    @Test fun refusesToStageThroughALinkedWorkspaceRoot() = withModuleShell(temp) { shell ->
        val module = install("action.sh" to "echo should-not-run")
        val outside = temp.newFolder()
        val root = shell.resolve("shevery-modules-${android.os.Process.myUid()}")
        Files.createSymbolicLink(root.toPath(), outside.toPath())
        val error = runCatching { manager.runAction(module) }.exceptionOrNull()
        assertTrue(error is IllegalStateException)
        assertTrue(outside.listFiles()!!.isEmpty())
    }

    @Test fun linksOutsideTheInstallationAreRejected() {
        val module = temp.newFolder("module")
        val link = module.resolve("link").toPath()
        Files.createSymbolicLink(link, temp.newFolder().toPath())
        assertThrows(IllegalArgumentException::class.java) { ModuleSnapshot(module) }
        Files.delete(link)
        Files.createSymbolicLink(link, temp.newFile().toPath())
        assertThrows(IllegalArgumentException::class.java) { ModuleSnapshot(module) }
    }

    @Test fun refreshPreservesEmptyDirectoriesAndEffectiveModesWithoutChangingFileContents() {
        val module = temp.newFolder("module")
        module.resolve("module.prop").writeText("id=module\nversionCode=1")
        val tool = module.resolve("tool").apply { writeText("echo ok") }
        val first = snapshot(module)
        assertEquals(0x8180, first.getValue("files/tool").first)

        assertTrue(module.resolve("empty").mkdir())
        val withDirectory = snapshot(module)
        assertEquals(first + ("files/empty" to (0x41c0 to "")), withDirectory)

        assertTrue(tool.setExecutable(true, true))
        val executable = snapshot(module)
        assertEquals(withDirectory + ("files/tool" to (0x81c0 to "echo ok")), executable)
    }

    @Test fun managerLogsAndSourceMetadataStayPrivate() {
        val module = temp.newFolder("module")
        module.resolve("logs").mkdir()
        module.resolve("logs/action-last.log").writeText("private")
        module.resolve("logs/service-last.log").writeText("private")
        module.resolve(".source.prop").writeText("private")
        module.resolve("logs/helper.sh").writeText("echo ok")
        assertEquals(setOf("files", "files/logs", "files/logs/helper.sh"), snapshot(module).keys)
    }

    @Test fun alreadyStagedGenerationIsIndependentOfNextInstallation() {
        val module = temp.newFolder("module")
        val helper = module.resolve("helper.sh").apply { writeText("first") }
        module.resolve("module.prop").writeText("id=module")
        val first = snapshot(module)
        helper.writeText("second")
        module.resolve("empty").mkdir()
        val second = snapshot(module)
        assertEquals("first", first.getValue("files/helper.sh").second)
        assertEquals("second", second.getValue("files/helper.sh").second)
        assertFalse(first.containsKey("files/empty"))
        assertEquals(0x41c0, second.getValue("files/empty").first)
        assertTrue(second.getValue("files/helper.sh").first and 0x40 != 0)
    }

    private fun snapshot(module: File): Map<String, Pair<Int, String>> {
        val stream = ByteArrayOutputStream()
        ModuleSnapshot(module).writeTo(stream)
        val bytes = stream.toByteArray()
        fun number(offset: Int) = bytes.decodeToString(offset, offset + 8).toInt(16)
        fun aligned(value: Int) = (value + 3) and -4
        val records = mutableMapOf<String, Pair<Int, String>>()
        var offset = 0
        while (offset < bytes.size) {
            assertEquals("070701", bytes.decodeToString(offset, offset + 6))
            val mode = number(offset + 14)
            val size = number(offset + 54)
            val nameSize = number(offset + 94)
            val name = bytes.decodeToString(offset + 110, offset + 110 + nameSize - 1)
            val data = aligned(offset + 110 + nameSize)
            if (name == "TRAILER!!!") break
            records[name] = mode to bytes.decodeToString(data, data + size)
            offset = aligned(data + size)
        }
        return records
    }
}

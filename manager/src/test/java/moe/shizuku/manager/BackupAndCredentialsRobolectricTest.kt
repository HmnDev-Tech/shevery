package moe.shizuku.manager

import android.app.Application
import android.content.ComponentName
import android.content.SharedPreferences
import android.content.pm.PackageManager
import kotlinx.coroutines.runBlocking
import moe.shizuku.manager.module.AdbModuleManager
import moe.shizuku.manager.module.ModuleSettings
import moe.shizuku.manager.receiver.BootCompleteReceiver
import moe.shizuku.manager.utils.BackupRestoreUtil
import moe.shizuku.manager.utils.isAtOrBelow
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream
import java.io.RandomAccessFile
import java.lang.reflect.Proxy
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, application = Application::class)
class BackupAndCredentialsRobolectricTest {

    private val context get() = RuntimeEnvironment.getApplication()
    private lateinit var prefs: SharedPreferences

    @Before
    fun setUp() {
        shadowOf(context.packageManager).addReceiverIfNotPresent(ComponentName(context, BootCompleteReceiver::class.java))
        prefs = context.getSharedPreferences("test-settings", 0)
        ShizukuSettings.setPreferencesForTesting(prefs)
    }

    @After
    fun tearDown() {
        ShizukuSettings.setPreferencesForTesting(null)
    }

    @Test
    fun legacyGrantsAloneAreNotRestorable() = runBlocking {
        val legacy = archive("allowed_apps.json" to """["test.client"]""")
        try {
            BackupRestoreUtil.restore(context, legacy.inputStream())
            fail("Expected the archive to be rejected")
        } catch (e: IllegalArgumentException) {
            assertEquals("No Shevery settings or modules found.", e.message)
        }
    }

    @Test
    fun restoreDiscardsRetiredSettingsFromBothArchiveAndDevice() = runBlocking {
        prefs.edit()
            .putString("comput_api_key_local", "local-value")
            .putString("comput_ai_providers", "local-providers")
            .putBoolean(ShizukuSettings.RETIRED_FEATURE_DATA_REMOVED, true)
            .commit()
        val legacy = archive(
            "allowed_apps.json" to """["test.client"]""",
            "settings.json" to """
                {
                    "sample_setting":{"type":"Boolean","value":true},
                    "comput_api_key_local":{"type":"String","value":"archive-value"},
                    "comput_api_key_new":{"type":"String","value":"archive-only"},
                    "comput_ai_providers":{"type":"String","value":"archive-providers"},
                    "comput_macros":{"type":"Obsolete type","value":{}},
                    "legacy_console_data_removed":{"type":"Boolean","value":false}
                }
            """.trimIndent()
        )

        BackupRestoreUtil.restore(context, legacy.inputStream())

        assertTrue(prefs.getBoolean("sample_setting", false))
        assertFalse(prefs.contains("comput_api_key_local"))
        assertFalse(prefs.contains("comput_ai_providers"))
        assertFalse(prefs.contains("comput_api_key_new"))
        assertFalse(prefs.contains("comput_macros"))
        assertTrue(prefs.getBoolean(ShizukuSettings.RETIRED_FEATURE_DATA_REMOVED, false))
    }

    @Test
    fun backupExcludesGrantsAndRetiredPreferences() = runBlocking {
        prefs.edit()
            .putString("comput_api_key", "legacy-key")
            .putString("comput_api_key_local", "local-key")
            .putString("comput_ai_providers", "local-providers")
            .putBoolean("comput_recommand", true)
            .putString("comput_macros", "{}")
            .putBoolean(ShizukuSettings.RETIRED_FEATURE_DATA_REMOVED, true)
            .putBoolean("sample_setting", true)
            .commit()
        val output = ByteArrayOutputStream()
        BackupRestoreUtil.backup(context, output)
        ZipInputStream(output.toByteArray().inputStream()).use { zip ->
            assertEquals("settings.json", zip.nextEntry.name)
            val settings = JSONObject(zip.readBytes().decodeToString())
            assertEquals(setOf("sample_setting"), settings.keys().asSequence().toSet())
            assertFalse(generateSequence { zip.nextEntry }.any { it.name == "allowed_apps.json" })
        }
    }

    @Test
    fun backupRoundTripsAtEntryLimitButRejectsOneMoreEntryBeforePublishing() = runBlocking {
        val dir = AdbModuleManager.modulesRoot(context).resolve("sample").apply { mkdirs() }
        dir.resolve("module.prop").writeText("id=sample")
        val emptyDir = dir.resolve("empty").apply { mkdir() }
        // settings.json + module directory + module.prop + empty directory + 4092 files.
        repeat(4092) { dir.resolve("file-$it").createNewFile() }
        prefs.edit().putString("sample_setting", "original").commit()

        val output = ByteArrayOutputStream()
        BackupRestoreUtil.backup(context, output)
        assertTrue(dir.deleteRecursively())
        prefs.edit().putString("sample_setting", "changed").commit()
        BackupRestoreUtil.restore(context, output.toByteArray().inputStream())

        assertEquals("original", prefs.getString("sample_setting", null))
        assertTrue(emptyDir.isDirectory)
        assertEquals("id=sample", dir.resolve("module.prop").readText())
        assertTrue(dir.resolve("file-4091").isFile)

        dir.resolve("one-more").createNewFile()
        assertBackupRejectedWithoutPublishing()
    }

    @Test
    fun backupRejectsOversizedSettingsBeforePublishing() = runBlocking {
        prefs.edit().putString("huge_setting", "a".repeat(2 * 1024 * 1024)).commit()
        assertBackupRejectedWithoutPublishing()
    }

    @Test
    fun backupRejectsModulesOverAggregateLimitBeforePublishing() = runBlocking {
        val root = AdbModuleManager.modulesRoot(context)
        repeat(5) { index ->
            val id = "sample-$index"
            val dir = root.resolve(id).apply { mkdirs() }
            dir.resolve("module.prop").writeText("id=$id")
            RandomAccessFile(dir.resolve("large"), "rw").use { it.setLength(27L * 1024 * 1024) }
        }
        assertBackupRejectedWithoutPublishing()
    }

    @Test
    fun restoreReconcilesBootReceiverWithEitherAutostartModeAndWithBothOff() = runBlocking {
        val receiver = ComponentName(context, BootCompleteReceiver::class.java)
        val packageManager = context.packageManager
        val enabled = PackageManager.COMPONENT_ENABLED_STATE_ENABLED
        val disabled = PackageManager.COMPONENT_ENABLED_STATE_DISABLED
        packageManager.setComponentEnabledSetting(receiver, disabled, PackageManager.DONT_KILL_APP)

        suspend fun restoreBootFlags(root: Boolean, adb: Boolean) {
            val json = """
                {
                    "${ShizukuSettings.KEEP_START_ON_BOOT}":{"type":"Boolean","value":$root},
                    "${ShizukuSettings.START_ON_BOOT_ADB}":{"type":"Boolean","value":$adb}
                }
            """.trimIndent()
            BackupRestoreUtil.restore(context, archive("settings.json" to json).inputStream())
        }

        restoreBootFlags(root = false, adb = true)
        assertEquals(enabled, packageManager.getComponentEnabledSetting(receiver))
        restoreBootFlags(root = true, adb = false)
        assertEquals(enabled, packageManager.getComponentEnabledSetting(receiver))
        restoreBootFlags(root = false, adb = false)
        assertEquals(disabled, packageManager.getComponentEnabledSetting(receiver))
    }

    @Test
    fun fileContainmentUsesCanonicalComponentsWithoutConfusingSiblingPrefixes() {
        val root = Files.createTempDirectory(context.cacheDir.toPath(), "containment-").toFile()
        try {
            val inside = root.resolve("module").apply { mkdir() }
            val sibling = root.resolve("module-other").apply { mkdir() }
            val link = inside.resolve("nested")
            Files.createSymbolicLink(link.toPath(), sibling.toPath())

            assertTrue(inside.isAtOrBelow(inside))
            assertTrue(inside.resolve("new/index.html").isAtOrBelow(inside))
            assertFalse(sibling.resolve("index.html").isAtOrBelow(inside))
            assertFalse(inside.resolve("../module-other/index.html").isAtOrBelow(inside))
            assertFalse(link.resolve("index.html").isAtOrBelow(inside))
        } finally {
            root.deleteRecursively()
        }
    }

    private suspend fun assertBackupRejectedWithoutPublishing() {
        val output = ByteArrayOutputStream()
        try {
            BackupRestoreUtil.backup(context, output)
            fail("Expected backup export to reject an archive that would fail restore")
        } catch (_: IllegalArgumentException) {
            assertEquals(0, output.size())
        }
    }

    @Test
    fun cleanupIsIdempotentAndKeepsOtherSettings() {
        val retired = listOf(
            "comput_api_key", "comput_api_key_custom", "comput_ai_models_local",
            "comput_ai_providers", "comput_gemini_model", "comput_macros"
        )
        val editor = prefs.edit().putBoolean("module_enabled", true)
        retired.forEach { editor.putString(it, "old value") }
        editor.commit()

        assertTrue(ShizukuSettings.removeRetiredSettings(prefs))
        assertTrue(ShizukuSettings.removeRetiredSettings(prefs))

        assertEquals(setOf("module_enabled"), prefs.all.keys)
        assertTrue(prefs.getBoolean("module_enabled", false))
    }

    @Test
    fun cleanupRemovesLocalOAuthSessionEvenIfKeystoreIsUnavailable() {
        context.getSharedPreferences("chatgpt_oauth", 0)
            .edit().putString("chatgpt_plan_session", "old session").commit()

        ShizukuSettings.removeRetiredFeatureData(context)

        assertTrue(context.getSharedPreferences("chatgpt_oauth", 0).all.isEmpty())
    }

    @Test
    fun failedSettingsCommitRestoresPreviousModulesAndPreferences() = runBlocking {
        val root = AdbModuleManager.modulesRoot(context)
        val previous = root.resolve("previous").apply { mkdirs() }
        previous.resolve("module.prop").writeText("id=previous")
        prefs.edit().putString("sample_setting", "previous")
            .putStringSet(ModuleSettings.KEY_TRUSTED_MODULES, setOf("previous")).commit()

        var failNextCommit = true
        fun failingEditor(real: SharedPreferences.Editor): SharedPreferences.Editor =
            Proxy.newProxyInstance(
                SharedPreferences.Editor::class.java.classLoader,
                arrayOf(SharedPreferences.Editor::class.java)
            ) { proxy, method, args ->
                val value = method.invoke(real, *(args ?: emptyArray()))
                when {
                    method.name == "commit" && failNextCommit -> {
                        failNextCommit = false
                        false // Android can update its in-memory map even when persistence fails.
                    }
                    value === real -> proxy
                    else -> value
                }
            } as SharedPreferences.Editor
        val failingPrefs = object : SharedPreferences by prefs {
            override fun edit() = failingEditor(prefs.edit())
        }
        ShizukuSettings.setPreferencesForTesting(failingPrefs)
        val incoming = archive(
            "modules/incoming/module.prop" to "id=incoming",
            "settings.json" to """{"sample_setting":{"type":"String","value":"incoming"}}"""
        )

        try {
            BackupRestoreUtil.restore(context, incoming.inputStream())
            fail("Expected settings persistence failure")
        } catch (e: IllegalStateException) {
            assertEquals("Unable to save restored settings.", e.message)
        }

        assertTrue(previous.resolve("module.prop").isFile)
        assertFalse(root.resolve("incoming").exists())
        assertEquals("previous", prefs.getString("sample_setting", null))
        assertEquals(setOf("previous"), prefs.getStringSet(ModuleSettings.KEY_TRUSTED_MODULES, null))
    }

    private fun archive(vararg entries: Pair<String, String>): ByteArray {
        val output = ByteArrayOutputStream()
        ZipOutputStream(output).use { zip ->
            for ((name, content) in entries) {
                zip.putNextEntry(ZipEntry(name))
                zip.write(content.toByteArray())
                zip.closeEntry()
            }
        }
        return output.toByteArray()
    }
}

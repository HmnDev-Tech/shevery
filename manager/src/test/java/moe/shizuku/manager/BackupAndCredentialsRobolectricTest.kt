package moe.shizuku.manager

import android.app.Application
import android.content.SharedPreferences
import kotlinx.coroutines.runBlocking
import moe.shizuku.manager.commandium.AiProviderRepository
import moe.shizuku.manager.utils.BackupRestoreUtil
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
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream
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
    fun restoresSettingsFromOldArchiveButKeepsLocalCredentialsAndProviderRoutes() = runBlocking {
        prefs.edit()
            .putString("comput_api_key_local", "local-value")
            .putString("comput_ai_providers", "local-providers")
            .commit()
        val legacy = archive(
            "allowed_apps.json" to """["test.client"]""",
            "settings.json" to """
                {
                    "sample_setting":{"type":"Boolean","value":true},
                    "comput_api_key_local":{"type":"String","value":"archive-value"},
                    "comput_api_key_new":{"type":"String","value":"archive-only"},
                    "comput_ai_providers":{"type":"String","value":"archive-providers"}
                }
            """.trimIndent()
        )

        BackupRestoreUtil.restore(context, legacy.inputStream())

        assertTrue(prefs.getBoolean("sample_setting", false))
        assertEquals("local-value", prefs.getString("comput_api_key_local", null))
        assertEquals("local-providers", prefs.getString("comput_ai_providers", null))
        assertFalse(prefs.contains("comput_api_key_new"))
    }

    @Test
    fun backupExcludesGrantsAndAiPreferences() = runBlocking {
        prefs.edit()
            .putString("comput_api_key", "legacy-key")
            .putString("comput_api_key_local", "local-key")
            .putString("comput_ai_providers", "local-providers")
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
    fun keystoreFailureDoesNotReplaceExistingKeyOrUseLegacyPlaintext() {
        // A plain Robolectric application has no AndroidKeyStore provider.
        prefs.edit()
            .putString("comput_api_key_local", "existing")
            .putString("comput_api_key_legacy", "old-plaintext")
            .commit()

        assertFalse(AiProviderRepository.setKey("local", "replacement"))
        assertFalse(AiProviderRepository.setKey("new", "new-key"))
        assertEquals("existing", prefs.getString("comput_api_key_local", null))
        assertFalse(prefs.contains("comput_api_key_new"))
        assertEquals("", AiProviderRepository.getKey("legacy"))
        assertFalse(prefs.contains("comput_api_key_legacy"))
    }

    @Test
    fun legacyProviderMigrationDoesNotCopyPlaintextWhenEncryptionFails() {
        prefs.edit().putString("comput_api_key", "old-plaintext").commit()

        val provider = AiProviderRepository.getProviders().single()

        assertFalse(prefs.contains("comput_api_key"))
        assertFalse(prefs.contains("comput_api_key_${provider.id}"))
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

package moe.shizuku.manager.comput

import android.app.Application
import android.content.ContextWrapper
import android.content.Intent
import kotlinx.coroutines.runBlocking
import moe.shizuku.manager.ShizukuSettings
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, application = Application::class)
class ComputBackendTest {
    private val app get() = RuntimeEnvironment.getApplication()

    @Test fun termuxUsesExplicitServiceAndOneScriptArgument() {
        val script = "pkg update && pkg install -y hello"
        val context = object : ContextWrapper(app) {
            override fun startService(service: Intent): android.content.ComponentName? {
                assertEquals("com.termux.app.RunCommandService", service.component?.className)
                assertEquals("com.termux", service.component?.packageName)
                assertEquals("com.termux.RUN_COMMAND", service.action)
                assertTrue(service.getBooleanExtra("com.termux.RUN_COMMAND_BACKGROUND", false))
                assertTrue(service.hasExtra("com.termux.RUN_COMMAND_PENDING_INTENT"))
                assertArrayEquals(arrayOf("-lc", script), service.getStringArrayExtra("com.termux.RUN_COMMAND_ARGUMENTS"))
                return null
            }
        }
        val error = assertThrows(IllegalStateException::class.java) {
            runBlocking { runTermux(context, script) }
        }
        assertEquals("Install and initialize Termux first.", error.message)
    }

    @Test fun preservesLegacyMacrosWithoutImportingCredentialsOrRunningAnything() {
        val prefs = app.getSharedPreferences("legacy", 0)
        prefs.edit().putString("comput_macros", """{"info":["id","pwd"]}""")
            .putString("comput_api_key", "retired").commit()
        ShizukuSettings.setPreferencesForTesting(prefs)
        try {
            ShizukuSettings.removeRetiredFeatureData(app)
            val model = ComputViewModel(app)
            assertEquals(mapOf("info" to "id\npwd"), model.state.value.macros)
            assertTrue(model.state.value.history.isEmpty())
            assertTrue(app.getSharedPreferences("comput", 0).all.keys == setOf("ADB"))
            model.select(ComputMode.TERMUX)
            assertTrue(model.state.value.macros.isEmpty())
            model.saveMacro("info", "pkg list-installed")
            model.select(ComputMode.ADB)
            model.deleteMacro("info")
            val restored = ComputViewModel(app)
            assertTrue(restored.state.value.macros.isEmpty())
            restored.select(ComputMode.TERMUX)
            assertEquals("pkg list-installed", restored.state.value.macros["info"])
        } finally {
            ShizukuSettings.setPreferencesForTesting(null)
        }
    }
}

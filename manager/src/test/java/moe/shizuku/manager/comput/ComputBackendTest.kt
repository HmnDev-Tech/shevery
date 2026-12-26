package moe.shizuku.manager.comput

import android.app.Application
import moe.shizuku.manager.ShizukuSettings
import org.junit.Assert.assertEquals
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
            model.saveMacro("battery", "dumpsys battery")
            model.deleteMacro("info")
            val restored = ComputViewModel(app)
            assertEquals(mapOf("battery" to "dumpsys battery"), restored.state.value.macros)
        } finally {
            ShizukuSettings.setPreferencesForTesting(null)
        }
    }
}

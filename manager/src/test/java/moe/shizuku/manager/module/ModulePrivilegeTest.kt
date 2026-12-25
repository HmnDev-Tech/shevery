package moe.shizuku.manager.module

import android.app.Application
import moe.shizuku.manager.ShizukuSettings
import org.junit.After
import org.junit.Before
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertFalse
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, application = Application::class)
class ModulePrivilegeTest {
    @Before fun prepare() {
        ShizukuSettings.setPreferencesForTesting(
            RuntimeEnvironment.getApplication().getSharedPreferences("privilege-test", 0)
        )
    }

    @After fun reset() {
        ShizukuSettings.setPreferencesForTesting(null)
    }

    @Test fun shellAndRootDoNotSilentlySubstituteForEachOther() {
        ModulePrivilege.ADB.requireUid(2000, 10123)
        ModulePrivilege.ROOT.requireUid(0, 10123)
        ModulePrivilege.USER.requireUid(10123, 10123)
        assertThrows(IllegalStateException::class.java) { ModulePrivilege.ADB.requireUid(0, 10123) }
        assertThrows(IllegalStateException::class.java) { ModulePrivilege.ROOT.requireUid(2000, 10123) }
        assertThrows(IllegalStateException::class.java) { ModulePrivilege.USER.requireUid(0, 10123) }
    }

    @Test fun grantsArePerModuleAndDefaultToShell() {
        assertEquals(ModulePrivilege.ADB, ModuleSettings.getModulePrivilege("plugin1"))
        ModuleSettings.setModulePrivilege("plugin1", ModulePrivilege.ROOT)
        ModuleSettings.setModulePrivilege("plugin2", ModulePrivilege.USER)
        assertEquals(ModulePrivilege.ROOT, ModuleSettings.getModulePrivilege("plugin1"))
        assertEquals(ModulePrivilege.USER, ModuleSettings.getModulePrivilege("plugin2"))
        ModuleSettings.setModulePrivilege("plugin1", ModulePrivilege.ADB)
        assertEquals(ModulePrivilege.ADB, ModuleSettings.getModulePrivilege("plugin1"))
        assertEquals(ModulePrivilege.USER, ModuleSettings.getModulePrivilege("plugin2"))
    }

    @Test fun rootAndUserNeverUseTheAdbShimPath() {
        val path = AdbModuleManager.moduleExecutionPath(File("/module"), false)
        assertFalse(path.contains("/data/local/tmp"))
    }

    @Test fun metadataRequiresSupportedNumericVersion() {
        AdbModuleManager.validateAxeronMetadata(mapOf("id" to "legacy"))
        AdbModuleManager.validateAxeronMetadata(mapOf("versionCode" to "1", "axeronPlugin" to "30000"))
        for (version in listOf("-1", "0", "1.0.0", "30001", "garbage")) {
            assertThrows(IllegalArgumentException::class.java) {
                AdbModuleManager.validateAxeronMetadata(mapOf("versionCode" to "1", "axeronPlugin" to version))
            }
        }
        assertThrows(IllegalArgumentException::class.java) {
            AdbModuleManager.validateAxeronMetadata(mapOf("versionCode" to "invalid", "axeronPlugin" to "30000"))
        }
    }
}

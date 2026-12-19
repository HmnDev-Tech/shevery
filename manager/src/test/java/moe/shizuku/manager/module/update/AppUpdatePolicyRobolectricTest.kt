package moe.shizuku.manager.module.update

import android.app.Application
import android.content.SharedPreferences
import moe.shizuku.manager.ShizukuSettings
import moe.shizuku.manager.module.ModuleSettings
import moe.shizuku.manager.module.ModuleSettings.AppUpdateChannel
import moe.shizuku.manager.module.ModuleSettings.UpdateFrequency
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, application = Application::class)
class AppUpdatePolicyRobolectricTest {
    private lateinit var prefs: SharedPreferences

    @Before
    fun setUp() {
        prefs = RuntimeEnvironment.getApplication().getSharedPreferences("app-update-policy-test", 0)
        prefs.edit().clear().commit()
        ShizukuSettings.setPreferencesForTesting(prefs)
    }

    @After
    fun tearDown() {
        ShizukuSettings.setPreferencesForTesting(null)
    }

    @Test
    fun disabledAndManualHaveNoPeriodicRequest() {
        UpdateFrequency.entries.forEach { assertNull(appUpdateIntervalDays(false, it)) }
        assertNull(appUpdateIntervalDays(true, UpdateFrequency.MANUAL))
        assertEquals(1L, requireNotNull(appUpdateIntervalDays(true, UpdateFrequency.DAILY)))
        assertEquals(7L, requireNotNull(appUpdateIntervalDays(true, UpdateFrequency.WEEKLY)))
    }

    @Test
    fun switchingToStableDropsSavedBetaAndRejectsLateResultsFromBeta() {
        ModuleSettings.setAppUpdateChannel(AppUpdateChannel.BETA_PRE_RELEASE)
        assertTrue(ModuleSettings.recordAppUpdateCheck(AppUpdateChannel.BETA_PRE_RELEASE, beta, checkedAt = 100))
        val pending = requireNotNull(ModuleSettings.getPendingUpdate())
        assertTrue(pending.isPreRelease)
        assertTrue(pending.toDialogResult().isPreRelease)
        assertEquals(beta.htmlUrl, pending.toDialogResult().htmlUrl)
        assertEquals(100L, ModuleSettings.getAppLastCheckTime())

        ModuleSettings.setAppUpdateChannel(AppUpdateChannel.STABLE)
        assertNull(ModuleSettings.getPendingUpdate())
        assertEquals(0L, ModuleSettings.getAppLastCheckTime())
        assertFalse(ModuleSettings.recordAppUpdateCheck(AppUpdateChannel.BETA_PRE_RELEASE, beta, checkedAt = 200))
        assertNull(ModuleSettings.getPendingUpdate())
        assertEquals(0L, ModuleSettings.getAppLastCheckTime())
    }

    @Test
    fun failedCheckDoesNotExpireOfferButSuccessfulNoUpdateDoes() {
        val stable = beta.copy(isPreRelease = false)
        ModuleSettings.recordAppUpdateCheck(AppUpdateChannel.STABLE, stable, checkedAt = 100)
        ModuleSettings.recordAppUpdateCheck(
            AppUpdateChannel.STABLE,
            stable.copy(hasUpdate = false, error = "Temporary network error", retryable = true),
            checkedAt = 200
        )
        assertNotNull(ModuleSettings.getPendingUpdate())
        assertEquals(100L, ModuleSettings.getAppLastCheckTime())
        ModuleSettings.recordAppUpdateCheck(AppUpdateChannel.STABLE, stable.copy(hasUpdate = false), checkedAt = 300)
        assertNull(ModuleSettings.getPendingUpdate())
        assertEquals(300L, ModuleSettings.getAppLastCheckTime())
    }

    @Test
    fun legacyOfferWithUnknownChannelIsNotShown() {
        prefs.edit()
            .putString("app_pending_update_version", "15.0.r9999")
            .putString("app_pending_update_url", "https://example.com/update.apk")
            .commit()
        assertNull(ModuleSettings.getPendingUpdate())
    }

    @Test
    fun stableNeverSelectsBetaAndBothChannelsIgnoreDrafts() {
        val releases = listOf(
            GitHubRelease(tagName = "15.0.r9999", prerelease = true, publishedAt = "2026-12-17T10:00:00Z"),
            GitHubRelease(tagName = "15.0.r9998", draft = true, publishedAt = "2026-12-18T10:00:00Z")
        )
        assertNull(latestReleaseForChannel(releases, AppUpdateChannel.STABLE))
        assertEquals(releases.first(), latestReleaseForChannel(releases, AppUpdateChannel.BETA_PRE_RELEASE))
        val stable = GitHubRelease(tagName = "15.0.r9997", publishedAt = "2026-12-16T10:00:00Z")
        assertEquals(stable, latestReleaseForChannel(releases + stable, AppUpdateChannel.STABLE))
    }

    private val beta = SheveryAppUpdateResult(
        hasUpdate = true,
        currentVersion = "15.0.r9000",
        latestVersion = "15.0.r9999",
        releaseTitle = "Beta",
        releaseNotes = null,
        downloadUrl = "https://example.com/update.apk",
        htmlUrl = "https://example.com/release",
        isPreRelease = true,
        publishedAt = null
    )
}

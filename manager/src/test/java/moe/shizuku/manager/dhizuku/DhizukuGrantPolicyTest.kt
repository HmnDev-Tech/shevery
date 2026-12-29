package moe.shizuku.manager.dhizuku

import android.app.Application
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, application = Application::class)
class DhizukuGrantPolicyTest {
    @Test fun onlyUnambiguousLegacyFullGrantSurvives() {
        val all = setOf("one", "two")
        assertTrue(DhizukuAuthManager.legacyGrantIsFull(all, all))
        assertFalse(DhizukuAuthManager.legacyGrantIsFull(setOf("one"), all))
        assertFalse(DhizukuAuthManager.legacyGrantIsFull(emptySet(), all))
        assertFalse(DhizukuAuthManager.legacyGrantIsFull(emptySet(), emptySet()))
    }

    @Test fun pausePersistsAndCanBeResumedWithoutOwner() {
        val context = RuntimeEnvironment.getApplication()
        DhizukuAuthManager.clearAll(context)
        assertFalse(DhizukuAuthManager.isPaused(context))
        DhizukuAuthManager.setPaused(context, true)
        assertTrue(DhizukuAuthManager.isPaused(context))
        assertFalse(DhizukuAuthManager.isAvailable(context))
        DhizukuAuthManager.setPaused(context, false)
        assertFalse(DhizukuAuthManager.isPaused(context))
        assertFalse(DhizukuAuthManager.isAvailable(context))
        DhizukuAuthManager.clearAll(context)
    }
}

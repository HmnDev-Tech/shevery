package moe.shizuku.manager.legacy

import android.app.Application
import android.content.Intent
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, application = Application::class)
class ShellRequestHandlerActivityTest {
    @Test
    fun finishesEvenWhenRequestDoesNotContainBinder() {
        val request = Intent("rikka.shizuku.intent.action.REQUEST_BINDER")
        val controller = Robolectric.buildActivity(ShellRequestHandlerActivity::class.java, request).create()
        try {
            assertTrue(controller.get().isFinishing)
        } finally {
            controller.destroy()
        }
    }
}

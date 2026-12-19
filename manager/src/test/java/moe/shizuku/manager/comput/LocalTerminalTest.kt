package moe.shizuku.manager.comput

import android.app.Application
import android.content.Intent
import com.termux.terminal.TerminalSession
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, application = Application::class)
class LocalTerminalTest {
    @Test fun confirmationKeysAreSeparatePtyInputs() {
        assertEquals(listOf("Y", "N", "Enter"), TerminalQuickKey.entries.map { it.label })
        assertEquals(listOf("Y", "N", "\r"), TerminalQuickKey.entries.map { it.sequence })
    }

    @Test fun sessionStartsWithoutAViewAndIsOnlyStoppedExplicitly() {
        var idle = 0
        val model = LocalTerminalModel({ idle++ }, {})
        val session = mockk<TerminalSession>(relaxed = true)
        every { session.pid } returns 42

        model.preparing()
        model.attach(session)
        verify(exactly = 1) { session.updateSize(80, 24, 8, 16) }
        assertSame(session, model.session)
        model.display.clear()
        verify(exactly = 0) { session.finishIfRunning() }
        assertEquals(0, idle)

        model.close()
        verify(exactly = 1) { session.finishIfRunning() }
        assertTrue(model.stopped)
        assertNull(model.session)
        model.onSessionFinished(session)
        assertEquals(0, idle)
    }

    @Test fun exitReleasesSessionOwnershipAndIgnoresObsoleteCallbacks() {
        var idle = 0
        val model = LocalTerminalModel({ idle++ }, {})
        val session = mockk<TerminalSession>(relaxed = true)
        val obsolete = mockk<TerminalSession>(relaxed = true)
        model.preparing()
        model.attach(session)
        model.onSessionFinished(obsolete)
        assertFalse(model.exited)
        model.onSessionFinished(session)
        assertTrue(model.exited)
        assertEquals(1, idle)
    }

    @Test fun stopActionDoesNotCreateAShellOrRequestARestart() {
        val controller = Robolectric.buildService(LocalTerminalService::class.java).create()
        val service = controller.get()
        val model = (service.onBind(null) as LocalTerminalService.SessionBinder).model
        try {
            assertEquals(android.app.Service.START_NOT_STICKY,
                service.onStartCommand(Intent().setAction(LocalTerminalService.ACTION_STOP), 0, 1))
            assertTrue(model.stopped)
            assertNull(model.session)
        } finally {
            controller.destroy()
        }
    }
}

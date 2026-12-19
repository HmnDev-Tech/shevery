package moe.shizuku.manager.starter

import java.net.ConnectException
import java.util.concurrent.TimeoutException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class StarterLaunchTest {
    @Test
    fun nonZeroRootExitFailsWithoutWaitingForBinder() = runTest {
        val starter = StarterLaunch { 1_000L }
        starter.run(
            operation = {
                starter.waitForRootLaunch(
                    runCommand = { 7 },
                    awaitBinder = { error("A failed command must not wait for Binder") },
                )
            },
            onStarted = { error("failed command marked successful") },
            onFailed = {},
        )

        val state = starter.state.value
        assertEquals(StarterLaunch.Phase.FAILED, state.phase)
        assertEquals("Root starter exited with code 7.", state.error?.message)
        assertNull(state.closeAtMillis)
    }

    @Test
    fun rootBinderTimeoutFailsAndLaterLogDoesNotResetFailure() = runTest {
        val starter = StarterLaunch { 1_000L }
        starter.run(
            operation = {
                starter.waitForRootLaunch(runCommand = { 0 }, awaitBinder = { false })
            },
            onStarted = { error("Binder timeout marked successful") },
            onFailed = {},
        )
        starter.appendLine("late command output")
        val state = starter.state.value
        assertEquals(StarterLaunch.Phase.FAILED, state.phase)
        assertTrue(state.error is TimeoutException)
        assertTrue(state.output.contains("Waiting for service..."))
        assertTrue(state.output.contains("late command output"))
        assertNull(state.closeAtMillis)
    }

    @Test
    fun newUiObserverDoesNotCancelOrRepeatPendingBinderWait() = runTest {
        val binder = CompletableDeferred<Boolean>()
        val starter = StarterLaunch { 1_000L }
        var waitCalls = 0
        var successCalls = 0
        val launchJob = launch {
            starter.run(
                operation = {
                    starter.waitForRootLaunch(runCommand = { 0 }, awaitBinder = {
                        waitCalls++
                        binder.await()
                    })
                },
                onStarted = { successCalls++ },
                onFailed = { throw it },
            )
        }
        val originalObserver = launch { starter.state.first { it.phase == StarterLaunch.Phase.STARTED } }
        runCurrent()
        originalObserver.cancelAndJoin()
        val recreatedObserver = launch {
            val state = starter.state.first { it.phase == StarterLaunch.Phase.STARTED }
            assertEquals(4_000L, state.closeAtMillis)
        }
        assertEquals(StarterLaunch.Phase.STARTING, starter.state.value.phase)
        binder.complete(true)
        recreatedObserver.join()
        launchJob.join()

        assertEquals(1, waitCalls)
        assertEquals(1, successCalls)
        assertEquals(StarterLaunch.Phase.STARTED, starter.state.value.phase)
    }

    @Test
    fun adbSuccessDoesNotDependOnStarterLogText() = runTest {
        val starter = StarterLaunch { 1_000L }
        var started = false
        starter.run(
            operation = { starter.appendLine("Transport recovered without a starter marker") },
            onStarted = { started = true },
            onFailed = { throw it },
        )
        assertTrue(started)
        assertEquals(StarterLaunch.Phase.STARTED, starter.state.value.phase)
    }

    @Test
    fun adbFailurePreservesExceptionForExistingDialog() = runTest {
        val starter = StarterLaunch { 1_000L }
        val failure = ConnectException("offline")
        starter.run(
            operation = { throw failure },
            onStarted = { error("Disconnected ADB marked successful") },
            onFailed = { assertSame(failure, it) },
        )
        assertSame(failure, starter.state.value.error)
        assertEquals(StarterLaunch.Phase.FAILED, starter.state.value.phase)
    }

    @Test
    fun closingViewModelDoesNotRecordCancellationAsFailure() = runTest {
        val starter = StarterLaunch { 1_000L }
        var failureReported = false
        val launchJob = launch {
            starter.run(
                operation = { CompletableDeferred<Unit>().await() },
                onStarted = { error("Cancelled launch marked successful") },
                onFailed = { failureReported = true },
            )
        }
        runCurrent()
        launchJob.cancelAndJoin()
        assertFalse(failureReported)
        assertNull(starter.state.value.error)
    }
}

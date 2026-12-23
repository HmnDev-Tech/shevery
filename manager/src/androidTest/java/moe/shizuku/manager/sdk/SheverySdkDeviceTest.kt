package moe.shizuku.manager.sdk

import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import com.hamondev.shevery.api.SheveryApiConstants
import com.hamondev.shevery.api.SheveryPrivilege
import com.hamondev.shevery.api.SheverySystemProperties
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import rikka.shizuku.Shizuku

/**
 * Isolated emulator only. Starts the actual daemon with adb shell privileges.
 * Timing results compare equivalent operations on this daemon.
 */
@RunWith(AndroidJUnit4::class)
@SdkSuppress(minSdkVersion = 34)
class SheverySdkDeviceTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext

    private fun startServer() {
        val info = context.applicationInfo
        // UiAutomation accepts a command string, not a shell script. The Android
        // installation paths have no whitespace; shell-style quotes become literal argv.
        val command = "timeout 30 ${info.nativeLibraryDir}/libshizuku.so --apk=${info.sourceDir}"
        val descriptors = instrumentation.uiAutomation.executeShellCommandRwe(command)
        descriptors[1].close()
        val readers = java.util.concurrent.Executors.newFixedThreadPool(2)
        try {
            val stdout = readers.submit<String> {
                ParcelFileDescriptor.AutoCloseInputStream(descriptors[0]).bufferedReader().use { it.readText() }
            }
            val stderr = readers.submit<String> {
                ParcelFileDescriptor.AutoCloseInputStream(descriptors[2]).bufferedReader().use { it.readText() }
            }
            val output = stdout.get(40, java.util.concurrent.TimeUnit.SECONDS)
            val errors = stderr.get(40, java.util.concurrent.TimeUnit.SECONDS)
            Log.i("SheverySdk", "Starter stdout: $output; stderr: $errors")
            assertTrue("Starter failed: $output $errors", output.contains("info: shizuku_starter exit with 0"))
        } finally {
            descriptors.forEach { runCatching { it.close() } }
            readers.shutdownNow()
        }
    }

    private fun stopServer() {
        try {
            SheveryPrivilege.exit()
        } catch (e: RuntimeException) {
            // The daemon may exit before returning the synchronous AIDL reply.
            if (e.cause !is android.os.DeadObjectException) throw e
        }
    }

    private fun awaitReady() {
        val deadline = SystemClock.elapsedRealtime() + 60_000
        while (SystemClock.elapsedRealtime() < deadline) {
            if (SheveryPrivilege.snapshot().isReady && SheveryPrivilege.pingBinder()) return
            SheveryPrivilege.connectAsync(context)
            Thread.sleep(100)
        }
        fail("Server did not complete handshake")
    }

    private fun samples(label: String, operation: () -> Unit) {
        repeat(10) { operation() }
        val values = LongArray(100) {
            val start = SystemClock.elapsedRealtimeNanos()
            operation()
            SystemClock.elapsedRealtimeNanos() - start
        }.sorted()
        Log.i("SheverySdk", "$label p50=${values[49]} p95=${values[94]} p99=${values[98]} ns")
    }

    @Test fun actualBinderSessionBatchAndRecovery() {
        val coldStart = SystemClock.elapsedRealtimeNanos()
        startServer()
        awaitReady()
        Log.i("SheverySdk", "daemon launch + ready=${SystemClock.elapsedRealtimeNanos() - coldStart} ns")
        val initial = SheveryPrivilege.snapshot()
        try {
            assertEquals(2000, initial.uid)
            assertTrue(SheveryPrivilege.isGranted())
            assertSame(SheveryPrivilege.getBinder(), Shizuku.getBinder())
            assertTrue(initial.features and SheveryApiConstants.FEATURE_BATCH_PROPERTIES != 0)
            Log.i("SheverySdk", "initial handshake=${initial.handshakeNanos} ns")

            val keys = Array(32) { if (it % 2 == 0) "ro.build.id" else "ro.product.name" }
            val expected = keys.map { SheverySystemProperties.get(it) }.toTypedArray()
            assertArrayEquals(expected, SheverySystemProperties.getAll(keys, null))
            samples("warm connect") { assertTrue(SheveryPrivilege.connectFast(context)) }
            samples("32 individual reads") { keys.forEach { SheverySystemProperties.get(it) } }
            samples("32 batched reads") { SheverySystemProperties.getAll(keys, null) }
            samples("execFast true") { assertEquals(0, SheveryPrivilege.execFast(arrayOf("true")).exitCode) }

            val result = SheveryPrivilege.execFast(arrayOf("sh", "-c",
                "head -c 1048576 /dev/zero; head -c 1048576 /dev/zero >&2; exit 23"))
            assertFalse(result.timedOut)
            assertEquals(23, result.exitCode)
            assertEquals(SheveryApiConstants.EXEC_FAST_MAX_OUTPUT_BYTES, result.stdout.size)
            assertEquals(SheveryApiConstants.EXEC_FAST_MAX_OUTPUT_BYTES, result.stderr.size)

            val restartStart = SystemClock.elapsedRealtimeNanos()
            stopServer()
            val deadline = SystemClock.elapsedRealtime() + 15_000
            while (SheveryPrivilege.snapshot().generation == initial.generation &&
                SystemClock.elapsedRealtime() < deadline) Thread.sleep(100)
            assertTrue(SheveryPrivilege.snapshot().generation > initial.generation)
            startServer()
            awaitReady()
            Log.i("SheverySdk", "daemon stop + restart + ready=${SystemClock.elapsedRealtimeNanos() - restartStart} ns")
            assertNotSame(initial, SheveryPrivilege.snapshot())
            assertEquals(2000, SheveryPrivilege.snapshot().uid)
            assertTrue(SheveryPrivilege.isGranted())
        } finally {
            if (SheveryPrivilege.pingBinder()) stopServer()
        }
    }
}

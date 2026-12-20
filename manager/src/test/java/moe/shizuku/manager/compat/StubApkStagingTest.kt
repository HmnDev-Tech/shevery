package moe.shizuku.manager.compat

import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class StubApkStagingTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test fun stagesCurrentBytesWithoutReusingLegacyFile() {
        val directory = temporary.newFolder()
        val oldApk = directory.resolve("shevery-dhizuku-stub.apk").apply { writeText("old bundle") }
        val currentBytes = "current bundle".toByteArray()
        val first = withStagedStubApk(directory, currentBytes) { staged ->
            assertNotEquals(oldApk, staged)
            assertArrayEquals(currentBytes, staged.readBytes())
            withStagedStubApk(directory, "other attempt".toByteArray()) { concurrent ->
                assertNotEquals(staged, concurrent)
                assertArrayEquals(currentBytes, staged.readBytes())
            }
            staged
        }
        assertFalse(first.exists())
        assertEquals(listOf(oldApk.name), directory.list()!!.toList())
    }

    @Test fun cleansLocalStagingWhenAdbAttemptFails() {
        val directory = temporary.newFolder()
        assertThrows(IllegalStateException::class.java) {
            withStagedStubApk(directory, byteArrayOf(1)) { error("install failed") }
        }
        assertTrue(directory.list()!!.isEmpty())
    }

    @Test fun unavailableExternalDirectoryDoesNotLaunchAdb() {
        assertThrows(IOException::class.java) {
            withStagedStubApk(null, byteArrayOf(1)) { error("ADB must not run without a staged file") }
        }
    }

    @Test fun removesRemoteCopyAfterSuccessfulAndFailedPackageInstall() {
        assumeTrue(File("/bin/sh").canExecute())
        val local = temporary.newFolder("local dir'")
        val remote = temporary.newFolder("remote dir'")
        for (expected in listOf(0, 17)) {
            withStagedStubApk(local, "stub fixture".toByteArray()) { staged ->
                val command = stubAdbInstallCommand(staged, remote, "-r")
                val fakePm = "pm() { [ \"\$1\" = install ] && [ \"\$2\" = -r ] && " +
                    "[ \"\$(cat \"\$3\")\" = 'stub fixture' ] || return 2; return $expected; }; "
                val process = ProcessBuilder("/bin/sh", "-c", fakePm + command).start()
                try {
                    assertTrue(process.waitFor(5, TimeUnit.SECONDS))
                    assertEquals(process.errorStream.bufferedReader().readText(), expected, process.exitValue())
                } finally {
                    process.destroyForcibly()
                }
                assertTrue(remote.list()!!.isEmpty())
            }
        }
        assertTrue(local.list()!!.isEmpty())
    }
}

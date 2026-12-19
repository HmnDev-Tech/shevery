package moe.shizuku.manager.comput

import org.junit.Assert.*
import org.junit.Test

class EmbeddedRishTest {
    @Test fun requiresRealAdbUidAndNeverRootOrAppUid() {
        assertTrue(EmbeddedRish.isShellUid(2000))
        for (uid in listOf(0, -1, 1000, 10274, 102000)) {
            assertFalse(EmbeddedRish.isShellUid(uid))
        }
    }

    @Test fun ttyFlagsRejectStderrOnAnUnroutedPty() {
        for (mask in listOf(0, 1, 2, 3, 6, 7)) assertTrue(EmbeddedRish.isTtyMaskValid(mask))
        for (mask in listOf(-1, 4, 5, 8, 255)) assertFalse(EmbeddedRish.isTtyMaskValid(mask))
    }

    @Test fun windowSizePackingMatchesNativeWinsize() {
        assertEquals(0x032001E000500018L, EmbeddedRish.packWindowSize(intArrayOf(24, 80, 480, 800)))
        assertEquals(-1L, EmbeddedRish.packWindowSize(intArrayOf(65535, 65535, 65535, 65535)))
    }

    @Test fun normalTermuxStillStartsLoginBash() {
        assertArrayEquals(arrayOf("--login", "-i"),
            EmbeddedRish.shellArguments(false, "/termux/bash", "/bundled/rish"))
    }

    @Test fun autoRishUsesSameBashAndReturnsToPackageEnvironment() {
        val args = EmbeddedRish.shellArguments(true, "/termux/bash", "/path with spaces/rish")
        assertArrayEquals(arrayOf("--noprofile", "--norc", "-i", "-c"), args.take(4).toTypedArray())
        assertTrue(args[4].startsWith("\"\$1\""))
        assertTrue(args[4].endsWith("exec \"\$0\" --login -i"))
        assertEquals("/termux/bash", args[5])
        assertEquals("/path with spaces/rish", args[6])
    }
}

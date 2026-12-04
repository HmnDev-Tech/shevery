package moe.shizuku.manager.utils

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class UserHandleCompatTest {

    @Test
    fun perUserRangeMatchesAndroidUserHandleContract() {
        assertEquals(100000, UserHandleCompat.PER_USER_RANGE)
    }

    @Test
    fun getUserIdAndGetAppIdSplitMultiUserUids() {
        assertEquals(0, UserHandleCompat.getUserId(0))
        assertEquals(0, UserHandleCompat.getAppId(0))

        assertEquals(0, UserHandleCompat.getUserId(2000))
        assertEquals(2000, UserHandleCompat.getAppId(2000))

        assertEquals(0, UserHandleCompat.getUserId(10123))
        assertEquals(10123, UserHandleCompat.getAppId(10123))

        assertEquals(10, UserHandleCompat.getUserId(1010123))
        assertEquals(10123, UserHandleCompat.getAppId(1010123))

        assertEquals(100, UserHandleCompat.getUserId(10010456))
        assertEquals(10456, UserHandleCompat.getAppId(10010456))
    }

    @Test
    fun standardDeviceTreatsOnlyUserZeroAsPrimary() {
        assertTrue(UserHandleCompat.isPrimaryUser(0, false, false, null, null))
        assertFalse(UserHandleCompat.isPrimaryUser(10, false, false, true, true))
        assertFalse(UserHandleCompat.isPrimaryUser(10, false, true, null, null))
    }

    @Test
    fun headlessSystemUserModeTreatsMainUserAsPrimary() {
        assertTrue(UserHandleCompat.isPrimaryUser(10, true, false, true, true))
        assertFalse(UserHandleCompat.isPrimaryUser(0, true, false, null, null))
        assertFalse(UserHandleCompat.isPrimaryUser(11, true, true, null, null))
    }

    @Test
    fun headlessSystemUserModeWithoutMainUserFallsBackToAdmin() {
        // Seen on a GooglebookOS device: user 10 is an admin, and no main user exists.
        assertTrue(UserHandleCompat.isPrimaryUser(10, true, false, false, true))
        assertFalse(UserHandleCompat.isPrimaryUser(11, true, false, false, false))
        assertTrue(UserHandleCompat.isPrimaryUser(11, true, false, null, null))
    }
}

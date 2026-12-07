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
        assertTrue(UserHandleCompat.isPrimaryUser(0, false, null, null, null))
        assertFalse(UserHandleCompat.isPrimaryUser(10, false, true, 10, FULL_ADMIN))
        assertTrue(UserHandleCompat.canStartServer(0, false, false, null))
        assertFalse(UserHandleCompat.canStartServer(10, false, false, true))
    }

    @Test
    fun headlessSystemUserModeTreatsMainUserAsPrimary() {
        assertTrue(UserHandleCompat.isPrimaryUser(10, true, true, null, null))
        assertTrue(UserHandleCompat.isPrimaryUser(10, true, null, 10, null))
        assertFalse(UserHandleCompat.isPrimaryUser(0, true, null, UserHandleCompat.NO_MAIN_USER, FULL_ADMIN))
    }

    @Test
    fun liveMainUserAnswerOverridesSavedMainUser() {
        assertFalse(UserHandleCompat.isPrimaryUser(10, true, false, 10, FULL_ADMIN))
    }

    @Test
    fun secondaryAdminIsNotPrimaryWhenAnotherMainUserExists() {
        assertFalse(UserHandleCompat.isPrimaryUser(11, true, false, 10, FULL_ADMIN))
    }

    @Test
    fun fullAdminIsPrimaryOnlyWhenNoMainUserIsConfirmed() {
        // Seen on a GooglebookOS device: user 10 is a full admin and the device has no main user.
        assertTrue(UserHandleCompat.isPrimaryUser(10, true, false, UserHandleCompat.NO_MAIN_USER, FULL_ADMIN))
        assertFalse(UserHandleCompat.isPrimaryUser(11, true, false, UserHandleCompat.NO_MAIN_USER, 0x00000400))
        assertFalse(UserHandleCompat.isPrimaryUser(11, true, false, UserHandleCompat.NO_MAIN_USER, FULL_ADMIN or 0x00001000))
    }

    @Test
    fun unknownUserInfoIsNeverPrimary() {
        assertFalse(UserHandleCompat.isPrimaryUser(10, true, null, null, null))
        assertFalse(UserHandleCompat.isPrimaryUser(10, true, false, UserHandleCompat.NO_MAIN_USER, null))
    }

    @Test
    fun headlessSystemUserModeOffersManualStartToAdminUsers() {
        assertTrue(UserHandleCompat.canStartServer(10, true, false, true))
        assertTrue(UserHandleCompat.canStartServer(10, true, false, null))
        assertFalse(UserHandleCompat.canStartServer(11, true, false, false))
        assertFalse(UserHandleCompat.canStartServer(11, true, true, true))
        assertFalse(UserHandleCompat.canStartServer(0, true, false, true))
    }

    private companion object {
        const val FULL_ADMIN = 0x00000400 or 0x00000002
    }
}

package rikka.shizuku.server.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.IOException

class ManagerUserResolverTest {

    private val apk = "/data/app/~~x==/com.hamondev.shevery-y==/base.apk"

    @Test
    fun candidateUsersStartWithSystemUserThenForegroundUser() {
        assertEquals(listOf(0), ManagerUserResolver.candidateUsers(listOf(0), 0, 0))
        assertEquals(listOf(0, 10, 11), ManagerUserResolver.candidateUsers(listOf(11, 0, 10), 10, 0))
        assertEquals(listOf(0, 12, 10), ManagerUserResolver.candidateUsers(listOf(0, 10, 12), 12, 0))
        assertEquals(listOf(0), ManagerUserResolver.candidateUsers(null, null, 0))
        assertEquals(listOf(0, 10), ManagerUserResolver.candidateUsers(listOf(-1, 10), -10000, 0))
        assertEquals(listOf(0, 11, 10), ManagerUserResolver.candidateUsers(null, 11, 10))
    }

    @Test
    fun userSwitchWithFailedUserListStillFindsLastManagerUser() {
        // Manager resolved in user 10, the foreground switched to user 11, then getUsers() failed.
        val match = ManagerUserResolver.findManager(false, null, 11, 10) { userId ->
            if (userId == 10) apk else null
        }
        assertEquals(10, match!!.userId)
    }

    @Test
    fun incompleteUserListWithoutMatchNeverConfirmsUninstall() {
        val result = ManagerApplicationLookup.resolve({
            ManagerUserResolver.findManager<String>(false, null, 11, 10) { null }
        }, {})
        assertNull(result.application)
        assertFalse(result.confirmedMissing)
    }

    @Test
    fun completeUserListWithoutMatchConfirmsUninstall() {
        val result = ManagerApplicationLookup.resolve({
            ManagerUserResolver.findManager<String>(false, listOf(0, 10, 11), 11, 10) { null }
        }, {})
        assertTrue(result.confirmedMissing)
    }

    @Test
    fun standardDeviceNeverUsesAProfileCopy() {
        val queried = ArrayList<Int>()
        val result = ManagerApplicationLookup.resolve({
            ManagerUserResolver.findManager(true, listOf(0, 10), 0, 0) { userId ->
                queried.add(userId)
                if (userId == 10) apk else null
            }
        }, {})
        assertTrue(result.confirmedMissing)
        assertEquals(setOf(0), queried.toSet())
    }

    @Test
    fun unknownSystemUserFlagsStillScanUsers() {
        val match = ManagerUserResolver.findManager(null, listOf(0, 10), 10, 0) { userId ->
            if (userId == 10) apk else null
        }
        assertEquals(10, match!!.userId)
    }

    @Test
    fun dispatchUsersKeepsManagerUserWhenUserQueryFails() {
        // Standard device: unchanged.
        assertEquals(listOf(0, 10), ManagerUserResolver.dispatchUsers(listOf(10, 0), 0, 0))
        // HSUM device where getUsers() failed and only user 0 was reported.
        assertEquals(listOf(0, 10), ManagerUserResolver.dispatchUsers(listOf(0), 10, 10))
        assertEquals(listOf(10), ManagerUserResolver.dispatchUsers(null, 10, null))
        assertEquals(listOf(0, 10, 11), ManagerUserResolver.dispatchUsers(listOf(0, 11, -1), 10, -10000))
    }

    @Test
    fun standardDeviceResolvesUserZeroWithSingleQuery() {
        val queried = ArrayList<Int>()
        val match = ManagerUserResolver.findFirst(listOf(0, 10)) { userId ->
            queried.add(userId)
            if (userId == 0) apk else null
        }
        assertEquals(0, match!!.userId)
        assertEquals(apk, match.value)
        assertEquals(listOf(0), queried)
    }

    @Test
    fun hsumDeviceResolvesSecondaryUserWhenAbsentFromUserZero() {
        val candidates = ManagerUserResolver.candidateUsers(listOf(0, 10, 11), 10, 0)
        val match = ManagerUserResolver.findFirst(candidates) { userId ->
            if (userId == 10) apk else null
        }
        assertEquals(10, match!!.userId)
    }

    @Test
    fun confirmedAbsenceInEveryUserReturnsNull() {
        assertNull(ManagerUserResolver.findFirst(listOf(0, 10)) { null })
    }

    @Test
    fun failureIsRethrownWhenNoUserMatchesSoUninstallIsNeverConfirmed() {
        val failure = IOException("package manager restarting")
        try {
            ManagerUserResolver.findFirst<String>(listOf(0, 10)) { userId ->
                if (userId == 10) throw failure else null
            }
            fail("expected failure")
        } catch (e: IOException) {
            assertSame(failure, e)
        }
    }

    @Test
    fun failureInOneUserDoesNotHideMatchInAnother() {
        val match = ManagerUserResolver.findFirst(listOf(0, 10)) { userId ->
            if (userId == 0) throw IOException("transient") else apk
        }
        assertEquals(10, match!!.userId)
    }

    @Test
    fun lookupRetriesTransientFailureAcrossUsers() {
        var attempts = 0
        val result = ManagerApplicationLookup.resolve({
            attempts++
            ManagerUserResolver.findFirst(listOf(0, 10)) { userId ->
                when {
                    userId == 0 -> null
                    attempts == 1 -> throw IOException("binder died")
                    else -> apk
                }
            }
        }, {})
        assertEquals(10, result.application!!.userId)
        assertEquals(2, attempts)
    }

    @Test
    fun managerUiUserIdKeepsFullUsersAndRoutesProfilesToParent() {
        val hostsManager = ManagerUserResolver.UserQuery { it == 0 || it == 10 }
        // Standard device: user 0 and its work profile 10.
        assertEquals(0, ManagerUserResolver.managerUiUserId(0, false, 0, true, hostsManager))
        assertEquals(0, ManagerUserResolver.managerUiUserId(10, true, 0, true, hostsManager))
        // HSUM device: human user 10 and its work profile 11.
        assertEquals(10, ManagerUserResolver.managerUiUserId(10, false, 10, false, hostsManager))
        assertEquals(10, ManagerUserResolver.managerUiUserId(11, true, 10, false, hostsManager))
    }

    @Test
    fun workProfileWhoseParentLacksManagerIsDenied() {
        // The manager is installed in user 10, but the profile belongs to user 12.
        assertEquals(
            ManagerUserResolver.USER_NULL,
            ManagerUserResolver.managerUiUserId(13, true, 12, false, ManagerUserResolver.UserQuery { it == 10 })
        )
    }

    @Test
    fun failedHostCheckStillRoutesToParent() {
        val unknown = ManagerUserResolver.UserQuery<Boolean> { null }
        assertEquals(10, ManagerUserResolver.managerUiUserId(11, true, 10, false, unknown))
        assertEquals(0, ManagerUserResolver.managerUiUserId(10, true, 0, true, unknown))
    }

    @Test
    fun workProfileWithUnknownParentIsDeniedOnlyOnHsum() {
        val hostsManager = ManagerUserResolver.UserQuery { true }
        val unknown = ManagerUserResolver.NO_PROFILE_GROUP_ID
        assertEquals(ManagerUserResolver.USER_NULL, ManagerUserResolver.managerUiUserId(11, true, unknown, false, hostsManager))
        assertEquals(ManagerUserResolver.USER_NULL, ManagerUserResolver.managerUiUserId(11, true, 11, null, hostsManager))
        // Standard device: the parent is user 0, as before this change.
        assertEquals(0, ManagerUserResolver.managerUiUserId(10, true, unknown, true, hostsManager))
    }
}

package rikka.shizuku.server.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.fail
import org.junit.Test
import java.io.IOException

class ManagerUserResolverTest {

    private val apk = "/data/app/~~x==/com.hamondev.shevery-y==/base.apk"

    @Test
    fun candidateUsersStartWithSystemUserThenForegroundUser() {
        assertEquals(listOf(0), ManagerUserResolver.candidateUsers(listOf(0), 0))
        assertEquals(listOf(0, 10, 11), ManagerUserResolver.candidateUsers(listOf(11, 0, 10), 10))
        assertEquals(listOf(0, 12, 10), ManagerUserResolver.candidateUsers(listOf(0, 10, 12), 12))
        assertEquals(listOf(0), ManagerUserResolver.candidateUsers(null, null))
        assertEquals(listOf(0, 10), ManagerUserResolver.candidateUsers(listOf(-1, 10), -10000))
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
        val candidates = ManagerUserResolver.candidateUsers(listOf(0, 10, 11), 10)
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
        // Standard device: user 0 and its work profile 10.
        assertEquals(0, ManagerUserResolver.managerUiUserId(0, false, 0, 0))
        assertEquals(0, ManagerUserResolver.managerUiUserId(10, true, 0, 0))
        // HSUM device: human user 10 and its work profile 11.
        assertEquals(10, ManagerUserResolver.managerUiUserId(10, false, 10, 10))
        assertEquals(10, ManagerUserResolver.managerUiUserId(11, true, 10, 10))
        // Unknown profile group falls back to the resolved manager user.
        assertEquals(
            10,
            ManagerUserResolver.managerUiUserId(11, true, ManagerUserResolver.NO_PROFILE_GROUP_ID, 10)
        )
    }
}

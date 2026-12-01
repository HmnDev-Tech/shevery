package rikka.shizuku.server.util

/**
 * Resolves which Android user hosts the manager application.
 *
 * On standard devices the manager lives in user 0 (`UserHandle.USER_SYSTEM`). On devices running
 * in Headless System User Mode (HSUM), user 0 only hosts system services and the interactive
 * user is a secondary user (typically user 10), so the manager may be absent from user 0.
 * User 0 is always probed first so single-user devices keep their previous behavior.
 */
object ManagerUserResolver {

    const val USER_SYSTEM = 0

    /** `UserInfo.NO_PROFILE_GROUP_ID`. */
    const val NO_PROFILE_GROUP_ID = -10000

    fun interface UserQuery<T> {
        @Throws(Exception::class)
        fun query(userId: Int): T?
    }

    class Match<T>(@JvmField val userId: Int, @JvmField val value: T)

    /**
     * Orders the users to probe: user 0, then the foreground user, then the remaining known users
     * in ascending order. Negative ids (e.g. `USER_ALL`, `USER_NULL`) are ignored.
     */
    @JvmStatic
    fun candidateUsers(knownUserIds: Collection<Int>?, currentUserId: Int?): List<Int> {
        val ordered = LinkedHashSet<Int>()
        ordered.add(USER_SYSTEM)
        if (currentUserId != null && currentUserId >= 0) {
            ordered.add(currentUserId)
        }
        knownUserIds.orEmpty().filter { it >= 0 }.sorted().forEach { ordered.add(it) }
        return ordered.toList()
    }

    /**
     * Returns the first candidate user for which [query] yields a value.
     *
     * A user that is confirmed to lack the package (`null`) is skipped. If no user matches and at
     * least one query threw, the first failure is rethrown so that callers never mistake a
     * transient package manager failure for a confirmed uninstall.
     */
    @JvmStatic
    @Throws(Exception::class)
    fun <T> findFirst(candidates: List<Int>, query: UserQuery<T>): Match<T>? {
        var failure: Exception? = null
        for (userId in candidates) {
            try {
                val value = query.query(userId)
                if (value != null) {
                    return Match(userId, value)
                }
            } catch (e: Exception) {
                if (failure == null) failure = e
            }
        }
        if (failure != null) throw failure
        return null
    }

    /**
     * Returns the user that should show manager UI on behalf of [userId].
     *
     * Managed (work) profiles do not run the manager themselves, so their requests are routed to
     * the profile parent. On HSUM the parent is the secondary human user rather than user 0.
     */
    @JvmStatic
    fun managerUiUserId(
        userId: Int,
        isManagedProfile: Boolean,
        profileGroupId: Int,
        managerUserId: Int
    ): Int {
        if (!isManagedProfile) return userId
        if (profileGroupId >= 0 && profileGroupId != userId) return profileGroupId
        return managerUserId
    }
}

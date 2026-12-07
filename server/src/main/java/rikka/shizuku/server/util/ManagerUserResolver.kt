package rikka.shizuku.server.util

/** Finds the user hosting the manager; user 0 first, then secondary users for HSUM devices. */
object ManagerUserResolver {

    const val USER_SYSTEM = 0

    /** `UserInfo.FLAG_FULL`; user 0 lacks it only in Headless System User Mode. */
    const val FLAG_FULL = 0x00000400

    // Same value as USER_NULL in the platform, but a different concept; keep them separate.
    const val NO_PROFILE_GROUP_ID = -10000
    const val USER_NULL = -10000

    fun interface UserQuery<T> {
        @Throws(Exception::class)
        fun query(userId: Int): T?
    }

    class Match<T>(@JvmField val userId: Int, @JvmField val value: T)

    @JvmStatic
    fun candidateUsers(knownUserIds: Collection<Int>?, currentUserId: Int?, lastManagerUserId: Int): List<Int> {
        val ordered = LinkedHashSet<Int>()
        ordered.add(USER_SYSTEM)
        if (currentUserId != null && currentUserId >= 0) {
            ordered.add(currentUserId)
        }
        if (lastManagerUserId >= 0) {
            ordered.add(lastManagerUserId)
        }
        knownUserIds.orEmpty().filter { it >= 0 }.sorted().forEach { ordered.add(it) }
        return ordered.toList()
    }

    @JvmStatic
    fun dispatchUsers(knownUserIds: Collection<Int>?, managerUserId: Int, currentUserId: Int?): List<Int> {
        val users = sortedSetOf<Int>()
        knownUserIds.orEmpty().filterTo(users) { it >= 0 }
        if (managerUserId >= 0) users.add(managerUserId)
        if (currentUserId != null && currentUserId >= 0) users.add(currentUserId)
        return users.toList()
    }

    /** A miss confirms absence only on a standard device or with a complete user list. */
    @JvmStatic
    @Throws(Exception::class)
    fun <T> findManager(
        systemUserFull: Boolean?,
        knownUserIds: Collection<Int>?,
        currentUserId: Int?,
        lastManagerUserId: Int,
        query: UserQuery<T>
    ): Match<T>? {
        if (systemUserFull == true) return findFirst(listOf(USER_SYSTEM), query)
        val match = findFirst(candidateUsers(knownUserIds, currentUserId, lastManagerUserId), query)
        if (match == null && knownUserIds == null) {
            throw IllegalStateException("User list unavailable")
        }
        return match
    }

    /** A failed query never confirms an uninstall. */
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

    /** Profile requests go to the parent unless it is confirmed to lack the manager. */
    @JvmStatic
    fun managerUiUserId(
        userId: Int,
        isManagedProfile: Boolean,
        profileGroupId: Int,
        systemUserFull: Boolean?,
        hasManager: UserQuery<Boolean>
    ): Int {
        if (!isManagedProfile) return userId
        val parentId = when {
            profileGroupId >= 0 && profileGroupId != userId -> profileGroupId
            systemUserFull == true -> USER_SYSTEM
            else -> return USER_NULL
        }
        return if (hasManager.query(parentId) == false) USER_NULL else parentId
    }
}

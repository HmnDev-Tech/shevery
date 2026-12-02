package rikka.shizuku.server.util

/** Finds the user hosting the manager; user 0 first, then secondary users for HSUM devices. */
object ManagerUserResolver {

    const val USER_SYSTEM = 0

    /** `UserInfo.NO_PROFILE_GROUP_ID`. */
    const val NO_PROFILE_GROUP_ID = -10000

    fun interface UserQuery<T> {
        @Throws(Exception::class)
        fun query(userId: Int): T?
    }

    class Match<T>(@JvmField val userId: Int, @JvmField val value: T)

    /** User 0, then the foreground user, then the rest ascending; negative ids are ignored. */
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

    /** Known users plus the manager and foreground users, ascending; negative ids are ignored. */
    @JvmStatic
    fun dispatchUsers(knownUserIds: Collection<Int>?, managerUserId: Int, currentUserId: Int?): List<Int> {
        val users = sortedSetOf<Int>()
        knownUserIds.orEmpty().filterTo(users) { it >= 0 }
        if (managerUserId >= 0) users.add(managerUserId)
        if (currentUserId != null && currentUserId >= 0) users.add(currentUserId)
        return users.toList()
    }

    /** Rethrows the first failure when nothing matches, so a failed query never confirms an uninstall. */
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

    /** Routes managed profile requests to the profile parent, or to [managerUserId] if unknown. */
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

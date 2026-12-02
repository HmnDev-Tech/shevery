package moe.shizuku.manager.utils

import android.content.Context
import android.os.Build
import android.os.UserManager
import android.system.Os

/** Android multi-user UID/AppID calculation helpers for the manager app. */
object UserHandleCompat {

    const val PER_USER_RANGE = 100000

    const val USER_SYSTEM = 0

    private const val PROP_HEADLESS_SYSTEM_USER = "ro.fw.mu.headless_system_user"

    private val MY_USER_ID: Int by lazy { getUserId(Os.getuid()) }

    @JvmStatic
    fun getUserId(uid: Int): Int = uid / PER_USER_RANGE

    @JvmStatic
    fun getAppId(uid: Int): Int = uid % PER_USER_RANGE

    @JvmStatic
    fun myUserId(): Int = MY_USER_ID

    /**
     * The user that starts and controls the server: user 0, or in Headless System User Mode the
     * main user. Devices without a main user fall back to admin users. Null means unknown.
     */
    @JvmStatic
    fun isPrimaryUser(
        userId: Int,
        headlessSystemUserMode: Boolean,
        isProfile: Boolean,
        isMainUser: Boolean?,
        isAdmin: Boolean?
    ): Boolean =
        if (headlessSystemUserMode) {
            userId != USER_SYSTEM && !isProfile && (isMainUser == true || isAdmin != false)
        } else {
            userId == USER_SYSTEM
        }

    @JvmStatic
    fun isPrimaryUser(context: Context): Boolean {
        val userId = myUserId()
        if (!isHeadlessSystemUserMode()) return userId == USER_SYSTEM
        val userManager = context.getSystemService(UserManager::class.java)
        return isPrimaryUser(userId, true, isProfileUser(userManager),
            queryUserFlag(userManager, "isMainUser"), queryUserFlag(userManager, "isAdminUser"))
    }

    @JvmStatic
    fun isHeadlessSystemUserMode(): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            return runCatching { UserManager.isHeadlessSystemUserMode() }.getOrDefault(false)
        }
        return runCatching {
            Class.forName("android.os.SystemProperties")
                .getMethod("getBoolean", String::class.java, Boolean::class.javaPrimitiveType)
                .invoke(null, PROP_HEADLESS_SYSTEM_USER, false) as Boolean
        }.getOrDefault(false)
    }

    private fun isProfileUser(userManager: UserManager?): Boolean {
        if (userManager == null) return false
        return runCatching {
            when {
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE -> userManager.isProfile
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.R -> userManager.isManagedProfile
                else -> false
            }
        }.getOrDefault(false)
    }

    /** System APIs on the calling user, reached through the hidden API exemption. */
    private fun queryUserFlag(userManager: UserManager?, method: String): Boolean? {
        if (userManager == null) return null
        return runCatching { UserManager::class.java.getMethod(method).invoke(userManager) as Boolean }.getOrNull()
    }
}

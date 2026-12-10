package moe.shizuku.manager.utils

import android.content.Context
import android.os.Build
import android.os.UserManager
import android.system.Os
import moe.shizuku.manager.ShizukuSettings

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

    const val NO_MAIN_USER = -10000

    private const val FLAG_ADMIN = 0x00000002
    private const val FLAG_FULL = 0x00000400
    private const val FLAG_PROFILE = 0x00001000

    /** In HSUM, the main user, or a full admin only when the server confirmed there is none. */
    @JvmStatic
    fun isPrimaryUser(
        userId: Int,
        headlessSystemUserMode: Boolean,
        isMainUser: Boolean?,
        mainUserId: Int?,
        userFlags: Int?
    ): Boolean {
        if (!headlessSystemUserMode) return userId == USER_SYSTEM
        if (userId == USER_SYSTEM) return false
        if (isMainUser ?: (mainUserId == userId)) return true
        if (mainUserId != NO_MAIN_USER || userFlags == null) return false
        return userFlags and (FLAG_FULL or FLAG_ADMIN) == (FLAG_FULL or FLAG_ADMIN) && userFlags and FLAG_PROFILE == 0
    }

    @JvmStatic
    fun isPrimaryUser(context: Context): Boolean {
        val userId = myUserId()
        if (!isHeadlessSystemUserMode()) return userId == USER_SYSTEM
        val userManager = context.getSystemService(UserManager::class.java)
        return isPrimaryUser(userId, true, queryUserFlag(userManager, "isMainUser"),
            ShizukuSettings.getMainUserId(), ShizukuSettings.getUserFlags())
    }

    @JvmStatic
    fun canStartServer(userId: Int, headlessSystemUserMode: Boolean, isProfile: Boolean, isAdmin: Boolean?): Boolean =
        if (headlessSystemUserMode) userId != USER_SYSTEM && !isProfile && isAdmin != false else userId == USER_SYSTEM

    @JvmStatic
    fun canStartServer(context: Context): Boolean {
        if (!isHeadlessSystemUserMode()) return myUserId() == USER_SYSTEM
        val userManager = context.getSystemService(UserManager::class.java)
        return canStartServer(myUserId(), true, isProfileUser(userManager), queryUserFlag(userManager, "isAdminUser"))
    }

    @JvmStatic
    fun saveServerUserInfo() {
        if (!isHeadlessSystemUserMode()) return
        ShizukuSystemApis.getMainUserId()?.let { ShizukuSettings.setMainUserId(it) }
        ShizukuSystemApis.getUserFlags(myUserId())?.let { ShizukuSettings.setUserFlags(it) }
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

    private fun queryUserFlag(userManager: UserManager?, method: String): Boolean? {
        if (userManager == null) return null
        return runCatching { UserManager::class.java.getMethod(method).invoke(userManager) as Boolean }.getOrNull()
    }
}

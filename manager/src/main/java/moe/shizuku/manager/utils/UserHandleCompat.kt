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
     * Whether [userId] is the user that owns starting and controlling the server.
     *
     * On standard devices this is user 0. In Headless System User Mode (HSUM, e.g. GooglebookOS),
     * user 0 runs no UI and the interactive human user is a secondary full user (typically 10);
     * profiles (work, private, clone) never qualify.
     */
    @JvmStatic
    fun isPrimaryUser(userId: Int, headlessSystemUserMode: Boolean, isProfile: Boolean): Boolean =
        if (headlessSystemUserMode) {
            userId != USER_SYSTEM && !isProfile
        } else {
            userId == USER_SYSTEM
        }

    @JvmStatic
    fun isPrimaryUser(context: Context): Boolean {
        val userId = myUserId()
        val headless = isHeadlessSystemUserMode()
        if (!headless) return userId == USER_SYSTEM
        return isPrimaryUser(userId, headlessSystemUserMode = true, isProfile = isProfileUser(context))
    }

    @JvmStatic
    fun isHeadlessSystemUserMode(): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            return runCatching { UserManager.isHeadlessSystemUserMode() }.getOrDefault(false)
        }
        // Before Android 14 the mode is only exposed through the read-only system property.
        return runCatching {
            Class.forName("android.os.SystemProperties")
                .getMethod("getBoolean", String::class.java, Boolean::class.javaPrimitiveType)
                .invoke(null, PROP_HEADLESS_SYSTEM_USER, false) as Boolean
        }.getOrDefault(false)
    }

    private fun isProfileUser(context: Context): Boolean {
        val userManager = context.getSystemService(UserManager::class.java) ?: return false
        return runCatching {
            when {
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE -> userManager.isProfile
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.R -> userManager.isManagedProfile
                else -> false
            }
        }.getOrDefault(false)
    }
}

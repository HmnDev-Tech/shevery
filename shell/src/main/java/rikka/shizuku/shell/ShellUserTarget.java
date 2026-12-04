package rikka.shizuku.shell;

/** Picks the user that receives the rish binder request. */
final class ShellUserTarget {

    static final int PER_USER_RANGE = 100000;

    private static final int ROOT_APP_ID = 0;
    private static final int SHELL_APP_ID = 2000;

    private ShellUserTarget() {
    }

    /** Shell and root run in user 0, which has no manager in HSUM; use the foreground user there. */
    static int targetUserId(int callingUid, boolean headlessSystemUserMode, int currentUserId) {
        int appId = callingUid % PER_USER_RANGE;
        if (headlessSystemUserMode && currentUserId >= 0
                && (appId == SHELL_APP_ID || appId == ROOT_APP_ID)) {
            return currentUserId;
        }
        return callingUid / PER_USER_RANGE;
    }

    /** {@code userId} is the trailing int parameter of every broadcastIntent* overload. */
    static int userIdParameterIndex(Class<?>[] paramTypes) {
        for (int i = paramTypes.length - 1; i >= 0; i--) {
            if (paramTypes[i] == int.class) return i;
        }
        return -1;
    }
}

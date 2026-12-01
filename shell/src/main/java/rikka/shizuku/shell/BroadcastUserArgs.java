package rikka.shizuku.shell;

/** Locates the {@code userId} argument of {@code IActivityManager.broadcastIntent*} overloads. */
final class BroadcastUserArgs {

    private BroadcastUserArgs() {
    }

    /** {@code userId} is the trailing int parameter of every broadcastIntent* overload. */
    static int userIdParameterIndex(Class<?>[] paramTypes) {
        for (int i = paramTypes.length - 1; i >= 0; i--) {
            if (paramTypes[i] == int.class) return i;
        }
        return -1;
    }
}

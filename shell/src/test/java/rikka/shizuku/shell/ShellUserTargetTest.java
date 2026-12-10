package rikka.shizuku.shell;

import static org.junit.Assert.assertEquals;

import android.content.Intent;
import android.os.Bundle;

import org.junit.Test;

public class ShellUserTargetTest {

    @Test
    public void standardDeviceKeepsCallerUser() {
        assertEquals(0, ShellUserTarget.targetUserId(2000, false, 10));
        assertEquals(0, ShellUserTarget.targetUserId(0, false, 10));
        assertEquals(10, ShellUserTarget.targetUserId(1010123, false, 0));
    }

    @Test
    public void hsumRoutesShellAndRootToForegroundUser() {
        assertEquals(10, ShellUserTarget.targetUserId(2000, true, 10));
        assertEquals(10, ShellUserTarget.targetUserId(0, true, 10));
        assertEquals(10, ShellUserTarget.targetUserId(1010123, true, 10));
        assertEquals(0, ShellUserTarget.targetUserId(2000, true, -1));
    }

    @Test
    public void userIdIsTrailingIntOfBroadcastIntentWithFeature() {
        Class<?>[] params = {
                Object.class, String.class, Intent.class, String.class, Object.class, int.class,
                String.class, Bundle.class, String[].class, String[].class, String[].class, int.class,
                Bundle.class, boolean.class, boolean.class, int.class
        };
        assertEquals(15, ShellUserTarget.userIdParameterIndex(params));
    }

    @Test
    public void noIntParameterReturnsMinusOne() {
        assertEquals(-1, ShellUserTarget.userIdParameterIndex(new Class<?>[]{String.class, boolean.class}));
    }
}

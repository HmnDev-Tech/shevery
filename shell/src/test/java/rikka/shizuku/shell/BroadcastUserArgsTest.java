package rikka.shizuku.shell;

import static org.junit.Assert.assertEquals;

import android.content.Intent;
import android.os.Bundle;

import org.junit.Test;

public class BroadcastUserArgsTest {

    @Test
    public void userIdIsTrailingIntOfBroadcastIntentWithFeature() {
        // broadcastIntentWithFeature(caller, featureId, intent, resolvedType, resultTo, resultCode,
        //     resultData, map, requiredPermissions, excludedPermissions, excludePackages, appOp,
        //     options, serialized, sticky, userId)
        Class<?>[] params = {
                Object.class, String.class, Intent.class, String.class, Object.class, int.class,
                String.class, Bundle.class, String[].class, String[].class, String[].class, int.class,
                Bundle.class, boolean.class, boolean.class, int.class
        };
        assertEquals(15, BroadcastUserArgs.userIdParameterIndex(params));
    }

    @Test
    public void noIntParameterReturnsMinusOne() {
        assertEquals(-1, BroadcastUserArgs.userIdParameterIndex(new Class<?>[]{String.class, boolean.class}));
    }
}

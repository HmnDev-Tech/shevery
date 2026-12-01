package moe.shizuku.starter;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class ServiceStarterTest {

    private static String command(int managerUserId) {
        return ServiceStarter.commandForUserService("/system/bin/app_process", "/data/app/base.apk",
                "token", "com.example", "com.example.Service", "svc", 1010123, managerUserId, false);
    }

    @Test
    public void commandCarriesManagerUser() {
        assertTrue(command(0).contains(" --manager-user=0)&"));
        assertTrue(command(10).contains(" --uid=1010123 --manager-user=10)&"));
    }

    @Test
    public void legacyOverloadDefaultsToSystemUser() {
        String cmd = ServiceStarter.commandForUserService("/system/bin/app_process", "/data/app/base.apk",
                "token", "com.example", "com.example.Service", "svc", 10123, false);
        assertTrue(cmd.contains(" --manager-user=0)&"));
    }

    @Test
    public void parseManagerUserIdHandlesStandardAndHsumArgs() {
        assertEquals(0, ServiceStarter.parseManagerUserId(new String[]{"--token=t", "--uid=10123"}));
        assertEquals(0, ServiceStarter.parseManagerUserId(new String[]{"--manager-user=0"}));
        assertEquals(10, ServiceStarter.parseManagerUserId(new String[]{"--uid=1010123", "--manager-user=10"}));
        assertEquals(0, ServiceStarter.parseManagerUserId(new String[]{"--manager-user=abc"}));
        assertEquals(0, ServiceStarter.parseManagerUserId(new String[]{"--manager-user=-1"}));
        assertEquals(0, ServiceStarter.parseManagerUserId(null));
    }
}

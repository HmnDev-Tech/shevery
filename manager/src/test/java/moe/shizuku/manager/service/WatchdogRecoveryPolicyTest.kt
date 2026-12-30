package moe.shizuku.manager.service

import org.junit.Assert.*
import org.junit.Test

class WatchdogRecoveryPolicyTest {
    @Test fun recoveryOnlyRestartsWithinSameBootAndWhenEnabled() {
        assertTrue(WatchdogManager.shouldRecoverOnRecreation(12, 12, true, false))
        assertFalse(WatchdogManager.shouldRecoverOnRecreation(13, 12, true, false))
        assertFalse(WatchdogManager.shouldRecoverOnRecreation(-1, -1, true, false))
        assertFalse(WatchdogManager.shouldRecoverOnRecreation(12, 12, false, false))
        assertFalse(WatchdogManager.shouldRecoverOnRecreation(12, 12, true, true))
    }

    @Test fun restartAfterGraceUsesCurrentState() {
        assertTrue(WatchdogManager.shouldRestartAfterGrace(true, false, false, false))
        assertFalse(WatchdogManager.shouldRestartAfterGrace(false, false, false, false))
        assertFalse(WatchdogManager.shouldRestartAfterGrace(true, true, false, false))
        assertFalse(WatchdogManager.shouldRestartAfterGrace(true, false, true, false))
        assertFalse(WatchdogManager.shouldRestartAfterGrace(true, false, false, true))
    }
}

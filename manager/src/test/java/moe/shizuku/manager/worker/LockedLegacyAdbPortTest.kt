package moe.shizuku.manager.worker

import org.junit.Assert.assertEquals
import org.junit.Test

class LockedLegacyAdbPortTest {
    @Test fun checksUserPortWhenSystemPortUnavailable() {
        assertEquals(5556, selectLockedLegacyAdbPort(-1, 5556) { it == 5556 })
    }

    @Test fun prefersListeningSystemPortOverSelectedPort() {
        assertEquals(5557, selectLockedLegacyAdbPort(5557, 5556) { true })
    }

    @Test fun fallsBackToSelectedPortWhenSystemPortIsClosed() {
        assertEquals(5556, selectLockedLegacyAdbPort(5557, 5556) { it == 5556 })
    }

    @Test fun rejectsInvalidPortsAndIgnoresUnconfiguredListeners() {
        assertEquals(-1, selectLockedLegacyAdbPort(65536, null) { error("Unexpected probe: $it") })
        assertEquals(-1, selectLockedLegacyAdbPort(-1, 5556) { it == 5555 })
    }
}

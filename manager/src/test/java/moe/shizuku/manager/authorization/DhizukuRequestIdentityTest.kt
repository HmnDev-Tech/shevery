package moe.shizuku.manager.authorization

import org.junit.Assert.*
import org.junit.Test

class DhizukuRequestIdentityTest {
    @Test fun verifiedCallerMayOnlyTargetItself() {
        assertTrue(DhizukuRequestIdentity.matchesVerifiedCaller(10001, "client", 10001, "client"))
        assertTrue(DhizukuRequestIdentity.matchesVerifiedCaller(-1, null, 10001, "client"))
        assertFalse(DhizukuRequestIdentity.matchesVerifiedCaller(10002, "client", 10001, "client"))
        assertFalse(DhizukuRequestIdentity.matchesVerifiedCaller(10001, "other", 10001, "client"))
        assertFalse(DhizukuRequestIdentity.matchesVerifiedCaller(10001, "client", null, null))
    }

    @Test fun unverifiedTargetsMustBeUniqueAndMatchInstalledPackage() {
        assertEquals("client", DhizukuRequestIdentity.unverifiedTarget(null, listOf("client")))
        assertNull(DhizukuRequestIdentity.unverifiedTarget("other", listOf("client")))
        assertNull(DhizukuRequestIdentity.unverifiedTarget(null, emptyList()))
        assertNull(DhizukuRequestIdentity.unverifiedTarget("client", listOf("client", "shared")))
    }
}

package moe.shizuku.manager.settings

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NetworkFirewallRuleTest {

    @Test
    fun restoresBlockedPackageAfterChainReset() {
        val connectivity = Connectivity()
        assertTrue(applyFirewallRule(PACKAGE_NAME, true, connectivity::run))
        assertTrue(connectivity.chainEnabled)
        assertTrue(connectivity.blocked)
    }

    @Test
    fun doesNotRewriteActiveBlock() {
        val connectivity = Connectivity(chainEnabled = true, blocked = true)
        assertTrue(applyFirewallRule(PACKAGE_NAME, true, connectivity::run))
        assertFalse(connectivity.commands.any { " set-" in it })
    }

    @Test
    fun detectsBlockThatAndroidDidNotApply() {
        val connectivity = Connectivity(allowRuleChange = false)
        assertFalse(applyFirewallRule(PACKAGE_NAME, true, connectivity::run))
        assertTrue(connectivity.chainEnabled)
        assertFalse(connectivity.blocked)
    }

    @Test
    fun removesSavedBlockWithoutEnablingDisabledChain() {
        val connectivity = Connectivity(blocked = true)
        assertTrue(applyFirewallRule(PACKAGE_NAME, false, connectivity::run))
        assertFalse(connectivity.chainEnabled)
        assertFalse(connectivity.blocked)
    }

    private class Connectivity(
        var chainEnabled: Boolean = false,
        var blocked: Boolean = false,
        private val allowRuleChange: Boolean = true
    ) {
        val commands = mutableListOf<String>()

        fun run(command: String): String? {
            commands += command
            return when (command) {
                "cmd connectivity get-chain3-enabled" ->
                    if (chainEnabled) "chain:enabled" else "chain:disabled"
                "cmd connectivity set-chain3-enabled true" -> {
                    chainEnabled = true
                    ""
                }
                "cmd connectivity get-package-networking-enabled $PACKAGE_NAME" ->
                    if (blocked) "$PACKAGE_NAME:deny" else "$PACKAGE_NAME:allow"
                "cmd connectivity set-package-networking-enabled false $PACKAGE_NAME" -> {
                    if (allowRuleChange) blocked = true
                    ""
                }
                "cmd connectivity set-package-networking-enabled true $PACKAGE_NAME" -> {
                    if (allowRuleChange) blocked = false
                    ""
                }
                else -> null
            }
        }
    }

    private companion object {
        const val PACKAGE_NAME = "com.example.app"
    }
}

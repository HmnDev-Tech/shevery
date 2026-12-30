package moe.shizuku.manager.accessibility

import android.accessibilityservice.AccessibilityServiceInfo
import android.app.Application
import android.content.ComponentName
import android.content.Context
import android.content.SharedPreferences
import android.content.pm.ResolveInfo
import android.content.pm.ServiceInfo
import android.provider.Settings
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkAll
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import moe.shizuku.manager.ShizukuSettings
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, application = Application::class)
class AccessibilityManagerRobolectricTest {

    private lateinit var baseContext: Context
    private lateinit var prefs: SharedPreferences
    private lateinit var systemManager: android.view.accessibility.AccessibilityManager
    private lateinit var context: Context

    private val svcA = ComponentName("com.example.a", "com.example.a.ServiceA")
    private val svcB = ComponentName("com.example.b", "com.example.b.ServiceB")
    private val svcOther = ComponentName("com.example.other", "com.example.other.ServiceOther")

    @Before
    fun setUp() {
        AccessibilityManager.resetRebindState()
        baseContext = RuntimeEnvironment.getApplication()
        prefs = baseContext.getSharedPreferences("accessibility_test_prefs", Context.MODE_PRIVATE)
        prefs.edit().clear().commit()

        mockkObject(ShizukuSettings)
        every { ShizukuSettings.getPreferences() } returns prefs

        systemManager = mockk(relaxed = true)
        every { systemManager.installedAccessibilityServiceList } returns listOf(
            serviceInfo(svcA),
            serviceInfo(svcB),
            serviceInfo(svcOther)
        )

        context = object : android.content.ContextWrapper(baseContext) {
            override fun getSystemService(name: String): Any? {
                return if (name == Context.ACCESSIBILITY_SERVICE) systemManager else super.getSystemService(name)
            }
        }
    }

    @After
    fun tearDown() {
        AccessibilityManager.resetRebindState()
        unmockkAll()
    }

    @Test
    fun missingPinnedServiceIsRestoredAndMasterFlagEnabled() = runTest {
        AccessibilityKeepAliveStore.addPinned(svcA.flattenToString())
        Settings.Secure.putString(baseContext.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES, "")
        Settings.Secure.putInt(baseContext.contentResolver, Settings.Secure.ACCESSIBILITY_ENABLED, 0)
        every { systemManager.getEnabledAccessibilityServiceList(any()) } returns emptyList()

        val restored = AccessibilityManager.restorePinnedServicesAsync(context, sleep = {})

        assertEquals(listOf(svcA.flattenToString()), restored)
        assertTrue(AccessibilityManager.getEnabledServices(context).contains(svcA))
        assertEquals(1, Settings.Secure.getInt(baseContext.contentResolver, Settings.Secure.ACCESSIBILITY_ENABLED))
    }

    @Test
    fun stuckPinnedServiceIsDisabledDelayedAndReEnabled() = runTest {
        AccessibilityKeepAliveStore.addPinned(svcA.flattenToString())
        Settings.Secure.putString(
            baseContext.contentResolver,
            Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
            svcA.flattenToString()
        )
        Settings.Secure.putInt(baseContext.contentResolver, Settings.Secure.ACCESSIBILITY_ENABLED, 0)
        every { systemManager.getEnabledAccessibilityServiceList(any()) } returns emptyList()

        var observedEnabledDuringDelay: Set<ComponentName>? = null
        var observedDelayMs: Long? = null

        val restored = AccessibilityManager.restorePinnedServicesAsync(
            context = context,
            rebindDelayMs = 500L,
            nowMs = { 10_000L },
            sleep = { delayMs ->
                observedDelayMs = delayMs
                observedEnabledDuringDelay = AccessibilityManager.getEnabledServices(context)
            }
        )

        assertEquals(500L, observedDelayMs)
        assertFalse(
            "Stuck service should be temporarily removed during rebind delay",
            observedEnabledDuringDelay!!.contains(svcA)
        )
        assertEquals(listOf(svcA.flattenToString()), restored)
        assertTrue(AccessibilityManager.getEnabledServices(context).contains(svcA))
        assertEquals(1, Settings.Secure.getInt(baseContext.contentResolver, Settings.Secure.ACCESSIBILITY_ENABLED))
    }

    @Test
    fun healthyPinnedServiceIsUntouched() = runTest {
        AccessibilityKeepAliveStore.addPinned(svcA.flattenToString())
        Settings.Secure.putString(
            baseContext.contentResolver,
            Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
            svcA.flattenToString()
        )
        Settings.Secure.putInt(baseContext.contentResolver, Settings.Secure.ACCESSIBILITY_ENABLED, 1)
        every { systemManager.getEnabledAccessibilityServiceList(any()) } returns listOf(serviceInfo(svcA))

        var slept = false
        val restored = AccessibilityManager.restorePinnedServicesAsync(
            context = context,
            sleep = { slept = true }
        )

        assertTrue(restored.isEmpty())
        assertFalse(slept)
    }

    @Test
    fun cooldownPreventsThrashingAndResetsOnceServiceRecovers() = runTest {
        AccessibilityKeepAliveStore.addPinned(svcA.flattenToString())
        Settings.Secure.putString(
            baseContext.contentResolver,
            Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
            svcA.flattenToString()
        )
        every { systemManager.getEnabledAccessibilityServiceList(any()) } returns emptyList()

        // First cycle runs at t = 1_000
        assertEquals(
            listOf(svcA.flattenToString()),
            AccessibilityManager.restorePinnedServicesAsync(context, nowMs = { 1_000L }, sleep = {})
        )
        // Inside cooldown window -> skipped
        assertTrue(
            AccessibilityManager.restorePinnedServicesAsync(
                context,
                nowMs = { 1_000L + AccessibilityManager.REBIND_COOLDOWN_MS - 1L },
                sleep = {}
            ).isEmpty()
        )
        // Service becomes active -> clears cooldown
        every { systemManager.getEnabledAccessibilityServiceList(any()) } returns listOf(serviceInfo(svcA))
        assertTrue(
            AccessibilityManager.restorePinnedServicesAsync(context, nowMs = { 2_000L }, sleep = {}).isEmpty()
        )
        // Crashes again shortly after -> recovers immediately
        every { systemManager.getEnabledAccessibilityServiceList(any()) } returns emptyList()
        assertEquals(
            listOf(svcA.flattenToString()),
            AccessibilityManager.restorePinnedServicesAsync(context, nowMs = { 3_000L }, sleep = {})
        )
    }

    @Test
    fun serviceUnpinnedDuringDelayIsNotReEnabled() = runTest {
        AccessibilityKeepAliveStore.addPinned(svcA.flattenToString())
        Settings.Secure.putString(
            baseContext.contentResolver,
            Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
            "${svcA.flattenToString()}:${svcOther.flattenToString()}"
        )
        every { systemManager.getEnabledAccessibilityServiceList(any()) } returns listOf(serviceInfo(svcOther))

        val restored = AccessibilityManager.restorePinnedServicesAsync(
            context = context,
            sleep = {
                AccessibilityKeepAliveStore.removePinned(svcA.flattenToString())
            }
        )

        assertTrue(restored.isEmpty())
        val finalEnabled = AccessibilityManager.getEnabledServices(context)
        assertFalse(finalEnabled.contains(svcA))
        assertTrue(finalEnabled.contains(svcOther))
    }

    @Test
    fun nonPinnedServiceEnabledDuringDelayIsPreserved() = runTest {
        AccessibilityKeepAliveStore.addPinned(svcA.flattenToString())
        Settings.Secure.putString(
            baseContext.contentResolver,
            Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
            svcA.flattenToString()
        )
        every { systemManager.getEnabledAccessibilityServiceList(any()) } returns emptyList()

        val restored = AccessibilityManager.restorePinnedServicesAsync(
            context = context,
            sleep = {
                Settings.Secure.putString(
                    baseContext.contentResolver,
                    Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
                    svcOther.flattenToString()
                )
            }
        )

        assertEquals(listOf(svcA.flattenToString()), restored)
        val finalEnabled = AccessibilityManager.getEnabledServices(context)
        assertTrue(finalEnabled.contains(svcA))
        assertTrue(finalEnabled.contains(svcOther))
    }

    @Test
    fun cancellationDuringDelayRestoresDisabledService() = runTest {
        AccessibilityKeepAliveStore.addPinned(svcA.flattenToString())
        Settings.Secure.putString(
            baseContext.contentResolver,
            Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
            svcA.flattenToString()
        )
        every { systemManager.getEnabledAccessibilityServiceList(any()) } returns emptyList()

        var cancelled = false
        try {
            AccessibilityManager.restorePinnedServicesAsync(
                context = context,
                sleep = { throw CancellationException("daemon stopped") }
            )
        } catch (_: CancellationException) {
            cancelled = true
        }

        assertTrue(cancelled)
        assertTrue(
            "Service must not remain disabled after cancellation",
            AccessibilityManager.getEnabledServices(context).contains(svcA)
        )
    }

    @Test
    fun queryActiveFailureFallsBackToMissingOnly() = runTest {
        AccessibilityKeepAliveStore.addPinned(svcA.flattenToString())
        AccessibilityKeepAliveStore.addPinned(svcB.flattenToString())
        Settings.Secure.putString(
            baseContext.contentResolver,
            Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
            svcA.flattenToString()
        )
        every { systemManager.getEnabledAccessibilityServiceList(any()) } throws SecurityException("boom")

        var slept = false
        val restored = AccessibilityManager.restorePinnedServicesAsync(
            context = context,
            sleep = { slept = true }
        )

        assertFalse(slept)
        assertEquals(listOf(svcB.flattenToString()), restored)
        val finalEnabled = AccessibilityManager.getEnabledServices(context)
        assertTrue(finalEnabled.contains(svcA))
        assertTrue(finalEnabled.contains(svcB))
    }

    private fun serviceInfo(cn: ComponentName): AccessibilityServiceInfo {
        val si = ServiceInfo().apply {
            packageName = cn.packageName
            name = cn.className
        }
        val ri = ResolveInfo().apply {
            serviceInfo = si
        }
        return mockk<AccessibilityServiceInfo>(relaxed = true).apply {
            every { resolveInfo } returns ri
        }
    }
}

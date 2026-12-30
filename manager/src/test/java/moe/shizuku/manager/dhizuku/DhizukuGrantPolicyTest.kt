package moe.shizuku.manager.dhizuku

import android.app.Application
import android.app.admin.DevicePolicyManager
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.content.pm.ProviderInfo
import com.rosan.dhizuku.aidl.IDhizuku
import moe.shizuku.manager.deviceowner.DeviceOwnerManager
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowBinder

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, application = Application::class)
class DhizukuGrantPolicyTest {
    @After fun clearGrants() {
        DhizukuAuthManager.clearAll(RuntimeEnvironment.getApplication())
        ShadowBinder.reset()
    }

    @Test fun onlyUnambiguousLegacyFullGrantSurvives() {
        val all = setOf("one", "two")
        assertTrue(DhizukuAuthManager.legacyGrantIsFull(all, all))
        assertFalse(DhizukuAuthManager.legacyGrantIsFull(setOf("one"), all))
        assertFalse(DhizukuAuthManager.legacyGrantIsFull(emptySet(), all))
        assertFalse(DhizukuAuthManager.legacyGrantIsFull(emptySet(), emptySet()))
    }

    @Test fun pausePersistsAndCanBeResumedWithoutOwner() {
        val context = RuntimeEnvironment.getApplication()
        DhizukuAuthManager.clearAll(context)
        assertFalse(DhizukuAuthManager.isPaused(context))
        DhizukuAuthManager.setPaused(context, true)
        assertTrue(DhizukuAuthManager.isPaused(context))
        assertFalse(DhizukuAuthManager.isAvailable(context))
        DhizukuAuthManager.setPaused(context, false)
        assertFalse(DhizukuAuthManager.isPaused(context))
        assertFalse(DhizukuAuthManager.isAvailable(context))
        DhizukuAuthManager.clearAll(context)
    }

    @Test fun pauseDeniesExistingBinderAndKeepsOnlyPersistentConsent() {
        val context = RuntimeEnvironment.getApplication()
        val dpm = DeviceOwnerManager.getDpm(context)
        val admin = DeviceOwnerManager.getAdminComponent(context)
        assertTrue(shadowOf(dpm).setDeviceOwner(admin))

        val persistentPackage = "test.dhizuku.persistent"
        val sessionPackage = "test.dhizuku.session"
        val persistentUid = 10_251
        val sessionUid = 10_252
        val pm = context.packageManager
        installClient(pm, persistentPackage, persistentUid, runtimeGranted = true)
        installClient(pm, sessionPackage, sessionUid)

        val scopes = listOf(DevicePolicyManager.DELEGATION_PACKAGE_ACCESS)
        dpm.setDelegatedScopes(admin, sessionPackage, scopes)
        assertEquals(PackageManager.PERMISSION_GRANTED, pm.checkPermission(permission, persistentPackage))
        assertTrue(DhizukuAuthManager.isAvailable(context))

        fun newProvider() = DhizukuProvider().apply {
            attachInfo(context, ProviderInfo().apply {
                authority = "test.dhizuku.provider"
            })
        }

        val provider = newProvider()
        val rawBinder = requireNotNull(provider.call("getBinder", null, null)?.getBinder("binder"))
        val binder = IDhizuku.Stub.asInterface(rawBinder)
        ShadowBinder.setCallingUid(persistentUid)
        assertFalse(binder.isPermissionGranted())
        assertEquals(scopes, dpm.getDelegatedScopes(admin, sessionPackage))
        ShadowBinder.setCallingUid(sessionUid)
        assertFalse(binder.isPermissionGranted())

        assertTrue(DhizukuAuthManager.grant(context, persistentUid, persistentPackage, onetime = false))
        assertTrue(DhizukuAuthManager.grant(context, sessionUid, sessionPackage, onetime = true))
        assertEquals(DevicePolicyManager.PERMISSION_GRANT_STATE_GRANTED, dpm.getPermissionGrantState(admin, persistentPackage, permission))
        assertEquals(DevicePolicyManager.PERMISSION_GRANT_STATE_DEFAULT, dpm.getPermissionGrantState(admin, sessionPackage, permission))
        assertTrue(binder.isPermissionGranted())
        ShadowBinder.setCallingUid(persistentUid)
        assertTrue(binder.isPermissionGranted())

        DhizukuAuthManager.setPaused(context, true)
        assertTrue(dpm.isDeviceOwnerApp(context.packageName))
        assertEquals(scopes, dpm.getDelegatedScopes(admin, sessionPackage))
        assertNull(provider.call("getBinder", null, null))
        assertNull(newProvider().call("getBinder", null, null))
        assertFalse(binder.isPermissionGranted())
        assertFalse(DhizukuAuthManager.grant(context, sessionUid, sessionPackage, onetime = true))

        DhizukuAuthManager.setPaused(context, false)
        assertNotNull(provider.call("getBinder", null, null))
        assertTrue(binder.isPermissionGranted())
        ShadowBinder.setCallingUid(sessionUid)
        assertFalse(binder.isPermissionGranted())
        ShadowBinder.setCallingUid(persistentUid)
        DhizukuAuthManager.revoke(context, persistentUid)
        assertFalse(binder.isPermissionGranted())
        assertEquals(DevicePolicyManager.PERMISSION_GRANT_STATE_DENIED, dpm.getPermissionGrantState(admin, persistentPackage, permission))
        assertTrue(dpm.setPermissionGrantState(admin, persistentPackage, permission, DevicePolicyManager.PERMISSION_GRANT_STATE_GRANTED))
        assertFalse(binder.isPermissionGranted())
    }

    @Test fun restoresLegacyPermissionForExistingPersistentConsent() {
        val context = RuntimeEnvironment.getApplication()
        val dpm = DeviceOwnerManager.getDpm(context)
        val admin = DeviceOwnerManager.getAdminComponent(context)
        assertTrue(shadowOf(dpm).setDeviceOwner(admin))
        val name = "test.dhizuku.upgrade"
        val uid = 10_253
        installClient(context.packageManager, name, uid)
        context.getSharedPreferences("dhizuku_permissions", 0).edit()
            .putString("full_api_uid_$uid", "$name:123").apply()

        assertTrue(DhizukuAuthManager.isGranted(context, uid))
        assertEquals(DevicePolicyManager.PERMISSION_GRANT_STATE_DEFAULT, dpm.getPermissionGrantState(admin, name, permission))
        DhizukuAuthManager.restoreLegacyRuntimePermission(context, uid, name)
        assertEquals(DevicePolicyManager.PERMISSION_GRANT_STATE_GRANTED, dpm.getPermissionGrantState(admin, name, permission))
    }

    @Test fun obsoleteConsentCannotChangeReplacementInstallPermission() {
        val context = RuntimeEnvironment.getApplication()
        val dpm = DeviceOwnerManager.getDpm(context)
        val admin = DeviceOwnerManager.getAdminComponent(context)
        assertTrue(shadowOf(dpm).setDeviceOwner(admin))
        val name = "test.dhizuku.reinstalled"
        val uid = 10_254
        installClient(context.packageManager, name, uid)
        context.getSharedPreferences("dhizuku_permissions", 0).edit()
            .putString("full_api_uid_$uid", "$name:100").apply()

        DhizukuAuthManager.restoreLegacyRuntimePermission(context, uid, name)
        assertFalse(DhizukuAuthManager.isGranted(context, uid))
        assertEquals(DevicePolicyManager.PERMISSION_GRANT_STATE_DEFAULT, dpm.getPermissionGrantState(admin, name, permission))
        DhizukuAuthManager.revoke(context, uid)
        assertEquals(DevicePolicyManager.PERMISSION_GRANT_STATE_DEFAULT, dpm.getPermissionGrantState(admin, name, permission))
    }

    @Test fun v2OnlyClientSkipsLegacyPermissionProjection() {
        val context = RuntimeEnvironment.getApplication()
        val dpm = DeviceOwnerManager.getDpm(context)
        val admin = DeviceOwnerManager.getAdminComponent(context)
        assertTrue(shadowOf(dpm).setDeviceOwner(admin))
        val name = "test.dhizuku.v2"
        val uid = 10_255
        installClient(context.packageManager, name, uid, requested = "${permission}_V2")

        assertTrue(DhizukuAuthManager.grant(context, uid, name, onetime = false))
        assertTrue(DhizukuAuthManager.isGranted(context, uid))
        assertEquals(DevicePolicyManager.PERMISSION_GRANT_STATE_DEFAULT, dpm.getPermissionGrantState(admin, name, permission))
        DhizukuAuthManager.revoke(context, uid)
        assertFalse(DhizukuAuthManager.isGranted(context, uid))
        assertEquals(DevicePolicyManager.PERMISSION_GRANT_STATE_DEFAULT, dpm.getPermissionGrantState(admin, name, permission))
    }

    private fun installClient(
        pm: PackageManager,
        name: String,
        uid: Int,
        requested: String = permission,
        runtimeGranted: Boolean = false,
    ) {
        shadowOf(pm).installPackage(PackageInfo().apply {
            packageName = name
            firstInstallTime = 123L
            applicationInfo = ApplicationInfo().apply {
                packageName = name
                this.uid = uid
            }
            requestedPermissions = arrayOf(requested)
            requestedPermissionsFlags = intArrayOf(if (runtimeGranted) PackageInfo.REQUESTED_PERMISSION_GRANTED else 0)
        })
        shadowOf(pm).setPackagesForUid(uid, name)
    }

    private val permission = "com.rosan.dhizuku.permission.API"
}

package moe.shizuku.manager.authorization

import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.Process
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.core.graphics.drawable.toBitmap
import com.rosan.dhizuku.aidl.IDhizukuRequestPermissionListener
import com.rosan.dhizuku.shared.DhizukuVariables
import kotlinx.coroutines.delay
import moe.shizuku.manager.Helps
import moe.shizuku.manager.R
import moe.shizuku.manager.guide.GuideTopic
import moe.shizuku.manager.guide.ShakeGuideHost
import moe.shizuku.manager.ShizukuSettings
import moe.shizuku.manager.app.AppActivity
import moe.shizuku.manager.compat.StubManager
import moe.shizuku.manager.deviceowner.DeviceOwnerManager
import moe.shizuku.manager.dhizuku.DhizukuAuthManager
import moe.shizuku.manager.security.AuthManager
import moe.shizuku.manager.security.SecuritySettings
import moe.shizuku.manager.ui.compose.ShizukuExpressiveTheme
import moe.shizuku.manager.ui.compose.htmlToPlainText
import moe.shizuku.manager.utils.CustomTabsHelper
import moe.shizuku.manager.utils.Logger.Companion.LOGGER
import rikka.shizuku.Shizuku
import rikka.shizuku.ShizukuApiConstants.REQUEST_PERMISSION_REPLY_ALLOWED
import rikka.shizuku.ShizukuApiConstants.REQUEST_PERMISSION_REPLY_IS_ONETIME
import rikka.shizuku.server.ServerConstants
import rikka.shizuku.server.ktx.workerHandler

class RequestPermissionActivity : AppActivity() {

    private fun setShizukuResult(requestUid: Int, requestPid: Int, requestCode: Int, allowed: Boolean, onetime: Boolean) {
        // Intent-originated requests carry no pid/requestCode. Do not drop the decision:
        // the server still updates the live client records and the UID flags.
        if ((requestPid == -1 || requestCode == -1) && !onetime && !allowed) return
        val data = Bundle()
        data.putBoolean(REQUEST_PERMISSION_REPLY_ALLOWED, allowed)
        data.putBoolean(REQUEST_PERMISSION_REPLY_IS_ONETIME, onetime)
        try {
            Shizuku.dispatchPermissionConfirmationResult(requestUid, requestPid, requestCode, data)
        } catch (e: Throwable) {
            LOGGER.e("dispatchPermissionConfirmationResult failed", e)
        }
    }

    private var serverRequest: Bundle? = null

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        serverRequest?.let { outState.putBundle(ServerConstants.EXTRA_PERMISSION_REQUEST_TOKEN, it) }
    }

    private fun launchedFromUid(): Int {
        return runCatching {
            android.app.Activity::class.java.getMethod("getLaunchedFromUid").invoke(this) as? Int
        }.getOrNull() ?: -1
    }

    private fun launchedFromPackage(): String? {
        return runCatching {
            android.app.Activity::class.java.getMethod("getLaunchedFromPackage").invoke(this) as? String
        }.getOrNull()
    }

    /**
     * Both forwarder stubs (moe.shizuku.privileged.api and com.rosan.dhizuku) are built
     * from this repository and signed with the manager key. Only those signed stubs may
     * relay a client UID/package, because the forwarder itself is the launch caller.
     */
    private fun isTrustedForwarder(packageName: String): Boolean {
        if (packageName != "moe.shizuku.privileged.api" && packageName != "com.rosan.dhizuku") {
            return false
        }
        return try {
            val api28 = Build.VERSION.SDK_INT >= Build.VERSION_CODES.P
            val flags = if (api28) {
                PackageManager.GET_SIGNING_CERTIFICATES
            } else {
                @Suppress("DEPRECATION")
                PackageManager.GET_SIGNATURES
            }
            val theirs = packageManager.getPackageInfo(packageName, flags)
            val ours = packageManager.getPackageInfo(this.packageName, flags)
            StubManager.supportsVerifiedPermissionRequests(theirs) &&
                signatureSet(theirs, api28).isNotEmpty() &&
                signatureSet(theirs, api28) == signatureSet(ours, api28)
        } catch (_: Throwable) {
            false
        }
    }

    private fun signatureSet(info: PackageInfo, api28: Boolean): Set<String> {
        val signatures = if (api28) {
            info.signingInfo?.apkContentsSigners
        } else {
            @Suppress("DEPRECATION")
            info.signatures
        }
        return signatures?.map { it.toCharsString() }?.toSet().orEmpty()
    }

    private var binderListener: Shizuku.OnBinderReceivedListener? = null
    private val timeoutRunnable = Runnable {
        binderListener?.let {
            Shizuku.removeBinderReceivedListener(it)
            binderListener = null
        }
        if (!isFinishing && !isDestroyed) {
            LOGGER.w("Binder not received within timeout for permission request")
            finish()
        }
    }

    override fun onDestroy() {
        binderListener?.let {
            Shizuku.removeBinderReceivedListener(it)
            binderListener = null
        }
        window?.decorView?.removeCallbacks(timeoutRunnable)
        super.onDestroy()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val tokenKey = ServerConstants.EXTRA_PERMISSION_REQUEST_TOKEN
        val requestToken = intent.getStringExtra(tokenKey)
        val registered = savedInstanceState?.getBundle(tokenKey) ?: PermissionRequests.consume(requestToken)
        serverRequest = registered

        val callerPackage = launchedFromPackage() ?: callingPackage
        val callerUid = launchedFromUid().takeIf { it >= 0 } ?: callerPackage?.let { pkg ->
            runCatching { packageManager.getPackageUid(pkg, 0) }.getOrNull()
        }
        val callerIsOwner = callerPackage?.let { pkg ->
            runCatching {
                val dpm = getSystemService(android.app.admin.DevicePolicyManager::class.java)
                dpm?.isDeviceOwnerApp(pkg) == true || dpm?.isProfileOwnerApp(pkg) == true
            }.getOrDefault(false)
        } ?: false
        val callerIsForwarder = callerPackage != null && isTrustedForwarder(callerPackage)
        val callerIsDhizuku = callerPackage == "com.rosan.dhizuku" &&
            (callerIsOwner || callerIsForwarder)
        val directDhizuku = registered == null && requestToken == null &&
            intent.action == "$packageName.action.REQUEST_DHIZUKU_PERMISSION"
        val verifiedDirectCaller = directDhizuku && callerUid != null && callerPackage != null &&
            runCatching { packageManager.getPackageUid(callerPackage, 0) == callerUid }.getOrDefault(false)
        val trustedCaller = callerUid != null && (
            callerUid == Process.myUid() || callerIsForwarder || callerIsDhizuku
        )
        if (registered == null && (requestToken != null || (!trustedCaller && !directDhizuku))) {
            LOGGER.w("Permission request has no authenticated sender")
            finish()
            return
        }

        val request = registered ?: intent.extras ?: Bundle()
        val bundles = listOfNotNull(request, if (registered == null) request.getBundle("bundle") else null)

        var uid = request.getInt("uid", -1)
        if (uid == -1) uid = request.getInt("client_uid", -1)
        if (uid == -1) uid = request.getInt(Intent.EXTRA_UID, -1)
        if (uid == -1) {
            val candidateKeys = listOf(
                DhizukuVariables.PARAM_CLIENT_UID,
                "client_uid",
                "clientUid",
                "uid",
                "EXTRA_CLIENT_UID",
                "extra_client_uid",
                Intent.EXTRA_UID
            )
            for (b in bundles) {
                for (key in candidateKeys) {
                    if (b.containsKey(key)) {
                        val v = b.get(key)
                        if (v is Int && v != -1) {
                            uid = v
                            break
                        }
                    }
                }
                if (uid != -1) break
            }
        }

        var callingPkg = request.getString("packageName")
            ?: request.getString("callingPackage")
            ?: request.getString("client_package_name")
            ?: request.getString("clientPackageName")

        if (callingPkg.isNullOrEmpty()) {
            val pkgKeys = listOf("packageName", "callingPackage", "client_package_name", "clientPackageName", "package_name")
            for (b in bundles) {
                for (key in pkgKeys) {
                    val p = b.getString(key)
                    if (!p.isNullOrEmpty()) {
                        callingPkg = p
                        break
                    }
                }
                if (!callingPkg.isNullOrEmpty()) break
            }
        }

        // A direct client may only request access for itself, not an identity in extras.
        val unverifiedDirectRequest = directDhizuku && !trustedCaller && !verifiedDirectCaller
        if (directDhizuku && !trustedCaller) {
            if (verifiedDirectCaller) {
                if (!DhizukuRequestIdentity.matchesVerifiedCaller(uid, callingPkg, callerUid, callerPackage)) {
                    finish()
                    return
                }
                uid = requireNotNull(callerUid)
                callingPkg = requireNotNull(callerPackage)
            } else {
                // API clients on Android 14+ do not necessarily share launch identity.
                // Treat the supplied UID as a proposed authorization target, never as
                // an authenticated caller. Only explicit user consent can grant it;
                // the Binder provider checks the actual calling UID on every operation.
                if (callerUid != null || callerPackage != null || uid < Process.FIRST_APPLICATION_UID) {
                    finish()
                    return
                }
                val candidates = packageManager.getPackagesForUid(uid).orEmpty()
                val target = DhizukuRequestIdentity.unverifiedTarget(callingPkg, candidates.toList())
                if (target == null) {
                    finish()
                    return
                }
                val targetInfo = runCatching {
                    packageManager.getPackageInfo(target, PackageManager.GET_PERMISSIONS)
                }.getOrNull()
                if (!DhizukuAuthManager.isClient(targetInfo)) {
                    finish()
                    return
                }
                callingPkg = target
            }
        }

        var dhizukuListener: IDhizukuRequestPermissionListener? = null
        val listenerKeys = listOf(
            DhizukuVariables.PARAM_CLIENT_REQUEST_PERMISSION_BINDER,
            "client_request_permission_binder",
            "request_permission_binder",
            "binder",
            "listener"
        )
        val callbackBundles = if (registered == null && (callerIsDhizuku || callerUid == Process.myUid() || directDhizuku)) {
            bundles
        } else emptyList()
        for (b in callbackBundles) {
            for (key in listenerKeys) {
                val binder = b.getBinder(key)
                if (binder != null) {
                    dhizukuListener = kotlin.runCatching {
                        IDhizukuRequestPermissionListener.Stub.asInterface(binder)
                    }.getOrNull()
                    if (dhizukuListener != null) break
                }
            }
            if (dhizukuListener != null) break
        }

        val pid = registered?.getInt("pid", -1) ?: -1
        val requestCode = registered?.getInt("requestCode", -1) ?: -1
        if (registered == null && (callingPkg.isNullOrEmpty() || runCatching {
                packageManager.getPackageUid(requireNotNull(callingPkg), 0)
            }.getOrDefault(-1) != uid)
        ) {
            LOGGER.w("Forwarded permission request has a mismatched client UID and package")
            finish()
            return
        }
        if (uid < 0) {
            finish()
            return
        }

        @Suppress("DEPRECATION")
        var ai = registered?.getParcelable<ApplicationInfo>("applicationInfo")
        if (ai == null && !callingPkg.isNullOrEmpty()) {
            ai = kotlin.runCatching {
                packageManager.getApplicationInfo(requireNotNull(callingPkg), 0)
            }.getOrNull()?.takeIf { it.uid == uid }
        }
        if (ai == null) {
            val pkg = packageManager.getPackagesForUid(uid)?.firstOrNull()
            if (pkg != null) {
                ai = kotlin.runCatching {
                    packageManager.getApplicationInfo(pkg, 0)
                }.getOrNull()
            }
        }

        if (ai == null) {
            ai = ApplicationInfo().apply {
                packageName = callingPkg ?: (packageManager.getPackagesForUid(uid)?.firstOrNull() ?: "uid_$uid")
                this.uid = uid
                name = packageName
            }
        }

        val isDhizuku = registered == null && (dhizukuListener != null || callerIsDhizuku || directDhizuku)
        val isOwner = DeviceOwnerManager.isOwner(this)

        if (isDhizuku && !DhizukuAuthManager.isAvailable(this)) {
            runCatching { dhizukuListener?.onRequestPermission(PackageManager.PERMISSION_DENIED) }
            setResult(RESULT_CANCELED)
            finish()
            return
        }

        if (directDhizuku && !trustedCaller && dhizukuListener == null) {
            finish()
            return
        }

        if (isDhizuku && !unverifiedDirectRequest && DhizukuAuthManager.isGranted(this, uid)) {
            LOGGER.i("UID $uid already granted Dhizuku permission, confirming immediately")
            try {
                dhizukuListener?.onRequestPermission(PackageManager.PERMISSION_GRANTED)
            } catch (_: Throwable) {}
            setResult(RESULT_OK)
            finish()
            return
        }

        if (isDhizuku) {
            if (DeviceOwnerManager.isDeviceOwnerWhitelistEnabled()) {
                val isGranted = DhizukuAuthManager.isGranted(this, uid)
                if (!isGranted || unverifiedDirectRequest) {
                    LOGGER.i("Strict whitelist mode: denying Dhizuku request from UID $uid")
                    try {
                        dhizukuListener?.onRequestPermission(PackageManager.PERMISSION_DENIED)
                    } catch (_: Throwable) {}
                    setResult(RESULT_CANCELED)
                    finish()
                    return
                }
            }
        } else {
            if (ShizukuSettings.isShizukuWhitelistEnabled()) {
                val isGranted = try {
                    AuthorizationManager.granted(ai.packageName, uid)
                } catch (_: Throwable) {
                    false
                }
                if (!isGranted) {
                    LOGGER.i("Strict whitelist mode: denying Shizuku request from ${ai.packageName} (UID $uid)")
                    setShizukuResult(uid, pid, requestCode, allowed = false, onetime = true)
                    setResult(RESULT_CANCELED)
                    finish()
                    return
                }
            }
        }

        if (isDhizuku || isOwner) {
            initUi(uid, pid, requestCode, ai, dhizukuListener, isDhizuku, unverifiedDirectRequest)
        } else if (Shizuku.pingBinder()) {
            initUi(uid, pid, requestCode, ai, dhizukuListener, isDhizuku, unverifiedDirectRequest)
        } else {
            val listener = object : Shizuku.OnBinderReceivedListener {
                override fun onBinderReceived() {
                    binderListener?.let { Shizuku.removeBinderReceivedListener(it) }
                    binderListener = null
                    window?.decorView?.removeCallbacks(timeoutRunnable)
                    runOnUiThread {
                        if (!isFinishing && !isDestroyed) {
                            initUi(uid, pid, requestCode, ai, dhizukuListener, isDhizuku, unverifiedDirectRequest)
                        }
                    }
                }
            }
            binderListener = listener
            Shizuku.addBinderReceivedListenerSticky(listener, workerHandler)
            window?.decorView?.postDelayed(timeoutRunnable, 5000)
        }
    }

    private fun initUi(
        uid: Int,
        pid: Int,
        requestCode: Int,
        ai: ApplicationInfo,
        dhizukuListener: IDhizukuRequestPermissionListener?,
        isDhizuku: Boolean,
        unverifiedDirectRequest: Boolean
    ) {

        val pm = packageManager
        val dhizukuInstallTime = if (isDhizuku) runCatching {
            pm.getPackageInfo(ai.packageName, 0).firstInstallTime
        }.getOrNull() else null
        val label = try {
            ai.loadLabel(pm).takeIf { !it.isNullOrBlank() } ?: (ai.packageName ?: "UID $uid")
        } catch (_: Exception) {
            ai.packageName ?: "UID $uid"
        }
        val appBitmap = try {
            ai.loadIcon(pm).toBitmap(width = 120, height = 120).asImageBitmap()
        } catch (_: Exception) {
            null
        }

        val sheveryBitmap = try {
            packageManager.getApplicationIcon(packageName).toBitmap(width = 120, height = 120).asImageBitmap()
        } catch (_: Exception) {
            null
        }

        setContent {
            ShizukuExpressiveTheme {
                var secondsRemaining by remember { mutableIntStateOf(if (isDhizuku) 12 else 20) }
                var isAuthenticating by remember { mutableStateOf(false) }
                var completed by remember { mutableStateOf(false) }

                fun denyPermission() {
                    if (completed) return
                    completed = true
                    if (isDhizuku) {
                        // Denying a new full-API request must not erase existing native scopes.
                        try {
                            dhizukuListener?.onRequestPermission(PackageManager.PERMISSION_DENIED)
                        } catch (_: Throwable) {}
                    } else {
                        setShizukuResult(uid, pid, requestCode, allowed = false, onetime = true)
                    }
                    setResult(RESULT_CANCELED)
                    finish()
                }

                LaunchedEffect(isAuthenticating) {
                    if (!isAuthenticating || isDhizuku) {
                        while (secondsRemaining > 0) {
                            delay(1000L)
                            secondsRemaining--
                        }
                        denyPermission()
                    }
                }

                fun confirmPermission(onetime: Boolean) {
                    fun proceed() {
                        if (completed || isFinishing || isDestroyed) return
                        completed = true
                        if (isDhizuku) {
                            val currentInstallTime = runCatching { pm.getPackageInfo(ai.packageName, 0).firstInstallTime }.getOrNull()
                            val granted = DhizukuAuthManager.isAvailable(this@RequestPermissionActivity) &&
                                dhizukuInstallTime != null && dhizukuInstallTime == currentInstallTime &&
                                DhizukuAuthManager.grant(this@RequestPermissionActivity, uid, ai.packageName, onetime)
                            if (!granted) {
                                runCatching { dhizukuListener?.onRequestPermission(PackageManager.PERMISSION_DENIED) }
                                setResult(RESULT_CANCELED)
                                finish()
                                return
                            }
                            try {
                                dhizukuListener?.onRequestPermission(PackageManager.PERMISSION_GRANTED)
                            } catch (_: Throwable) {}
                        } else {
                            if (onetime) {
                                AuthorizationManager.markOneTime(uid, true)
                            } else {
                                AuthorizationManager.grant(ai.packageName, uid)
                            }
                            setShizukuResult(uid, pid, requestCode, allowed = true, onetime = onetime)
                        }
                        setResult(RESULT_OK)
                        finish()
                    }

                    if (SecuritySettings.isActionProtected(SecuritySettings.ProtectedAction.PERMISSIONS) ||
                        (isDhizuku && SecuritySettings.isActionProtected(SecuritySettings.ProtectedAction.DEVICE_OWNER))) {
                        isAuthenticating = true
                        AuthManager.authenticate(
                            activity = this@RequestPermissionActivity,
                            title = getString(R.string.security_auth_prompt_title),
                            subtitle = getString(R.string.security_action_permissions),
                            onResult = { authenticated ->
                                isAuthenticating = false
                                if (authenticated) {
                                    proceed()
                                }
                            }
                        )
                    } else {
                        proceed()
                    }
                }

                BackHandler {
                    if (!isAuthenticating) {
                        denyPermission()
                    }
                }

                AlertDialog(
                    onDismissRequest = {
                        if (!isAuthenticating) {
                            denyPermission()
                        }
                    },
                    icon = {
                        // Requesting app icon and Shevery icon linked together
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = 4.dp),
                            horizontalArrangement = Arrangement.Center,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Surface(
                                shape = RoundedCornerShape(16.dp),
                                color = MaterialTheme.colorScheme.surfaceVariant,
                                tonalElevation = 2.dp,
                                modifier = Modifier.size(54.dp)
                            ) {
                                if (appBitmap != null) {
                                    Image(
                                        bitmap = appBitmap,
                                        contentDescription = label.toString(),
                                        modifier = Modifier
                                            .fillMaxSize()
                                            .padding(6.dp)
                                    )
                                } else {
                                    Icon(
                                        painter = painterResource(R.drawable.ic_system_icon),
                                        contentDescription = null,
                                        modifier = Modifier
                                            .fillMaxSize()
                                            .padding(12.dp),
                                        tint = MaterialTheme.colorScheme.primary
                                    )
                                }
                            }

                            Box(
                                modifier = Modifier
                                    .padding(horizontal = 14.dp)
                                    .size(34.dp)
                                    .background(
                                        color = MaterialTheme.colorScheme.primaryContainer,
                                        shape = CircleShape
                                    ),
                                contentAlignment = Alignment.Center
                            ) {
                                Icon(
                                    painter = painterResource(R.drawable.ic_baseline_link_24),
                                    contentDescription = "Link",
                                    modifier = Modifier.size(20.dp),
                                    tint = MaterialTheme.colorScheme.onPrimaryContainer
                                )
                            }

                            Surface(
                                shape = RoundedCornerShape(16.dp),
                                color = MaterialTheme.colorScheme.surfaceVariant,
                                tonalElevation = 2.dp,
                                modifier = Modifier.size(54.dp)
                            ) {
                                if (sheveryBitmap != null) {
                                    Image(
                                        bitmap = sheveryBitmap,
                                        contentDescription = stringResource(R.string.app_name),
                                        modifier = Modifier
                                            .fillMaxSize()
                                            .padding(6.dp)
                                    )
                                } else {
                                    Icon(
                                        painter = painterResource(R.drawable.ic_system_icon),
                                        contentDescription = stringResource(R.string.app_name),
                                        modifier = Modifier
                                            .fillMaxSize()
                                            .padding(12.dp),
                                        tint = MaterialTheme.colorScheme.primary
                                    )
                                }
                            }
                        }
                    },
                    title = {
                        Text(
                            text = label.toString(),
                            style = MaterialTheme.typography.headlineSmall,
                            fontWeight = FontWeight.Bold,
                            textAlign = TextAlign.Center,
                            modifier = Modifier.fillMaxWidth()
                        )
                    },
                    text = {
                        ShakeGuideHost(GuideTopic.AUTHORIZATION)
                        val scopeDesc = if (isDhizuku) {
                            stringResource(R.string.dhizuku_permission_group_description)
                        } else {
                            stringResource(R.string.permission_group_description)
                        }

                        Text(
                            text = htmlToPlainText(
                                getString(
                                    R.string.permission_warning_template,
                                    label,
                                    scopeDesc
                                )
                            ) + (if (isDhizuku) "\n\n" + stringResource(R.string.dhizuku_full_access_warning) else "") +
                                (if (unverifiedDirectRequest) "\n\n" +
                                    stringResource(R.string.dhizuku_unverified_request, ai.packageName) else ""),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            textAlign = TextAlign.Center,
                            modifier = Modifier.fillMaxWidth()
                        )
                    },
                    confirmButton = {
                        Column(
                            modifier = Modifier.fillMaxWidth(),
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Button(
                                onClick = { confirmPermission(onetime = false) },
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Text(stringResource(R.string.grant_dialog_button_allow_always))
                            }
                            FilledTonalButton(
                                onClick = { confirmPermission(onetime = true) },
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Text(stringResource(R.string.grant_dialog_button_allow_once))
                            }
                            OutlinedButton(
                                onClick = { denyPermission() },
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Text("${stringResource(R.string.grant_dialog_button_deny)} (${secondsRemaining}s)")
                            }
                        }
                    },
                    dismissButton = null,
                    containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                    shape = MaterialTheme.shapes.extraLarge
                )
            }
        }
    }
}

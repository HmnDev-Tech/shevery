package moe.shizuku.manager.module.update

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageInstaller
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.os.Build
import android.os.Process
import androidx.core.content.ContextCompat
import java.io.Closeable
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Installs an update signed by the current app's key using Android's confirmation flow. */
object AppUpdateInstaller {

    private const val ACTION_INSTALL_STATUS = "moe.shizuku.manager.action.APP_UPDATE_INSTALL_STATUS"
    private const val INSTALL_TIMEOUT_MINUTES = 5L

    sealed interface Result {
        /** Android is waiting for the user to confirm the committed session. */
        data class UserActionRequired(val sessionId: Int, val confirmIntent: Intent): Result
        /** The install finished without further user action. */
        data class Success(val statusCode: Int): Result
        /** Session failed or timed out; caller should offer the browser fallback. */
        data class Failed(val statusCode: Int?, val message: String): Result
    }

    suspend fun install(context: Context, apkFile: File): Result = withContext(Dispatchers.IO) {
        val appContext = context.applicationContext ?: context
        val pm = appContext.packageManager
        if (!isSignedUpdate(appContext, apkFile)) {
            return@withContext Result.Failed(
                null,
                "Update APK is not signed by the key that signed the installed app."
            )
        }
        val installer = pm.packageInstaller
        var createdSessionId: Int? = null
        var keepSession = false
        try {
            val params = PackageInstaller.SessionParams(
                PackageInstaller.SessionParams.MODE_FULL_INSTALL,
            ).apply {
                setOriginatingUid(Process.myUid())
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                    setRequestUpdateOwnership(true)
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_REQUIRED)
                }
            }
            val sessionId = installer.createSession(params)
            createdSessionId = sessionId
            val result = installer.openSession(sessionId).use { session ->
                apkFile.inputStream().use { input ->
                    session.openWrite("base.apk", 0, apkFile.length()).use { output ->
                        input.copyTo(output, 64 * 1024)
                        session.fsync(output)
                    }
                }
                awaitStatus(appContext, sessionId) {
                    session.commit(commitIntent(appContext, sessionId).intentSender)
                }
            }
            keepSession = result is Result.UserActionRequired || result is Result.Success
            result
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.Failed(null, e.message ?: e.javaClass.simpleName)
        } finally {
            if (!keepSession) {
                createdSessionId?.let { runCatching { installer.abandonSession(it) } }
            }
        }
    }

    internal fun isSignedUpdate(context: Context, apkFile: File): Boolean {
        if (!apkFile.isFile || apkFile.length() == 0L) return false
        val pm = context.packageManager
        val installedPackage = context.packageName
        return try {
            val api28 = Build.VERSION.SDK_INT >= Build.VERSION_CODES.P
            val flags = if (api28) {
                PackageManager.GET_SIGNING_CERTIFICATES
            } else {
                @Suppress("DEPRECATION")
                PackageManager.GET_SIGNATURES
            }
            val archive = pm.getPackageArchiveInfo(apkFile.absolutePath, flags) ?: return false
            if (archive.packageName != installedPackage) return false
            val installed = pm.getPackageInfo(installedPackage, flags)
            val expected = signatureSet(installed, api28)
            val actual = signatureSet(archive, api28)
            expected.isNotEmpty() && expected == actual
        } catch (_: Exception) {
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

    /** The broadcast is targeted at our own package so no other receiver can race us. */
    private fun commitIntent(context: Context, sessionId: Int): PendingIntent {
        val intent = Intent(ACTION_INSTALL_STATUS).setPackage(context.packageName)
        return PendingIntent.getBroadcast(
            context,
            sessionId,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE
        )
    }

    private suspend fun awaitStatus(context: Context, sessionId: Int, commit: () -> Unit): Result =
        withContext(Dispatchers.Main.immediate) {
            InstallStatusAwaiter.await<Result>(
                INSTALL_TIMEOUT_MINUTES * 60 * 1000,
                register = { complete -> registerStatus(context, sessionId, complete) },
                commit = { withContext(Dispatchers.IO) { commit() } }
            ) ?: Result.Failed(null, "Install status timed out")
        }

    private fun registerStatus(context: Context, sessionId: Int, complete: (Result) -> Unit): Closeable {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context?, intent: Intent?) {
                if (intent?.action != ACTION_INSTALL_STATUS) return
                if (intent.getIntExtra(PackageInstaller.EXTRA_SESSION_ID, -1) != sessionId) return
                val status = intent.getIntExtra(
                    PackageInstaller.EXTRA_STATUS,
                    PackageInstaller.STATUS_FAILURE
                )
                val result = when (status) {
                    PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                        val confirm = confirmIntent(intent)
                        if (confirm != null) Result.UserActionRequired(sessionId, confirm)
                        else Result.Failed(status, "Missing installation confirmation")
                    }
                    PackageInstaller.STATUS_SUCCESS -> Result.Success(status)
                    else -> {
                        val msg = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE)
                        Result.Failed(status, msg ?: "install_status_$status")
                    }
                }
                complete(result)
            }
        }
        val filter = IntentFilter(ACTION_INSTALL_STATUS)
        ContextCompat.registerReceiver(context, receiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
        return Closeable { runCatching { context.unregisterReceiver(receiver) } }
    }

    private fun confirmIntent(intent: Intent): Intent? {
            // The pre-populated user-action intent rides in Intent.EXTRA_INTENT (CommonsWare
            // documents this): EXTRA_STATUS_PENDING_USER_ACTION has never been public SDK.
            // getParcelableExtra(String, Class) requires API 33; the deprecated single-arg
            // overload must be used below (same guard as StubManager).
            return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                intent.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java)
            } else {
                @Suppress("DEPRECATION")
                intent.getParcelableExtra(Intent.EXTRA_INTENT)
            }
        }
}

@file:OptIn(androidx.compose.material3.ExperimentalMaterial3ExpressiveApi::class)

package moe.shizuku.manager.starter

import android.content.Context
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import android.util.Log
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.size
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.LoadingIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import com.topjohnwu.superuser.CallbackList
import com.topjohnwu.superuser.Shell
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import moe.shizuku.manager.AppConstants.EXTRA
import moe.shizuku.manager.R
import moe.shizuku.manager.guide.GuideTopic
import moe.shizuku.manager.guide.ShakeGuideHost
import moe.shizuku.manager.ShizukuSettings
import moe.shizuku.manager.adb.AdbArm
import moe.shizuku.manager.adb.AdbStarter
import moe.shizuku.manager.adb.AdbKeyException
import moe.shizuku.manager.app.AppActivity
import moe.shizuku.manager.service.WatchdogManager
import moe.shizuku.manager.utils.ShizukuStateMachine
import moe.shizuku.manager.ui.compose.ExpressiveCard
import moe.shizuku.manager.ui.compose.HtmlText
import moe.shizuku.manager.ui.compose.MonospaceLog
import moe.shizuku.manager.ui.compose.ShizukuExpressiveTheme
import moe.shizuku.manager.ui.compose.ShizukuLazyScaffold
import rikka.lifecycle.viewModels
import rikka.shizuku.Shizuku
import java.lang.ref.WeakReference
import java.net.ConnectException
import java.security.GeneralSecurityException
import kotlin.coroutines.resume
import javax.net.ssl.SSLProtocolException

private class NotRootedException : Exception()

class StarterActivity : AppActivity() {

    private val startedWithRoot by lazy { intent.getBooleanExtra(EXTRA_IS_ROOT, true) }

    private val viewModel by viewModels {
        StarterViewModel(
            this,
            startedWithRoot,
            intent.getStringExtra(EXTRA_HOST),
            intent.getIntExtra(EXTRA_PORT, 0)
        )
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WatchdogManager.isStarterActive = true

        setContent {
            val state by viewModel.state.collectAsStateWithLifecycle()
            val failed = state.phase == StarterLaunch.Phase.FAILED
            val isServiceStarted = state.phase == StarterLaunch.Phase.STARTED

            var errorDialogRes by rememberSaveable { mutableStateOf<Int?>(null) }

            LaunchedEffect(state.closeAtMillis) {
                state.closeAtMillis?.let { closeAt ->
                    delay((closeAt - SystemClock.elapsedRealtime()).coerceAtLeast(0L))
                    if (!isFinishing) finish()
                }
            }

            LaunchedEffect(state.error) {
                val msg = when (state.error) {
                    is AdbKeyException -> R.string.adb_error_key_store
                    is NotRootedException -> R.string.start_with_root_failed
                    is ConnectException -> R.string.cannot_connect_port
                    is SSLProtocolException -> R.string.adb_pair_required
                    else -> null
                }
                if (msg != null) {
                    errorDialogRes = msg
                }
            }

            ShizukuExpressiveTheme {
                ShakeGuideHost(GuideTopic.STARTUP)
                ShizukuLazyScaffold(
                    title = stringResource(R.string.starter),
                    onNavigateUp = { finish() },
                    navigationIcon = R.drawable.ic_close_24,
                    navigationContentDescription = R.string.accessibility_close
                ) {
                    item {
                        ExpressiveCard(
                            icon = when {
                                startedWithRoot -> R.drawable.ic_root_24dp
                                else -> R.drawable.ic_adb_24dp
                            },
                            title = when {
                                startedWithRoot -> HtmlText(R.string.home_root_title)
                                else -> HtmlText(R.string.home_wireless_adb_title)
                            },
                            body = if (failed) {
                                stringResource(R.string.notification_service_start_failed)
                            } else if (isServiceStarted) {
                                stringResource(R.string.home_status_service_is_running, stringResource(R.string.app_name))
                            } else {
                                ""
                            },
                            danger = failed
                        ) {
                            if (!failed && !isServiceStarted) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    LoadingIndicator(modifier = Modifier.size(18.dp))
                                    Text(
                                        text = stringResource(R.string.notification_service_starting),
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                            }
                        }
                    }
                    item {
                        MonospaceLog(
                            text = state.output.ifBlank { stringResource(R.string.starting_root_shell) }
                        )
                    }
                }

                errorDialogRes?.let { messageRes ->
                    AlertDialog(
                        onDismissRequest = { errorDialogRes = null },
                        text = {
                            Text(
                                text = stringResource(messageRes),
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        },
                        confirmButton = {
                            Button(onClick = { errorDialogRes = null }) {
                                Text(stringResource(android.R.string.ok))
                            }
                        },
                        containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                        shape = MaterialTheme.shapes.extraLarge
                    )
                }
            }
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        WatchdogManager.isStarterActive = false
    }

    companion object {

        @Volatile
        private var wirelessSession: WeakReference<android.os.IBinder>? = null

        internal fun recordWirelessSession() {
            wirelessSession = Shizuku.getBinder()?.let { WeakReference(it) }
        }

        internal fun isWirelessSession(binder: android.os.IBinder?): Boolean =
            binder != null && binder === wirelessSession?.get()

        const val EXTRA_IS_ROOT = "$EXTRA.IS_ROOT"
        const val EXTRA_HOST = "$EXTRA.HOST"
        const val EXTRA_PORT = "$EXTRA.PORT"
    }
}

private class StarterViewModel(
    context: Context,
    private val root: Boolean,
    host: String?,
    port: Int,
) : androidx.lifecycle.ViewModel() {

    private val appContext = context.applicationContext
    private val launch = StarterLaunch(SystemClock::elapsedRealtime)
    val state = launch.state

    init {
        // Arm adbd once for this launch: WRITE_SECURE_SETTINGS or Device Owner.
        AdbArm.arm(appContext)
        prewarmManagerProvider()
        viewModelScope.launch(Dispatchers.IO) {
            launch.run(
                operation = {
                    if (root) {
                        startRoot()
                    } else {
                        startAdb(requireNotNull(host), port)
                    }
                },
                onStarted = {
                    if (!root) StarterActivity.recordWirelessSession()
                    WatchdogManager.clearUserStopRequest(appContext)
                },
                onFailed = { error ->
                    ShizukuStateMachine.onStartFailed()
                    if (error !is NotRootedException && error !is AdbKeyException) {
                        Log.e("Shizuku", "Interactive starter failed", error)
                        launch.appendLine(Log.getStackTraceString(error))
                    }
                },
            )
        }
    }

    private fun prewarmManagerProvider() {
        runCatching {
            val uri = Uri.parse("content://${appContext.packageName}.shizuku")
            appContext.contentResolver.getType(uri)
        }
    }

    private suspend fun startRoot() {
        launch.appendLine("Starting with root...\n")
        if (!Shell.getShell().isRoot) {
            Shell.getCachedShell()?.close()
            launch.appendLine("\nCan't open root shell, try again...")
            if (!Shell.getShell().isRoot) {
                launch.appendLine("\nStill not :(")
                throw NotRootedException()
            }
        }

        ShizukuSettings.setLastLaunchMode(ShizukuSettings.LaunchMethod.ROOT)
        ShizukuStateMachine.onStartRequested()
        launch.waitForRootLaunch(
            runCommand = {
                suspendCancellableCoroutine { continuation ->
                    Shell.cmd(Starter.internalCommand).to(object : CallbackList<String?>() {
                        override fun onAddElement(s: String?) {
                            launch.appendLine(s.orEmpty())
                        }
                    }).submit { continuation.resume(it.code) }
                }
            },
            awaitBinder = {
                prewarmManagerProvider()
                ShizukuStateMachine.awaitRunning(12_000L) || Shizuku.pingBinder()
            },
        )
    }

    private suspend fun startAdb(host: String, port: Int) {
        launch.appendLine("Starting with wireless adb in port $port...\n")
        ShizukuStateMachine.onStartRequested()
        try {
            // AdbStarter already waits for the new Binder via AdbLaunchCoordinator.
            AdbStarter.start(
                host, port, context = appContext, force = true,
                listener = { launch.appendOutput(String(it)) },
                log = launch::appendLine,
            )
        } catch (error: GeneralSecurityException) {
            throw AdbKeyException(error)
        }
    }
}

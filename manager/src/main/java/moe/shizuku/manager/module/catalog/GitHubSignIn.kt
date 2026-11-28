package moe.shizuku.manager.module.catalog

import android.content.ClipData
import android.content.ClipboardManager
import android.os.SystemClock
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import moe.shizuku.manager.BuildConfig
import moe.shizuku.manager.R
import moe.shizuku.manager.ui.compose.GroupDivider
import moe.shizuku.manager.ui.compose.SettingsGroup
import moe.shizuku.manager.ui.compose.SettingsRow
import okhttp3.FormBody
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit

private object GitHubSignIn {
    const val DEVICE_URL = "https://github.com/login/device"
    val configured: Boolean get() = BuildConfig.GITHUB_OAUTH_CLIENT_ID.isNotBlank()
    private val http = OkHttpClient.Builder()
        .followRedirects(false).callTimeout(15, TimeUnit.SECONDS).build()

    data class Challenge(
        val deviceCode: String,
        val userCode: String,
        val intervalMs: Long,
        val deadline: Long,
    )

    class Session(val token: String, val login: String, val expiresAt: Long?)

    class Denied : IOException()
    class Expired : IOException()

    suspend fun start(): Challenge {
        val result = post("https://github.com/login/device/code", FormBody.Builder()
            .add("client_id", BuildConfig.GITHUB_OAUTH_CLIENT_ID).build())
        val expiresIn = result.getLong("expires_in").coerceIn(1, 1800)
        return Challenge(
            result.getString("device_code"),
            result.getString("user_code"),
            result.getLong("interval").coerceAtLeast(1) * 1000,
            SystemClock.elapsedRealtime() + expiresIn * 1000,
        )
    }

    suspend fun complete(challenge: Challenge): Session {
        val form = FormBody.Builder().add("client_id", BuildConfig.GITHUB_OAUTH_CLIENT_ID)
            .add("device_code", challenge.deviceCode)
            .add("grant_type", "urn:ietf:params:oauth:grant-type:device_code").build()
        var interval = challenge.intervalMs
        while (SystemClock.elapsedRealtime() + interval < challenge.deadline) {
            delay(interval)
            val result = post("https://github.com/login/oauth/access_token", form)
            when (result.optString("error")) {
                "authorization_pending" -> continue
                "slow_down" -> interval += 5000
                "access_denied" -> throw Denied()
                "expired_token" -> throw Expired()
                "" -> {
                    val token = result.getString("access_token")
                    check(token.isNotBlank() && result.optString("scope").isBlank())
                    val expiresAt = result.optLong("expires_in").takeIf { it in 1..86400 }
                        ?.let { System.currentTimeMillis() + it * 1000 }
                    val user = request(Request.Builder().url("https://api.github.com/user")
                        .header("Authorization", "Bearer $token").build())
                    return Session(token, user.getString("login"), expiresAt)
                }
                else -> throw IOException("GitHub authorization failed")
            }
        }
        throw Expired()
    }

    private suspend fun post(url: String, form: FormBody): JSONObject =
        request(Request.Builder().url(url).post(form).build())

    private suspend fun request(request: Request): JSONObject = withContext(Dispatchers.IO) {
        http.newCall(request.newBuilder().header("Accept", "application/json").build()).execute().use {
            if (!it.isSuccessful) throw IOException("GitHub returned HTTP ${it.code}")
            JSONObject(it.body?.string().orEmpty())
        }
    }
}

@Composable
internal fun GitHubSignInDialog(onDismiss: () -> Unit, onConnected: () -> Unit) {
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val browser = LocalUriHandler.current
    var challenge by remember { mutableStateOf<GitHubSignIn.Challenge?>(null) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<Int?>(null) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.github_sign_in)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                val code = challenge?.userCode
                Text(stringResource(when {
                    !GitHubSignIn.configured -> R.string.github_oauth_unavailable
                    code != null -> R.string.github_oauth_browser_instructions
                    else -> R.string.github_oauth_description
                }))
                if (code != null) {
                    Text(code)
                    TextButton(onClick = {
                        context.getSystemService(ClipboardManager::class.java)
                            ?.setPrimaryClip(ClipData.newPlainText("GitHub", code))
                    }) { Text(stringResource(R.string.github_oauth_copy_code)) }
                }
                error?.let { Text(stringResource(it)) }
            }
        },
        confirmButton = {
            if (challenge != null) {
                TextButton(onClick = {
                    try {
                        browser.openUri(GitHubSignIn.DEVICE_URL)
                    } catch (_: Exception) {
                        error = R.string.github_oauth_failed
                    }
                }) { Text(stringResource(R.string.github_oauth_open_browser)) }
            } else {
                TextButton(
                    enabled = GitHubSignIn.configured && !busy,
                    onClick = {
                        busy = true
                        error = null
                        scope.launch {
                            try {
                                val pending = GitHubSignIn.start()
                                challenge = pending
                                val session = GitHubSignIn.complete(pending)
                                withContext(Dispatchers.IO) {
                                    TokenStore.setOAuthToken(context, session.token, session.login, session.expiresAt)
                                }
                                onConnected()
                            } catch (e: CancellationException) {
                                throw e
                            } catch (_: GitHubSignIn.Denied) {
                                error = R.string.github_oauth_denied
                            } catch (_: GitHubSignIn.Expired) {
                                error = R.string.github_oauth_expired
                            } catch (_: Exception) {
                                error = R.string.github_oauth_failed
                            } finally {
                                busy = false
                                challenge = null
                            }
                        }
                    }
                ) { Text(stringResource(R.string.github_oauth_get_code)) }
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(android.R.string.cancel)) } }
    )
}

@Composable
internal fun GitHubAccountSettings() {
    val context = LocalContext.current
    var connected by remember { mutableStateOf(!TokenStore.getToken(context).isNullOrBlank()) }
    var login by remember { mutableStateOf(TokenStore.getLogin(context)) }
    var showDialog by remember { mutableStateOf(false) }

    SettingsGroup(title = "GitHub") {
        SettingsRow(
            icon = R.drawable.ic_baseline_link_24,
            title = stringResource(R.string.github_sign_in),
            summary = login.takeIf { connected } ?: stringResource(
                if (connected) R.string.github_oauth_legacy else R.string.github_oauth_description
            ),
            onClick = { showDialog = true }
        )
        if (connected || login != null) {
            GroupDivider()
            SettingsRow(
                icon = R.drawable.ic_close_24,
                title = stringResource(R.string.github_oauth_disconnect),
                summary = stringResource(R.string.github_oauth_disconnect_description),
                onClick = {
                    TokenStore.clearToken(context)
                    connected = false
                    login = null
                }
            )
        }
    }

    if (showDialog) {
        GitHubSignInDialog(
            onDismiss = { showDialog = false },
            onConnected = {
                connected = !TokenStore.getToken(context).isNullOrBlank()
                login = TokenStore.getLogin(context)
                showDialog = false
            }
        )
    }
}

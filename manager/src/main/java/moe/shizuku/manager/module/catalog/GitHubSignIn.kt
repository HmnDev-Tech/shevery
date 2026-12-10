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

internal object GitHubSignIn {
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

    class Credentials(
        val accessToken: String,
        val expiresAt: Long?,
        val refreshToken: String?,
        val refreshExpiresAt: Long?,
    )

    class Session(val credentials: Credentials, val login: String)

    private fun credentials(result: JSONObject): Credentials {
        val token = result.getString("access_token")
        check(token.isNotBlank() && result.optString("scope").isBlank())
        val now = System.currentTimeMillis()
        return Credentials(
            token,
            result.optLong("expires_in").takeIf { it > 0 }?.let { now + it * 1000 },
            result.optString("refresh_token").takeIf { it.isNotBlank() },
            result.optLong("refresh_token_expires_in").takeIf { it > 0 }?.let { now + it * 1000 },
        )
    }

    suspend fun refresh(clientId: String, refreshToken: String): Credentials? {
        val form = FormBody.Builder()
            .add("client_id", clientId)
            .add("grant_type", "refresh_token")
            .add("refresh_token", refreshToken)
            .build()
        val result = post("https://github.com/login/oauth/access_token", form)
        return when (result.optString("error")) {
            "bad_refresh_token" -> null
            "" -> credentials(result).also {
                check(it.refreshToken != null && it.expiresAt != null)
            }
            else -> throw IOException("GitHub could not renew the session")
        }
    }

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
                    val credentials = credentials(result)
                    val user = request(Request.Builder().url("https://api.github.com/user")
                        .header("Authorization", "Bearer ${credentials.accessToken}").build())
                    return Session(credentials, user.getString("login"))
                }
                else -> throw IOException("GitHub authorization failed")
            }
        }
        throw Expired()
    }

    private suspend fun post(url: String, form: FormBody): JSONObject =
        request(Request.Builder().url(url).post(form).build(), oauth = true)

    private suspend fun request(request: Request, oauth: Boolean = false): JSONObject =
        withContext(Dispatchers.IO) {
            http.newCall(request.newBuilder().header("Accept", "application/json").build()).execute().use {
                if (!it.isSuccessful && !(oauth && (it.code == 400 || it.code == 401))) {
                    throw IOException("GitHub returned HTTP ${it.code}")
                }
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
                                TokenStore.setOAuthToken(context, session)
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
    val scope = rememberCoroutineScope()
    var connected by remember { mutableStateOf(TokenStore.hasSession(context)) }
    var login by remember { mutableStateOf(TokenStore.getLogin(context)) }
    var showDialog by remember { mutableStateOf(false) }

    SettingsGroup(title = "GitHub") {
        SettingsRow(
            icon = R.drawable.ic_baseline_link_24,
            title = stringResource(R.string.github_sign_in),
            summary = login.takeIf { connected } ?: stringResource(R.string.github_oauth_description),
            onClick = { showDialog = true }
        )
        if (connected || login != null) {
            GroupDivider()
            SettingsRow(
                icon = R.drawable.ic_close_24,
                title = stringResource(R.string.github_oauth_disconnect),
                summary = stringResource(R.string.github_oauth_disconnect_description),
                onClick = {
                    scope.launch {
                        if (TokenStore.clearToken(context)) {
                            connected = false
                            login = null
                        }
                    }
                }
            )
        }
    }

    if (showDialog) {
        GitHubSignInDialog(
            onDismiss = { showDialog = false },
            onConnected = {
                connected = TokenStore.hasSession(context)
                login = TokenStore.getLogin(context)
                showDialog = false
            }
        )
    }
}

package moe.shizuku.manager.module.catalog

import android.content.Context
import android.content.SharedPreferences
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import moe.shizuku.manager.BuildConfig

object TokenStore {
    private const val PREFS_NAME = "catalog_token_prefs"
    private const val KEY_OAUTH_TOKEN = "github_oauth_token"
    private const val KEY_OAUTH_EXPIRY = "github_oauth_expires_at"
    private const val KEY_OAUTH_LOGIN = "github_oauth_login"
    private const val KEY_REFRESH_TOKEN = "github_oauth_refresh_token"
    private const val KEY_REFRESH_EXPIRY = "github_oauth_refresh_expires_at"
    private const val KEY_CLIENT_ID = "github_oauth_client_id"
    private const val REFRESH_MARGIN_MS = 60_000L

    private val sessionMutex = Mutex()

    @Volatile
    private var cachedPrefs: SharedPreferences? = null

    private fun createEncryptedPrefs(appContext: Context, masterKey: MasterKey): SharedPreferences {
        return EncryptedSharedPreferences.create(
            appContext,
            PREFS_NAME,
            masterKey,
            EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
            EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
        )
    }

    private fun getOrCreateEncryptedPrefs(context: Context): SharedPreferences {
        val appContext = context.applicationContext
        val masterKey = MasterKey.Builder(appContext)
            .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
            .build()
        // Purge old plaintext and encrypted entries on upgrade without reading either.
        val retiredKey = "github_pat"
        appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit().remove(retiredKey).apply()
        return createEncryptedPrefs(appContext, masterKey).also {
            it.edit().remove(retiredKey).apply()
        }
    }

    private fun getCachedPrefs(context: Context): SharedPreferences {
        return cachedPrefs ?: synchronized(this) {
            cachedPrefs ?: getOrCreateEncryptedPrefs(context).also { cachedPrefs = it }
        }
    }

    fun hasSession(context: Context): Boolean {
        val prefs = getCachedPrefs(context)
        val now = System.currentTimeMillis()
        return prefs.contains(KEY_OAUTH_TOKEN) &&
            (prefs.getLong(KEY_OAUTH_EXPIRY, Long.MAX_VALUE) > now ||
                prefs.contains(KEY_REFRESH_TOKEN) && prefs.getLong(KEY_REFRESH_EXPIRY, Long.MAX_VALUE) > now)
    }

    suspend fun getToken(context: Context, rejectedToken: String? = null): String? =
        withContext(Dispatchers.IO) {
            sessionMutex.withLock {
                val prefs = getCachedPrefs(context)
                val accessToken = prefs.getString(KEY_OAUTH_TOKEN, null) ?: return@withLock null
                val expiresAt = prefs.getLong(KEY_OAUTH_EXPIRY, Long.MAX_VALUE)
                val now = System.currentTimeMillis()
                val refreshToken = prefs.getString(KEY_REFRESH_TOKEN, null)
                val refreshExpiresAt = prefs.getLong(KEY_REFRESH_EXPIRY, Long.MAX_VALUE)
                val clientId = prefs.getString(KEY_CLIENT_ID, null) ?: BuildConfig.GITHUB_OAUTH_CLIENT_ID
                val rejected = accessToken == rejectedToken
                val usable = !rejected && expiresAt > now
                if (usable && (expiresAt - now > REFRESH_MARGIN_MS || refreshToken == null)) {
                    return@withLock accessToken
                }
                if (refreshToken == null || refreshExpiresAt <= now) {
                    if (rejected) clearSession(prefs)
                    return@withLock accessToken.takeIf { usable }
                }
                if (clientId.isBlank()) return@withLock accessToken.takeIf { usable }

                // GitHub invalidates the old refresh token on use. Persist its replacement
                // even if the screen that requested it has already closed.
                withContext(NonCancellable) renewal@{
                    val credentials = try {
                        GitHubSignIn.refresh(clientId, refreshToken)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        return@renewal accessToken.takeIf {
                            !rejected && expiresAt > System.currentTimeMillis()
                        }
                    }
                    if (credentials == null) {
                        if (usable) {
                            prefs.edit().remove(KEY_REFRESH_TOKEN).remove(KEY_REFRESH_EXPIRY).commit()
                            accessToken
                        } else {
                            clearSession(prefs)
                            null
                        }
                    } else {
                        check(writeCredentials(prefs.edit(), credentials).commit())
                        credentials.accessToken
                    }
                }
            }
        }

    fun getLogin(context: Context): String? = getCachedPrefs(context).getString(KEY_OAUTH_LOGIN, null)

    internal suspend fun setOAuthToken(context: Context, session: GitHubSignIn.Session) =
        withContext(Dispatchers.IO) {
            sessionMutex.withLock {
                val editor = getCachedPrefs(context).edit()
                    .putString(KEY_OAUTH_LOGIN, session.login)
                    .putString(KEY_CLIENT_ID, BuildConfig.GITHUB_OAUTH_CLIENT_ID)
                check(writeCredentials(editor, session.credentials).commit())
            }
        }

    suspend fun clearToken(context: Context): Boolean = withContext(Dispatchers.IO) {
        sessionMutex.withLock { clearSession(getCachedPrefs(context)) }
    }

    private fun writeCredentials(editor: SharedPreferences.Editor, credentials: GitHubSignIn.Credentials) =
        editor.putString(KEY_OAUTH_TOKEN, credentials.accessToken)
            .putLong(KEY_OAUTH_EXPIRY, credentials.expiresAt ?: Long.MAX_VALUE)
            .putString(KEY_REFRESH_TOKEN, credentials.refreshToken)
            .putLong(KEY_REFRESH_EXPIRY, credentials.refreshExpiresAt ?: Long.MAX_VALUE)

    private fun clearSession(prefs: SharedPreferences): Boolean = prefs.edit()
        .remove(KEY_OAUTH_TOKEN)
        .remove(KEY_OAUTH_LOGIN)
        .remove(KEY_OAUTH_EXPIRY)
        .remove(KEY_REFRESH_TOKEN)
        .remove(KEY_REFRESH_EXPIRY)
        .remove(KEY_CLIENT_ID)
        .commit()
}

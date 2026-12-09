package moe.shizuku.manager.module.catalog

import android.content.Context
import android.content.SharedPreferences
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey

object TokenStore {
    private const val PREFS_NAME = "catalog_token_prefs"
    private const val KEY_OAUTH_TOKEN = "github_oauth_token"
    private const val KEY_OAUTH_EXPIRY = "github_oauth_expires_at"
    private const val KEY_OAUTH_LOGIN = "github_oauth_login"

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

    fun getToken(context: Context): String? {
        val prefs = getCachedPrefs(context)
        val oauth = prefs.getString(KEY_OAUTH_TOKEN, null) ?: return null
        return oauth.takeIf { prefs.getLong(KEY_OAUTH_EXPIRY, Long.MAX_VALUE) > System.currentTimeMillis() }
    }

    fun getLogin(context: Context): String? = getCachedPrefs(context).getString(KEY_OAUTH_LOGIN, null)

    fun setOAuthToken(context: Context, token: String, login: String, expiresAt: Long?) {
        check(getCachedPrefs(context).edit()
            .putString(KEY_OAUTH_TOKEN, token)
            .putString(KEY_OAUTH_LOGIN, login)
            .putLong(KEY_OAUTH_EXPIRY, expiresAt ?: Long.MAX_VALUE)
            .commit())
    }

    fun clearToken(context: Context) {
        getCachedPrefs(context).edit()
            .remove(KEY_OAUTH_TOKEN)
            .remove(KEY_OAUTH_LOGIN)
            .remove(KEY_OAUTH_EXPIRY)
            .apply()
    }
}

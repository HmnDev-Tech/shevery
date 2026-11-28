package moe.shizuku.manager.commandium

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.SystemClock
import android.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import moe.shizuku.manager.ShizukuSettings
import okhttp3.FormBody
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.IOException
import java.io.InputStream
import java.math.BigInteger
import java.net.InetAddress
import java.net.ServerSocket
import java.net.SocketTimeoutException
import java.security.KeyFactory
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.Signature
import java.security.spec.RSAPublicKeySpec
import java.util.UUID
import java.util.concurrent.TimeUnit

internal object ChatGptSession {
    const val PROVIDER_ID = "chatgpt-plan"
    const val PROVIDER_URL = "shevery-chatgpt://plan"
    const val API = "https://api.openai.com/v1"
    private const val ISSUER = "https://auth.openai.com"
    private const val TOKEN_URL = "$ISSUER/api/accounts/oauth/token"
    private const val PLAN_SCOPE = "chatgpt.tokens.use.direct"
    private const val SESSION_KEY = "chatgpt_plan_session"
    private const val HOST_KEY = "chatgpt_plan_host"
    private val mutex = Mutex()
    private val random = SecureRandom()
    private val http = OkHttpClient.Builder()
        .followRedirects(false).callTimeout(20, TimeUnit.SECONDS).build()

    fun account(): String? = read()?.optString("email")?.ifBlank { "ChatGPT" }

    suspend fun signIn(context: Context) = withContext(Dispatchers.IO) {
        mutex.withLock {
            val prefs = ShizukuSettings.getChatGptPreferences()
            val hostId = prefs.getString(HOST_KEY, null) ?: "urn:uuid:${UUID.randomUUID()}".also {
                check(prefs.edit().putString(HOST_KEY, it).commit())
            }
            val previous = read()
            val savedClient = previous?.getString("client_id")
            val state = randomValue()
            val nonce = randomValue()
            val verifier = randomValue()
            ServerSocket(0, 4, InetAddress.getByName("127.0.0.1")).use { listener ->
                listener.soTimeout = 500
                val redirect = "http://127.0.0.1:${listener.localPort}/auth/callback"
                val authorize = Uri.parse("$ISSUER/api/accounts/authorize").buildUpon()
                    .appendQueryParameter("client_id", savedClient ?: "dynamic_agent_client")
                    .appendQueryParameter("ext_agent_host_id", hostId)
                    .appendQueryParameter("response_type", "code")
                    .appendQueryParameter("redirect_uri", redirect)
                    .appendQueryParameter("scope", "openid profile email offline_access resource.invoke $PLAN_SCOPE")
                    .appendQueryParameter("resource", API)
                    .appendQueryParameter("state", state)
                    .appendQueryParameter("nonce", nonce)
                    .appendQueryParameter("code_challenge_method", "S256")
                    .appendQueryParameter("code_challenge", encode(MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray())))
                if (savedClient == null) authorize.appendQueryParameter("agent_name_hint", "Shevery")
                withContext(Dispatchers.Main) {
                    context.startActivity(Intent(Intent.ACTION_VIEW, authorize.build()).addCategory(Intent.CATEGORY_BROWSABLE))
                }
                val callback = awaitCallback(listener, state)
                check(callback.getQueryParameter("error") == null)
                val client = callback.getQueryParameter("client_id") ?: savedClient.orEmpty()
                check(client.startsWith("oaiapp_") && (savedClient == null || client == savedClient))
                val code = callback.getQueryParameter("code")?.takeIf { it.isNotBlank() } ?: error("Missing authorization code")
                val result = tokenRequest(FormBody.Builder()
                    .add("grant_type", "authorization_code").add("code", code)
                    .add("client_id", client).add("code_verifier", verifier)
                    .add("redirect_uri", redirect).add("resource", API).build())
                val identity = verifyIdentity(result.getString("id_token"), client, nonce)
                check(previous == null || previous.getString("subject") == identity.getString("sub"))
                val session = JSONObject().put("client_id", client)
                    .put("subject", identity.getString("sub")).put("email", identity.optString("email"))
                    .put("id_token", result.getString("id_token"))
                save(update(session, result))
            }
        }
    }

    suspend fun accessToken(): String = withContext(Dispatchers.IO) {
        mutex.withLock {
            val session = read() ?: error("Sign in with ChatGPT in AI Settings")
            if (session.getLong("expires_at") <= System.currentTimeMillis() + 60_000L) {
                val response = tokenRequest(FormBody.Builder()
                    .add("grant_type", "refresh_token").add("client_id", session.getString("client_id"))
                    .add("refresh_token", session.getString("refresh_token")).add("resource", API).build())
                save(update(session, response))
            }
            session.getString("access_token")
        }
    }

    suspend fun signOut(): Boolean = withContext(Dispatchers.IO) {
        mutex.withLock {
            val session = read()
            val revoked = try {
                session == null || revoke(session)
            } catch (_: Exception) {
                false
            }
            check(ShizukuSettings.getChatGptPreferences().edit().remove(SESSION_KEY).commit())
            revoked
        }
    }

    private fun revoke(session: JSONObject): Boolean {
        val config = get("$ISSUER/.well-known/openid-configuration")
        val endpoint = config.getString("revocation_endpoint")
        val uri = Uri.parse(endpoint)
        if (uri.scheme != "https" || uri.encodedAuthority != "auth.openai.com") return false
        val form = FormBody.Builder().add("token", session.getString("refresh_token"))
            .add("token_type_hint", "refresh_token").add("client_id", session.getString("client_id")).build()
        return http.newCall(Request.Builder().url(endpoint).post(form).build()).execute().use { it.isSuccessful }
    }

    private fun update(session: JSONObject, result: JSONObject): JSONObject {
        val scopes = result.optString("scope", session.optString("scope"))
        check(PLAN_SCOPE in scopes.split(' ')) { "ChatGPT plan access was not approved" }
        val expiresIn = result.getLong("expires_in")
        check(expiresIn in 1..86400)
        val access = result.getString("access_token")
        val refresh = result.optString("refresh_token", session.optString("refresh_token"))
        check(access.isNotBlank() && refresh.isNotBlank())
        val idToken = result.optString("id_token", session.optString("id_token"))
        return session.put("access_token", access).put("refresh_token", refresh).put("id_token", idToken)
            .put("scope", scopes).put("expires_at", System.currentTimeMillis() + expiresIn * 1000)
    }

    private fun read(): JSONObject? {
        val raw = ShizukuSettings.getChatGptPreferences().getString(SESSION_KEY, null) ?: return null
        return runCatching { JSONObject(AiProviderRepository.decrypt(raw)) }.getOrNull()
    }

    private fun save(session: JSONObject) {
        val encrypted = AiProviderRepository.encrypt(session.toString())
        check(ShizukuSettings.getChatGptPreferences().edit().putString(SESSION_KEY, encrypted).commit())
    }

    private suspend fun awaitCallback(listener: ServerSocket, state: String): Uri {
        val deadline = SystemClock.elapsedRealtime() + 180_000
        while (SystemClock.elapsedRealtime() < deadline) {
            currentCoroutineContext().ensureActive()
            val connection = try { listener.accept() } catch (_: SocketTimeoutException) { continue }
            connection.use { socket ->
                socket.soTimeout = 800
                try {
                    val input = socket.getInputStream().buffered()
                    val first = readLine(input).split(' ')
                    var headersRead = 0
                    while (readLine(input).isNotEmpty()) {
                        if (++headersRead == 64) throw IOException("Too many callback headers")
                    }
                    val target = first.getOrNull(1).orEmpty()
                    val uri = Uri.parse("http://127.0.0.1$target")
                    val valid = first.firstOrNull() == "GET" && uri.path == "/auth/callback" &&
                        uri.getQueryParameters("state") == listOf(state)
                    val body = if (valid) "You can return to Shevery." else "Invalid callback."
                    val status = if (valid) "200 OK" else "400 Bad Request"
                    socket.getOutputStream().apply {
                        write(("HTTP/1.1 $status\r\nContent-Type: text/plain\r\nCache-Control: no-store\r\n" +
                            "Connection: close\r\nContent-Length: ${body.length}\r\n\r\n$body").toByteArray())
                        flush()
                    }
                    if (valid) return uri
                } catch (_: IOException) {
                    // Ignore incomplete or unrelated local requests.
                }
            }
        }
        throw IOException("ChatGPT sign-in timed out")
    }

    private fun readLine(input: InputStream): String = buildString {
        repeat(8192) {
            val next = input.read()
            if (next < 0 || next == 10) return@buildString
            if (next != 13) append(next.toChar())
        }
        throw IOException("Invalid callback request")
    }

    private fun verifyIdentity(token: String, client: String, nonce: String): JSONObject {
        val parts = token.split('.')
        check(parts.size == 3)
        val header = JSONObject(String(decode(parts[0]), Charsets.UTF_8))
        check(header.getString("alg") == "RS256")
        val keys = get("$ISSUER/.well-known/jwks.json").getJSONArray("keys")
        val key = (0 until keys.length()).map { keys.getJSONObject(it) }.first {
            it.optString("kid") == header.getString("kid") && it.optString("kty") == "RSA"
        }
        val spec = RSAPublicKeySpec(BigInteger(1, decode(key.getString("n"))), BigInteger(1, decode(key.getString("e"))))
        val signature = Signature.getInstance("SHA256withRSA")
        signature.initVerify(KeyFactory.getInstance("RSA").generatePublic(spec))
        signature.update("${parts[0]}.${parts[1]}".toByteArray(Charsets.US_ASCII))
        check(signature.verify(decode(parts[2])))
        val claims = JSONObject(String(decode(parts[1]), Charsets.UTF_8))
        val audience = claims.optJSONArray("aud")
        check(if (audience == null) claims.optString("aud") == client else audience.length() == 1 && audience.optString(0) == client)
        val now = System.currentTimeMillis() / 1000
        check(claims.getString("iss") == ISSUER && claims.getString("nonce") == nonce)
        check(claims.getLong("exp") > now && claims.getLong("iat") <= now + 60)
        check(claims.getString("sub").isNotBlank())
        return claims
    }

    private fun tokenRequest(form: FormBody): JSONObject =
        json(Request.Builder().url(TOKEN_URL).post(form).build())

    private fun get(url: String): JSONObject = json(Request.Builder().url(url).build())

    private fun json(request: Request): JSONObject = http.newCall(request).execute().use {
        if (!it.isSuccessful) throw IOException("ChatGPT authorization failed (HTTP ${it.code})")
        JSONObject(it.body?.string().orEmpty())
    }

    private fun randomValue(): String = encode(ByteArray(32).also(random::nextBytes))
    private fun encode(bytes: ByteArray): String = Base64.encodeToString(bytes, Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP)
    private fun decode(value: String): ByteArray = Base64.decode(value, Base64.URL_SAFE)
}

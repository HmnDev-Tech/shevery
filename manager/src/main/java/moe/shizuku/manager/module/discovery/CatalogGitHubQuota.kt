package moe.shizuku.manager.module.discovery

import okhttp3.Interceptor
import okhttp3.Response
import java.io.IOException

internal class CatalogRateLimit(
    val signInUseful: Boolean,
    resetAt: Long,
    now: Long
) : IOException("GitHub rate limit reached. Retry in ${((resetAt - now + 999) / 1000).coerceAtLeast(1)}s.")

/** GitHub supplies the actual quota (shared per IP for guests). Search has its own quota. */
internal class CatalogGitHubQuota(
    private val now: () -> Long = System::currentTimeMillis
) : Interceptor {
    companion object {
        val shared = CatalogGitHubQuota()
    }

    private data class Bucket(val guest: Boolean, val search: Boolean)
    private val primaryReset = mutableMapOf<Bucket, Long>()
    private var secondaryReset = 0L

    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        if (!request.url.isHttps || request.url.host != "api.github.com" || request.url.port != 443) {
            return chain.proceed(request)
        }
        val bucket = Bucket(
            guest = request.header("Authorization") == null,
            search = request.url.encodedPath.startsWith("/search/")
        )
        synchronized(this) {
            val time = now()
            if (secondaryReset > time) throw CatalogRateLimit(false, secondaryReset, time)
            primaryReset[bucket]?.takeIf { it > time }?.let {
                throw CatalogRateLimit(bucket.guest, it, time)
            }
        }
        val response = chain.proceed(request)
        val time = now()
        val exhausted = response.header("x-ratelimit-remaining") == "0"
        val limited = response.code == 403 || response.code == 429
        val reset = response.header("x-ratelimit-reset")?.toLongOrNull()?.times(1000)
            ?.takeIf { it > time } ?: (time + 60_000)
        val retryAt = response.header("retry-after")?.toLongOrNull()?.let { time + it * 1000 }
        if (exhausted || limited) {
            // A generic forbidden response is not necessarily a rate limit.
            val secondary = limited && (retryAt != null || !exhausted &&
                (response.code == 429 || response.peekBody(4096L).string().contains("rate limit", true)))
            synchronized(this) {
                if (exhausted) primaryReset[bucket] = reset
                if (secondary) secondaryReset = maxOf(secondaryReset, retryAt ?: (time + 60_000))
            }
            if (limited && (exhausted || secondary)) {
                response.close()
                throw CatalogRateLimit(exhausted && !secondary && bucket.guest, if (secondary) retryAt ?: time + 60_000 else reset, time)
            }
        }
        return response
    }
}

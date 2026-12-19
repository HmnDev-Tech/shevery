package moe.shizuku.manager.module.discovery

import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class CatalogGitHubQuotaTest {
    private var now = 1_000_000L
    private var sent = 0
    private var code = 200
    private var remaining = 0
    private var retryAfter: String? = null
    private val client = OkHttpClient.Builder()
        .addInterceptor(CatalogGitHubQuota { now })
        .addInterceptor { chain ->
            sent++
            Response.Builder()
                .request(chain.request())
                .protocol(Protocol.HTTP_1_1)
                .code(code)
                .message("test")
                .header("x-ratelimit-remaining", remaining.toString())
                .header("x-ratelimit-reset", "1100")
                .apply { retryAfter?.let { header("retry-after", it) } }
                .body("{}".toResponseBody())
                .build()
        }.build()

    private fun request(path: String = "repos/example/repo", signedIn: Boolean = false): Int {
        val request = Request.Builder().url("https://api.github.com/$path")
            .apply { if (signedIn) header("Authorization", "Bearer test") }.build()
        return client.newCall(request).execute().use { it.code }
    }

    @Test fun lastGuestRequestSucceedsAndNextPromptsSignIn() {
        assertEquals(200, request())
        assertTrue(assertThrows(CatalogRateLimit::class.java) { request() }.signInUseful)
        assertEquals(1, sent)

        remaining = 5000
        assertEquals(200, request(signedIn = true))
        now = 1_100_000L
        assertEquals(200, request())
        assertEquals(3, sent)
    }

    @Test fun aSearchLimitDoesNotSpendTheRemainingCoreBudget() {
        assertEquals(200, request("search/repositories?q=modules"))
        remaining = 40
        assertEquals(200, request())
        assertTrue(assertThrows(CatalogRateLimit::class.java) {
            request("search/repositories?q=modules")
        }.signInUseful)
        assertEquals(2, sent)
    }

    @Test fun secondaryLimitDoesNotPromptSignIn() {
        code = 429
        remaining = 41
        retryAfter = "30"
        assertFalse(assertThrows(CatalogRateLimit::class.java) { request() }.signInUseful)
        assertFalse(assertThrows(CatalogRateLimit::class.java) { request(signedIn = true) }.signInUseful)
        assertEquals(1, sent)
    }

    @Test fun ordinaryForbiddenResponseIsNotALimit() {
        code = 403
        remaining = 21
        assertEquals(403, request())
    }
}

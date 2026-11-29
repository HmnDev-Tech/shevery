package moe.shizuku.manager.utils

import java.io.IOException
import kotlin.coroutines.resume
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import moe.shizuku.manager.commandium.ChatGptSession
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Response
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit

object AiClient {
    private val http = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(120, TimeUnit.SECONDS)
        .build()

    private val chatGptHttp = http.newBuilder().followRedirects(false).build()

    private fun httpError(code: Int, body: String): String {
        val detail = body.replace('\n', ' ').replace('\r', ' ').trim().take(160)
        val hint = when (code) {
            401 ->" (check API key)"
            403 ->" (check API key permissions)"
            429 ->" (rate limited)"
            in 500..599 ->" (provider server error)"
            else ->""
        }
        return if (detail.isBlank()) "HTTP $code$hint" else "HTTP $code$hint: $detail"
    }

    suspend fun chatCompletion(
        baseUrl: String,
        apiKey: String,
        model: String,
        systemPrompt: String?,
        userPrompt: String,
    ): Result<String> = withContext(Dispatchers.IO) {
        if (apiKey.isBlank()) return@withContext Result.failure(IllegalStateException("empty_key"))
        if (model.isBlank()) return@withContext Result.failure(IllegalStateException("empty_model"))
        try {
            if (baseUrl == ChatGptSession.PROVIDER_URL) {
                return@withContext Result.success(chatGptResponse(model, systemPrompt, userPrompt))
            }
            val messages = JSONArray()
            if (!systemPrompt.isNullOrBlank()) {
                messages.put(JSONObject().put("role", "system").put("content", systemPrompt))
            }
            messages.put(JSONObject().put("role", "user").put("content", userPrompt))
            val body = JSONObject()
                .put("model", model)
                .put("messages", messages)
                .toString()
                .toRequestBody("application/json".toMediaType())
            val url = baseUrl.trimEnd('/') + "/chat/completions"
            val reqBuilder = Request.Builder().url(url).post(body)
                .header("Content-Type", "application/json")
                .header("Authorization", "Bearer $apiKey")
            // OpenRouter / Requesty attribution (optional, harmless elsewhere)
            if (baseUrl.contains("openrouter.ai") || baseUrl.contains("requesty.ai")) {
                reqBuilder.header("HTTP-Referer", "https://github.com/HmnDev-Tech/shevery")
                    .header("X-Title", "Shevery")
            }
            val content = http.newCall(reqBuilder.build()).readResponse { response ->
                val text = response.body?.string().orEmpty()
                check(response.isSuccessful) { httpError(response.code, text) }
                JSONObject(text).getJSONArray("choices")
                    .getJSONObject(0).getJSONObject("message").getString("content").trim()
            }
            Result.success(content)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    private suspend fun <T> Call.readResponse(read: (Response) -> T): T =
        suspendCancellableCoroutine<Result<T>> { continuation ->
            continuation.invokeOnCancellation { cancel() }
            enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    continuation.resume(Result.failure(e))
                }

                override fun onResponse(call: Call, response: Response) {
                    continuation.resume(runCatching { response.use(read) })
                }
            })
        }.getOrThrow()

    suspend fun listModels(baseUrl: String, apiKey: String): Result<List<String>> =
        withContext(Dispatchers.IO) {
            try {
                if (baseUrl == ChatGptSession.PROVIDER_URL) {
                    return@withContext Result.success(chatGptModels())
                }
                val url = baseUrl.trimEnd('/') + "/models"
                val req = Request.Builder().url(url)
                    .header("Authorization", "Bearer $apiKey")
                    .get()
                    .build()
                http.newCall(req).execute().use {
                    val text = it.body?.string().orEmpty()
                    if (!it.isSuccessful) {
                        return@withContext Result.failure(RuntimeException(httpError(it.code, text)))
                    }
                    val ids = mutableListOf<String>()
                    val data = JSONObject(text).optJSONArray("data") ?: JSONArray()
                    for (i in 0 until data.length()) {
                        data.optJSONObject(i)?.optString("id")?.takeIf { id -> id.isNotBlank() }?.let(ids::add)
                    }
                    Result.success(ids.sorted())
                }
            } catch (e: Exception) {
                Result.failure(e)
            }
        }

    private suspend fun chatGptModels(): List<String> {
        val request = Request.Builder().url("${ChatGptSession.API}/models")
            .header("Authorization", "Bearer ${ChatGptSession.accessToken()}").build()
        return chatGptHttp.newCall(request).execute().use { response ->
            check(response.isSuccessful) { "ChatGPT models unavailable (HTTP ${response.code})" }
            val models = JSONObject(response.body?.string().orEmpty()).getJSONArray("models")
            (0 until models.length()).map { models.getJSONObject(it) }
                .filter { it.optString("visibility") == "list" }
                .map { it.getString("slug") }
        }
    }

    private suspend fun chatGptResponse(model: String, systemPrompt: String?, userPrompt: String): String {
        val input = JSONArray().put(JSONObject().put("role", "user").put("content", userPrompt))
        val payload = JSONObject().put("model", model).put("input", input)
            .put("store", false).put("stream", true)
        if (!systemPrompt.isNullOrBlank()) payload.put("instructions", systemPrompt)
        val request = Request.Builder().url("${ChatGptSession.API}/responses")
            .header("Authorization", "Bearer ${ChatGptSession.accessToken()}")
            .header("Accept", "text/event-stream")
            .post(payload.toString().toRequestBody("application/json".toMediaType())).build()
        return chatGptHttp.newCall(request).readResponse { response ->
            check(response.isSuccessful) { "ChatGPT request failed (HTTP ${response.code})" }
            val text = StringBuilder()
            requireNotNull(response.body).charStream().buffered().use { reader ->
                var completed = false
                while (!completed) {
                    val line = reader.readLine() ?: error("ChatGPT stream ended before completion")
                    if (!line.startsWith("data:")) continue
                    val data = line.removePrefix("data:").trim()
                    if (data == "[DONE]") error("ChatGPT stream ended before completion")
                    val event = JSONObject(data)
                    when (event.optString("type")) {
                        "response.output_text.delta" -> text.append(event.getString("delta"))
                        "response.completed" -> completed = true
                        "response.incomplete", "response.failed", "error" -> {
                            val reason = event.optJSONObject("response")?.optJSONObject("error")?.optString("code")
                                ?: event.optString("code")
                            error(if (reason.isBlank()) "ChatGPT could not complete the request" else "ChatGPT: $reason")
                        }
                    }
                }
            }
            text.toString().trim()
        }
    }
}

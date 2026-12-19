package moe.shizuku.manager.module.discovery

import android.content.Context
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import okhttp3.Request
import moe.shizuku.manager.module.catalog.TokenStore
import java.util.concurrent.TimeUnit

class ModuleDiscoveryManager private constructor(context: Context) {

    private val appContext = context.applicationContext

    private val refreshMutex = Mutex()
    private val client = OkHttpClient.Builder()
        .addInterceptor(CatalogGitHubQuota.shared)
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .build()

    private val json = Json { ignoreUnknownKeys = true; isLenient = true }
    private val rateLimit = RateLimitTracker()
    private val validator = ModuleValidator(client, rateLimit)
    private val cache = DiscoveryCache(
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    )

    private val _modules = MutableStateFlow<List<DiscoveredModule>>(emptyList())
    val modules: StateFlow<List<DiscoveredModule>> = _modules.asStateFlow()

    private val _isLoading = MutableStateFlow(false)
    val isLoading: StateFlow<Boolean> = _isLoading.asStateFlow()

    private val _error = MutableStateFlow<String?>(null)
    val error: StateFlow<String?> = _error.asStateFlow()

    private val _guestLimitReached = MutableStateFlow(false)
    val guestLimitReached: StateFlow<Boolean> = _guestLimitReached.asStateFlow()

    suspend fun refresh(): List<DiscoveredModule> = withContext(Dispatchers.IO) {
        refreshMutex.withLock { refreshLocked() }
    }

    private suspend fun refreshLocked(): List<DiscoveredModule> {
        _guestLimitReached.value = false

        _isLoading.value = true
        _error.value = null

        return try {
            val (repos, token) = searchRepos("topic:shevery-modules&sort=stars&per_page=100")
            val (found, limit) = validateRepos(repos, token)
            if (limit == null) {
                cache.save(found)
                _modules.value = found
                found
            } else {
                reportLimit(limit)
                // A partial scan must not replace a complete cached catalog.
                (found + _modules.value + cache.load())
                    .distinctBy { Triple(it.repoFullName, it.subPath, it.moduleId) }
                    .also { _modules.value = it }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "Discovery refresh failed", e)
            val cached = _modules.value.ifEmpty { cache.load() }
            _modules.value = cached
            if (e is CatalogRateLimit) reportLimit(e)
            else _error.value = e.message ?: "Unknown error"
            cached
        } finally {
            _isLoading.value = false
        }
    }

    private fun reportLimit(limit: CatalogRateLimit) {
        _guestLimitReached.value = limit.signInUseful
        _error.value = limit.message
    }

    suspend fun loadCached(): List<DiscoveredModule> = withContext(Dispatchers.IO) {
        val cached = cache.load()
        _modules.value = cached
        cached
    }

    suspend fun getModules(forceRefresh: Boolean = false): List<DiscoveredModule> {
        val cached = cache.load()
        if (!forceRefresh && cached.isNotEmpty() && !cache.isStale()) {
            _modules.value = cached
            return cached
        }
        return refresh()
    }

    private suspend fun searchRepos(query: String): Pair<List<GitHubRepo>, String?> {
        val request = Request.Builder()
            .url("https://api.github.com/search/repositories?q=$query")
            .header("Accept", "application/vnd.github+json")
            .header("X-GitHub-Api-Version", "2022-11-28")
            .build()

        fun search(token: String?) = client.newCall(request.newBuilder().apply {
            if (token != null) header("Authorization", "Bearer $token")
        }.build()).execute()

        var token = TokenStore.getToken(appContext)
        var response = search(token)
        val rejectedToken = token
        if (response.code == 401 && rejectedToken != null) {
            response.close()
            token = TokenStore.getToken(appContext, rejectedToken)
            response = search(token)
        }

        return response.use {
            rateLimit.update(it.headers)
            if (!it.isSuccessful) throw IllegalStateException("GitHub search failed: ${it.code}")
            val body = it.body?.string() ?: throw IllegalStateException("Empty response")
            val searchResponse = json.decodeFromString<SearchResponse>(body)
            searchResponse.items.filter { repo -> !repo.archived && !repo.fork } to token
        }
    }

    private fun validateRepos(
        repos: List<GitHubRepo>, token: String?
    ): Pair<List<DiscoveredModule>, CatalogRateLimit?> {
        val modules = mutableListOf<DiscoveredModule>()
        val auth = token?.let { "Bearer $it" }
        val moduleCountByOwner = mutableMapOf<String, Int>()
        val skippedOwners = mutableSetOf<String>()

        var limit: CatalogRateLimit? = null
        for (repo in repos) {
            val owner = repo.owner.login
            val name = repo.fullName.substringAfter('/')
            val isOfficialOwner = owner.equals(OFFICIAL_OWNER, ignoreCase = true)

            if (!isOfficialOwner) {
                if (skippedOwners.contains(owner)) continue

                val ownerMax = maxModulesForOwner(owner)
                val currentCount = moduleCountByOwner.getOrDefault(owner, 0)
                if (currentCount >= ownerMax) {
                    Log.d(TAG, "Skipping $owner repos - user already has $currentCount modules (max $ownerMax)")
                    skippedOwners.add(owner)
                    continue
                }
            }

            val found = try {
                validator.validateRepo(owner, name, auth)
            } catch (e: CatalogRateLimit) {
                limit = e
                break
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Validation failed for ${repo.fullName}", e)
                emptyList()
            }

            for (module in found) {
                if (!isOfficialOwner) {
                    val ownerMax = maxModulesForOwner(owner)
                    val currentCount = moduleCountByOwner.getOrDefault(owner, 0)
                    if (currentCount >= ownerMax) {
                        Log.d(TAG, "Skipping module ${module.moduleId} from $owner - limit reached ($currentCount/$ownerMax)")
                        continue
                    }
                    moduleCountByOwner[owner] = currentCount + 1
                }

                val resolvedPushedAt = module.pushedAt?.takeIf { it.isNotBlank() }
                    ?: repo.pushedAt?.takeIf { it.isNotBlank() }
                    ?: repo.updatedAt
                val resolvedCreatedAt = module.createdAt?.takeIf { it.isNotBlank() }
                    ?: repo.createdAt?.takeIf { it.isNotBlank() }
                    ?: resolvedPushedAt
                modules.add(
                    module.copy(
                        stars = repo.stargazersCount,
                        repoDescription = repo.description ?: module.description,
                        ownerAvatar = repo.owner.avatarUrl,
                        isOfficial = isOfficialOwner,
                        createdAt = resolvedCreatedAt,
                        pushedAt = resolvedPushedAt,
                        updatedAt = repo.updatedAt ?: resolvedPushedAt
                    )
                )
            }
        }

        return modules.sortedByDescending { it.stars } to limit
    }

    suspend fun getOfficialModules(): List<DiscoveredModule> {
        val cached = cache.load()
        val officialFromCache = cached.filter { it.isOfficial }
        if (officialFromCache.isNotEmpty()) return officialFromCache

        return withContext(Dispatchers.IO) {
            try {
                refreshMutex.withLock {
                    val (repos, token) = searchRepos("topic:shevery-modules+user:$OFFICIAL_OWNER&sort=stars&per_page=30")
                    validateRepos(repos, token).first
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "Failed to fetch official modules", e)
                emptyList()
            }
        }
    }

    companion object {
        private const val TAG = "ModuleDiscovery"
        private const val PREFS_NAME = "module_discovery_cache"
        private const val MAX_MODULES_PER_USER = 4
        private const val OFFICIAL_OWNER = "HmnDev-Tech"

        /**
         * Owners granted an extended module limit in the catalog.
         * Key = GitHub username (case-insensitive), Value = max allowed modules.
         */
        private val EXTENDED_LIMIT_OWNERS: Map<String, Int> = mapOf(
            "kreza6173-pixel" to 8
        )

        fun maxModulesForOwner(owner: String): Int {
            return EXTENDED_LIMIT_OWNERS.entries
                .firstOrNull { it.key.equals(owner, ignoreCase = true) }
                ?.value
                ?: MAX_MODULES_PER_USER
        }

        @Volatile
        private var instance: ModuleDiscoveryManager? = null

        fun getInstance(context: Context): ModuleDiscoveryManager {
            return instance ?: synchronized(this) {
                instance ?: ModuleDiscoveryManager(context.applicationContext).also {
                    instance = it
                }
            }
        }
    }
}

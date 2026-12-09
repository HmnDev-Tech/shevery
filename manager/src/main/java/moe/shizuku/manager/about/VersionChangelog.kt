package moe.shizuku.manager.about

import android.net.Uri
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import moe.shizuku.manager.BuildConfig
import moe.shizuku.manager.R
import moe.shizuku.manager.module.update.buildGitHubRequest
import moe.shizuku.manager.ui.compose.ExpressiveSegmentedItem
import moe.shizuku.manager.ui.compose.ExpressiveSegmentedSection
import moe.shizuku.manager.utils.CustomTabsHelper
import okhttp3.OkHttpClient
import org.json.JSONObject
import java.io.IOException

private const val REPO = "HmnDev-Tech/shevery"
private val client = OkHttpClient()

private data class VersionChanges(val notes: String, val commits: List<String>, val compareAvailable: Boolean)

private fun fetchJson(path: String, allowMissing: Boolean = false): JSONObject? =
    client.newCall(buildGitHubRequest("https://api.github.com/repos/$REPO/$path", null)).execute().use { response ->
        if (allowMissing && response.code == 404) return@use null
        if (!response.isSuccessful) throw IOException("GitHub HTTP ${response.code}")
        JSONObject(response.body?.string() ?: throw IOException("Empty GitHub response"))
    }

private suspend fun fetchChanges(): VersionChanges = withContext(Dispatchers.IO) {
    val version = Uri.encode(BuildConfig.VERSION_NAME)
    val release = fetchJson("releases/tags/$version", allowMissing = true)
        ?: fetchJson("releases/tags/v$version", allowMissing = true)
    val notes = release?.optString("body").orEmpty()
    val previous = BuildConfig.PREVIOUS_RELEASE
    val head = BuildConfig.BUILD_REVISION
    val commits = if (previous.isNotEmpty() && head.isNotEmpty()) {
        val entries = fetchJson("compare/${Uri.encode(previous)}...${Uri.encode(head)}")
            ?.getJSONArray("commits")
        if (entries == null) emptyList() else {
            (entries.length() - 1 downTo maxOf(0, entries.length() - 30)).map { index ->
                entries.getJSONObject(index).getJSONObject("commit").getString("message").lineSequence().first()
            }
        }
    } else emptyList()
    VersionChanges(notes, commits, previous.isNotEmpty() && head.isNotEmpty())
}

@Composable
internal fun VersionChangelog(initiallyExpanded: Boolean) {
    var expanded by rememberSaveable { mutableStateOf(initiallyExpanded) }
    var attempt by rememberSaveable { mutableIntStateOf(0) }
    val title = stringResource(R.string.version_changelog_title)
    val context = LocalContext.current
    ExpressiveSegmentedSection(title) {
        ExpressiveSegmentedItem(0, 1, null, BuildConfig.VERSION_NAME, title, onClick = { expanded = !expanded })
        if (expanded) {
            val result by produceState<Result<VersionChanges>?>(null, attempt) {
                value = null
                value = try {
                    Result.success(fetchChanges())
                } catch (e: IOException) {
                    Result.failure(e)
                } catch (e: org.json.JSONException) {
                    Result.failure(e)
                }
            }
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                when {
                    result == null -> Text(stringResource(R.string.version_changelog_loading))
                    result?.isFailure == true -> {
                        Text(stringResource(R.string.version_changelog_error))
                        TextButton(onClick = { attempt++ }) { Text(stringResource(R.string.version_changelog_retry)) }
                    }
                    else -> result?.getOrNull()?.let { changes ->
                        if (changes.notes.isNotBlank()) Text(changes.notes, style = MaterialTheme.typography.bodyMedium)
                        if (changes.commits.isEmpty() && changes.notes.isBlank()) {
                            Text(stringResource(R.string.version_changelog_empty))
                        }
                        if (changes.commits.isNotEmpty()) {
                            Text(stringResource(R.string.version_changelog_commits), style = MaterialTheme.typography.titleSmall)
                            changes.commits.forEach { Text("• $it", style = MaterialTheme.typography.bodyMedium) }
                        }
                        if (changes.compareAvailable) {
                            TextButton(onClick = {
                                val previous = Uri.encode(BuildConfig.PREVIOUS_RELEASE)
                                CustomTabsHelper.launchUrlOrCopy(context, "https://github.com/$REPO/compare/$previous...${BuildConfig.BUILD_REVISION}")
                            }) { Text(stringResource(R.string.version_changelog_github)) }
                        }
                    }
                }
            }
        }
    }
}

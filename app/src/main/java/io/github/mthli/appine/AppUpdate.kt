package io.github.mthli.appine

import android.content.Context
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextAlign
import androidx.core.content.edit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONException
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.time.LocalDate

// GitHub's "latest" endpoint leaves out prereleases, which is what Porthole publishes.
private const val RELEASES_API = "https://api.github.com/repos/Ferngeist/Porthole/releases?per_page=10"
private const val RELEASE_PAGE = "https://github.com/Ferngeist/Porthole/releases/tag/v"
private const val TIMEOUT_MS = 10_000
private const val KEY_CHECKED = "checked"
private val RELEASE_TAG = Regex("""v(\d{1,6})\.(\d{1,6})\.(\d{1,6})""")
private val VERSION_ORDER = compareBy<List<Int>>({ it[0] }, { it[1] }, { it[2] })

@Composable
internal fun AppVersion() {
    Text(
        "Porthole ${BuildConfig.VERSION_NAME}",
        modifier = Modifier.fillMaxWidth(),
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        textAlign = TextAlign.Center,
    )
}

/** Checks for a newer release on the first start of each day and offers it; a failed check runs again next start. */
@Composable
internal fun UpdateSnackbar() {
    val context = LocalContext.current
    val host = remember { SnackbarHostState() }
    LaunchedEffect(Unit) {
        val saved = context.getSharedPreferences("app-update", Context.MODE_PRIVATE)
        val today = LocalDate.now().toString()
        if (saved.getString(KEY_CHECKED, null) == today) return@LaunchedEffect
        val tags = withContext(Dispatchers.IO) { releaseTags() } ?: return@LaunchedEffect
        saved.edit { putString(KEY_CHECKED, today) }
        val version = newerRelease(BuildConfig.VERSION_NAME, tags) ?: return@LaunchedEffect
        val result = host.showSnackbar("Porthole $version is available", "View", duration = SnackbarDuration.Long)
        if (result == SnackbarResult.ActionPerformed) browse(context, RELEASE_PAGE + version)
    }
    SnackbarHost(host)
}

/** The published release tags, or null when GitHub can't be reached or its answer can't be read. */
private fun releaseTags(): List<String>? =
    try {
        fetchReleaseTags()
    } catch (_: IOException) {
        null
    } catch (_: JSONException) {
        null
    }

private fun fetchReleaseTags(): List<String> {
    val connection = URL(RELEASES_API).openConnection() as HttpURLConnection
    try {
        connection.connectTimeout = TIMEOUT_MS
        connection.readTimeout = TIMEOUT_MS
        val releases = JSONArray(connection.inputStream.bufferedReader().use { it.readText() })
        return List(releases.length()) { releases.getJSONObject(it).getString("tag_name") }
    } finally {
        connection.disconnect()
    }
}

/** The highest version among [tags] above [installed], without its "v"; tags of any other form are ignored. */
internal fun newerRelease(
    installed: String,
    tags: List<String>,
): String? {
    val own = versionOf("v$installed") ?: return null
    return tags
        .mapNotNull(::versionOf)
        .maxWithOrNull(VERSION_ORDER)
        ?.takeIf { VERSION_ORDER.compare(it, own) > 0 }
        ?.joinToString(".")
}

private fun versionOf(tag: String): List<Int>? =
    RELEASE_TAG
        .matchEntire(tag)
        ?.destructured
        ?.toList()
        ?.map(String::toInt)

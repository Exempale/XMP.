package io.exempale.xmp

import android.content.Context
import io.exempale.provider.Results
import io.exempale.provider.Sources
import kotlin.math.abs
import kotlinx.coroutines.*

internal const val ALL_SOURCES = "all"

internal fun playbackSources(context: Context): List<String> {
    val sync = connectedSyncSources(context)
    return if (Sources.YANDEX !in sync && context.getSharedPreferences("private", 0).contains("auth"))
        listOf(Sources.YANDEX) + sync
    else sync
}

private val spaces = Regex("\\s+")
internal fun String.recordingText() = trim().lowercase().replace('ё', 'е').replace(spaces, " ")

internal data class Recording(val title: String, val artist: String, val ms: Long) {
    val names = title.recordingText() to artist.recordingText()
    fun matches(other: Recording) =
        ms > 0 && other.ms > 0 && abs(ms - other.ms) <= 2000 &&
            names.first.isNotEmpty() && names.second.isNotEmpty() && names == other.names
}

internal fun Track.recording() = Recording(title, artist, ms)

internal class RecordingSet {
    private val seen = mutableMapOf<Pair<String, String>, MutableList<Recording>>()

    fun add(item: Recording): Boolean {
        if (item.ms <= 0) return true
        val group = seen.getOrPut(item.names) { mutableListOf() }
        if (group.any(item::matches)) return false
        group.add(item)
        return true
    }
}

internal fun unifiedTracks(local: List<Song>, rows: List<io.exempale.provider.Remote>, query: String): List<Song> {
    val term = query.recordingText()
    val words = term.split(' ')
    val byId = rows.map { it.source to it.id }.toSet()
    val matches = local.filter {
        val t = it.track
        val text = (t.artist + " " + t.title + " " + t.album).recordingText()
        words.all(text::contains) || (t.source to t.remote) in byId
    }
    val seen = RecordingSet()
    return (matches + rows.map { it.asSong() })
        .distinctBy { trackKey(it.track.source, it.track.remote) ?: it.track.id }
        .map { song ->
            val t = song.track
            val title = t.title.recordingText()
            val artist = t.artist.recordingText()
            val relevance = when (term) {
                title, "$artist $title", "$title $artist" -> 4
                artist -> 3
                else -> if (title.startsWith(term)) 2 else if (term in title) 1 else 0
            }
            song to (relevance * 4 + (if (song.path != null) 2 else 0) + (if (t.liked) 1 else 0))
        }
        .sortedByDescending { it.second }
        .map { it.first }
        .filter { seen.add(it.track.recording()) }
}

internal data class CatalogPage(val results: Results, val failed: List<String>)

private fun <T> interleave(groups: List<List<T>>) = buildList {
    for (i in 0 until (groups.maxOfOrNull { it.size } ?: 0))
        groups.forEach { it.getOrNull(i)?.let(::add) }
}

internal suspend fun searchCatalogs(
    sources: List<String>,
    onPartial: (Results) -> Unit = {},
    search: suspend (String) -> Results,
): CatalogPage = coroutineScope {
    val pages = arrayOfNulls<Results>(sources.size)
    fun merged(): Results {
        val available = pages.filterNotNull()
        return Results(
            songs = interleave(available.map { it.songs }),
            artists = interleave(available.map { it.artists }),
            albums = interleave(available.map { it.albums }),
        )
    }
    val pending = sources.map { source ->
        async {
            try {
                withTimeoutOrNull(7000) { search(source) }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            }
        }
    }.withIndex().associate { it.index to it.value }.toMutableMap()
    // Deliver fast catalogs immediately. Merge in source order regardless of latency.
    while (pending.isNotEmpty()) {
        val index = kotlinx.coroutines.selects.select<Int> {
            for ((i, job) in pending) job.onAwait { result ->
                pages[i] = result
                i
            }
        }
        pending.remove(index)
        if (pages[index] != null && pending.isNotEmpty()) onPartial(merged())
    }
    CatalogPage(merged(), sources.filterIndexed { index, _ -> pages[index] == null })
}

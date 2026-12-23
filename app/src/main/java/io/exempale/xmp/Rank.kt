package io.exempale.xmp

import kotlin.math.*
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll

private fun within(s: String, n: Int?): Boolean {
    if (n == null || s.isBlank()) return true
    val parts = s.split("-")
    return n >= (parts.first().trim().toIntOrNull() ?: 0) &&
        n <= (parts.getOrNull(1)?.trim()?.toIntOrNull() ?: Int.MAX_VALUE)
}

fun isNew(song: Song) = song.path == null && !song.track.liked && song.countPlayed == 0

val Profile.onlyNew: Boolean get() = values[0] == 100 || values[8] == 0

private fun Profile.allowsHistory(played: Boolean) = !played || (values[7] > 0 && !onlyNew)

fun freshnessAllows(fresh: Boolean, p: Profile): Boolean =
    when {
        p.onlyNew -> fresh
        p.values[0] == 0 -> !fresh
        else -> true
    }

fun rank(
    library: List<Song>,
    p: Profile,
    seed: Song?,
    mix: Int,
    online: Set<String>,
    now: Long = System.currentTimeMillis(),
): List<Song> {
    if (p.onlyNew || !p.downloaded) return emptyList()
    val v = p.values.map { it / 100.0 }
    val f =
        p.filters.map { s -> s.lowercase().split(",").map { it.trim() }.filter { it.isNotBlank() } }
    val favorites = library.filter { it.track.liked }
    val artists = favorites.map { it.track.artist }.toSet()
    val anchor = seed ?: favorites.maxByOrNull { it.lastAt ?: 0 }
    val taste = favorites.groupingBy { it.track.genre }.eachCount()
    val ranked =
        library
            .filter { s ->
                val t = s.track
                s.path != null &&
                    !t.banned && p.allowsHistory(s.countPlayed > 0) &&
                    freshnessAllows(isNew(s), p) &&
                    (t.liked ||
                        p.own ||
                        (trackKey(t.source, t.remote) in online || t.id in online) && p.mode != "OFFLINE") &&
                    within(p.filters[0], s.bpm) &&
                    within(p.filters[1], t.year) &&
                    (t.language == null || f[5].isEmpty() || t.language.lowercase() in f[5]) &&
                    (t.vocals == null || f[6].isEmpty() || t.vocals.lowercase() in f[6]) &&
                    t.artist.lowercase() !in f[4] &&
                    (t.genre == null ||
                        ((f[2].isEmpty() || t.genre.lowercase() in f[2]) &&
                            t.genre.lowercase() !in f[3]))
            }
            .map { s ->
                val t = s.track
                val age = ((now - (s.lastAt ?: 0)) / 3600000.0).coerceAtLeast(0.0)
                val fresh = if (isNew(s)) 1.0 else 0.0
                val similar =
                    listOfNotNull(
                            if (t.artist == anchor?.track?.artist) 1.0 else 0.0,
                            if (t.genre != null && anchor?.track?.genre != null)
                                if (t.genre == anchor.track.genre) 1.0 else 0.0
                            else null,
                            similarity(anchor?.spectrum, s.spectrum),
                            anchor?.energy?.let { a -> s.energy?.let { 1.0 - abs(a - it) } },
                            anchor?.bass?.let { a -> s.bass?.let { 1.0 - abs(a - it) } },
                            anchor?.bpm?.let { a -> s.bpm?.let { exp(-abs(a - it) / 40.0) } },
                        )
                        .average()
                val energy =
                    when (mix) {
                        4 -> 1.0
                        5 -> 0.0
                        else -> v[2]
                    }
                val completion =
                    ((s.heardMs ?: 0).toDouble() / max(1.0, t.ms.toDouble() * s.countPlayed))
                        .coerceAtMost(1.0)
                val score =
                    (if (t.liked) 1.0 else 0.0) +
                        (if ((trackKey(t.source, t.remote) in online || t.id in online) && p.mode != "OFFLINE")
                            if (p.mode == "ONLINE") 5.0 else 2.0
                        else 0.0) +
                        (if (t.artist in artists && mix == 2) 5.0 else 0.0) +
                        similar * (if (mix == 1) 5.0 else 2 * v[1]) +
                        fresh * (if (mix == 3) 5.0 else 4 * (v[0] - .5)) +
                        ln(1.0 + (t.genre?.let { taste[it] } ?: 0)) * v[1] +
                        completion +
                        ln(1 + s.lists.toDouble()) * .5 - 3.0 * s.skips / max(1, s.countPlayed) +
                        ln(1 + s.countPlayed.toDouble()) * .18 -
                        exp(-age / 48) * (v[8] + (1 - v[7]) * 4) -
                        (s.energy?.let { abs(energy - it) * if (mix in 4..5) 6 else 2 } ?: 0.0) -
                        (s.bass?.let { abs(v[6] - it) } ?: 0.0) -
                        (t.mood?.let { abs(v[3] - it / 100.0) * abs(v[3] - .5) * 5 } ?: 0.0) -
                        (t.popularity?.let { abs(v[5] - it / 100.0) * abs(v[5] - .5) * 4 } ?: 0.0) -
                        (if (t.id == seed?.track?.id) 100.0 else 0.0)
                s to score
            }
            .sortedByDescending { it.second }
            .map { it.first }
    if (v[4] < .25) return ranked
    val pool = java.util.LinkedList(ranked)
    return buildList {
        while (pool.isNotEmpty()) {
            val prev = lastOrNull()?.track
            val i =
                pool.take(1 + (v[4] * 6).toInt()).indexOfFirst {
                    prev != null &&
                        it.track.id != seed?.track?.id &&
                        it.track.artist != prev.artist &&
                        (it.track.genre == null || it.track.genre != prev?.genre)
                }
            add(pool.removeAt(i.coerceAtLeast(0)))
        }
    }
}

fun matchCandidates(library: List<Song>, rows: List<io.exempale.provider.Remote>): Set<String> {
    val local = library.filter { it.path != null }.groupBy { it.track.title.lowercase() }
    return rows
        .flatMap { r ->
            listOfNotNull(
                trackKey(r.source, r.id),
                local[r.title.lowercase()]
                    ?.singleOrNull { matches(it.track, r.title, r.artist, r.ms) }
                    ?.track
                    ?.id,
            )
        }
        .toSet()
}

/**
 * Строка «Похожие треки» для трека, стоящего в плеере. Лайки и связь с Яндексом не требуются: если
 * у трека нет remote, он опознаётся поиском по названию и артисту. При любой неудаче включается
 * общая волна сервиса, чтобы рекомендации не пропадали.
 */
suspend fun seedRemote(
    api: io.exempale.provider.MusicProvider,
    seed: Song?,
): List<io.exempale.provider.Remote> {
    val id =
        seed?.track?.remote
            ?: seed
                ?.track
                ?.takeIf { it.title.isNotBlank() }
                ?.let { t ->
                    runCatching {
                            api.search("${t.artist} ${t.title}".trim()).songs.firstOrNull()?.id
                        }
                        .getOrNull()
                }
            ?: return api.wave()
    return runCatching { api.similar(id) }.getOrElse { api.wave() }
}

fun discovery(
    rows: List<io.exempale.provider.Remote>,
    library: List<Song>,
    p: Profile,
    played: Set<String> = emptySet(),
    includeFrequent: Boolean = false,
): List<io.exempale.provider.Remote> {
    val byRemote = library.filter { it.track.remote != null }.associateBy { it.track.source to it.track.remote }
    val favorites = library.filter {
        !it.track.banned && (it.track.liked || (includeFrequent && it.countPlayed - it.skips >= 3))
    }
    val artists = favorites.map { it.track.artist }.toSet()
    val taste = favorites.mapNotNull { it.track.genre }.groupingBy { it.lowercase() }.eachCount()
    val excluded = p.filters[4].split(",").map { it.trim().lowercase() }.toSet()
    val blocked = p.filters[3].split(",").map { it.trim().lowercase() }.toSet()
    val genres = p.filters[2].split(",").map { it.trim().lowercase() }.filter { it.isNotBlank() }
    return rows
        .distinctBy { it.source to it.id }
        .filter { r ->
            val saved = byRemote[r.source to r.id] ?: library.firstOrNull { matches(it.track,r.title,r.artist,r.ms) }
            val heard = trackKey(r.source, r.id) in played || (saved?.countPlayed ?: 0) > 0
            saved?.track?.banned != true &&
                (p.downloaded || saved?.path == null) &&
                p.allowsHistory(heard) &&
                freshnessAllows(remoteIsNew(r, library, played), p) &&
                r.artist.lowercase() !in excluded &&
                within(p.filters[1], r.year) &&
                (r.genre == null ||
                    (r.genre?.lowercase() !in blocked &&
                        (genres.isEmpty() || r.genre?.lowercase() in genres)))
        }
        .sortedByDescending { r ->
            val s = byRemote[r.source to r.id]
            val extraFit = (s?.bass?.let { 1 - abs(it - p.values[6]/100f) } ?: .5f) * 20 +
                (s?.track?.popularity?.let { 100 - abs(it - p.values[5]) } ?: 50) * .2 -
                (if (trackKey(r.source, r.id) in played) (100-p.values[7])*.35 else 0.0)
            val genreAffinity = r.genre?.lowercase()?.let { taste[it] } ?: 0
            val energyFit = s?.energy?.let { 1 - abs(it - p.values[2] / 100f) } ?: 0.5f
            val moodFit = s?.track?.mood?.let { 100 - abs(it - p.values[3]) } ?: 50
            (if (remoteIsNew(r, library, played)) p.values[0] else 100 - p.values[0]) +
                (if (r.artist in artists) p.values[1] else 0) +
                ln(1.0 + genreAffinity) * p.values[1] + extraFit + energyFit * 40 + moodFit * .3 - 20 * (s?.skips ?: 0)
        }
}

fun remoteIsNew(r: io.exempale.provider.Remote, library: List<Song>, played: Set<String>): Boolean =
    trackKey(r.source, r.id) !in played && library.none {
        ((it.track.source == r.source && it.track.remote == r.id) || matches(it.track, r.title, r.artist, r.ms) ||
            ((it.track.ms<=0 || r.ms<=0) && it.track.title.equals(r.title,true) && it.track.artist.equals(r.artist,true))) && !isNew(it)
    }

fun <T> diverseArtists(items: List<T>, artist: (T) -> String, previous: String? = null): List<T> {
    val groups = items.groupBy { artist(it).trim().lowercase() }
        .mapValues { java.util.ArrayDeque(it.value) }.toMutableMap()
    var last = previous?.trim()?.lowercase()
    return buildList {
        while (groups.isNotEmpty()) {
            val key = groups.keys.firstOrNull { it != last } ?: groups.keys.first()
            val group = groups.remove(key)!!
            add(group.removeFirst())
            if (group.isNotEmpty()) groups[key] = group
            last = key
        }
    }
}

suspend fun recommendationRows(api: io.exempale.provider.MusicProvider, library: List<Song>, seed: Song?, mix: Int): List<io.exempale.provider.Remote> =
    kotlinx.coroutines.coroutineScope {
        val anchors = library.filter { it.track.liked && it.track.remote != null }
            .distinctBy { it.track.artist.lowercase() }.shuffled().take(3)
        val requests = listOf(async { runCatching { if (mix == 1) seedRemote(api, seed) else api.wave() }.getOrDefault(emptyList()) }) +
            anchors.map { anchor -> async { runCatching { api.similar(requireNotNull(anchor.track.remote)) }.getOrDefault(emptyList()) } }
        diverseArtists(requests.awaitAll().flatten().distinctBy { it.id }, { it.artist })
    }


// A credited performer ID is authoritative. With incomplete metadata, require an exact name.
internal fun belongsToArtist(
    track: io.exempale.provider.Remote,
    artist: io.exempale.provider.Performer,
): Boolean {
    if (track.performers.isNotEmpty()) {
        return track.performers.any { performer ->
            if (artist.id != null && performer.id != null) performer.id == artist.id
            else performer.name.trim().equals(artist.name.trim(), ignoreCase = true)
        }
    }
    return track.artist.trim().equals(artist.name.trim(), ignoreCase = true)
}

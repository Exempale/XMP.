package io.exempale.xmp

import io.exempale.provider.Remote
import kotlin.math.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll

private fun within(s: String, n: Int?): Boolean {
    if (n == null || s.isBlank()) return true
    val parts = s.split("-")
    return n >= (parts.first().trim().toIntOrNull() ?: 0) &&
        n <= (parts.getOrNull(1)?.trim()?.toIntOrNull() ?: Int.MAX_VALUE)
}

fun isNew(song: Song) = song.path == null && !song.track.liked && song.countPlayed == 0

val Profile.onlyNew: Boolean
    get() = values[0] == 100 || values[8] == 0

private fun Profile.allowsHistory(played: Boolean) = !played || (values[7] > 0 && !onlyNew)

fun freshnessAllows(fresh: Boolean, p: Profile): Boolean =
    when {
        p.onlyNew -> fresh
        p.values[0] == 0 -> !fresh
        else -> true
    }

private fun String.normal() = trim().lowercase()

private fun String.credits() = split(',').map { it.normal() }.filter { it.isNotBlank() }

private fun Song.recentLike(now: Long): Double {
    if (!track.liked || track.banned) return 0.0
    val date = track.addedAt ?: return 0.0
    return exp(-(now - date).coerceAtLeast(0L) / (14.0 * 86_400_000))
}

// A recent save has more influence than a single play. Repeated skips reduce
// the signal, and the log scale prevents a large discography dominating the mix.
private class Taste(library: List<Song>, now: Long) {
    private val artists = mutableMapOf<String, Double>()
    private val genres = mutableMapOf<String, Double>()
    private val favorites = mutableSetOf<String>()
    private val energy = mutableMapOf<String, MutableList<Float>>()

    init {
        for (song in library) {
            val t = song.track
            if (t.banned) continue
            val completed = (song.countPlayed - song.skips).coerceAtLeast(0)
            val interest =
                (if (t.liked) 1.0 + 3 * song.recentLike(now) else 0.0) +
                    .55 * ln(1.0 + completed) +
                    .25 * ln(1.0 + song.lists) +
                    (if (song.path != null) .12 else 0.0) - .45 * ln(1.0 + song.skips)
            val credits = t.artist.credits()
            for (name in credits) {
                if (t.liked) favorites += name
                artists[name] = (artists[name] ?: 0.0) + interest
                song.energy?.let { energy.getOrPut(name) { mutableListOf() }.add(it) }
            }
            t.genre?.normal()?.let { genres[it] = (genres[it] ?: 0.0) + interest }
        }
    }

    fun affinity(artist: String, genre: String?, mix: Int, similarity: Int): Double {
        val names = artist.credits()
        val byArtist = names.maxOfOrNull { artists[it] ?: 0.0 } ?: 0.0
        val byGenre = genres[genre?.normal()] ?: 0.0
        val weight = similarity / 100.0
        return weight * (1.7 * ln(1 + max(0.0, byArtist)).coerceAtMost(3.0) +
            .9 * ln(1 + max(0.0, byGenre)).coerceAtMost(4.0)) +
            if (mix == 2 && names.any { it in favorites }) 6.0 else 0.0
    }

    fun energyEstimate(artist: String): Double? =
        artist.credits().firstNotNullOfOrNull { energy[it]?.average() }
}

private class WaveFilters(profile: Profile) {
    private val raw = profile.filters
    private val lists = raw.map { it.credits().toSet() }

    fun accepts(artist: String, genre: String?, year: Int?, song: Song?): Boolean {
        val t = song?.track
        val style = (t?.genre ?: genre)?.normal()
        return t?.banned != true &&
            artist.credits().none { it in lists[4] } &&
            artist.normal() !in lists[4] &&
            within(raw[0], song?.bpm) &&
            within(raw[1], t?.year ?: year) &&
            (style == null || ((lists[2].isEmpty() || style in lists[2]) && style !in lists[3])) &&
            (t?.language == null || lists[5].isEmpty() || t.language.normal() in lists[5]) &&
            (t?.vocals == null || lists[6].isEmpty() || t.vocals.normal() in lists[6])
    }
}

internal fun recommendationSeeds(
    library: List<Song>,
    profile: Profile,
    offset: Int = 0,
    now: Long = System.currentTimeMillis(),
): List<Song> {
    val filters = WaveFilters(profile)
    val choices =
        library
            .asSequence()
            .filter { song ->
                val t = song.track
                (t.liked || song.countPlayed > song.skips || (profile.own && song.path != null)) &&
                    filters.accepts(t.artist, t.genre, t.year, song)
            }
            .sortedByDescending {
                (if (it.track.liked) 3.0 else 0.0) +
                    5 * it.recentLike(now) +
                    ln(1.0 + (it.countPlayed - it.skips).coerceAtLeast(0)).coerceAtMost(2.0) -
                    it.skips.toDouble() / max(1, it.countPlayed)
            }
            .distinctBy { it.track.artist.normal() }
            .take(30)
            .toList()
    if (choices.size <= 3) return choices
    // Keep the strongest anchor and rotate the other two on queue extensions.
    return listOf(choices.first()) + List(2) { choices[1 + (offset + it) % (choices.size - 1)] }
}

internal fun <T> mixByFreshness(
    ranked: List<T>,
    profile: Profile,
    fresh: (T) -> Boolean,
    artist: (T) -> String,
    previous: String? = null,
): List<T> {
    val share = if (profile.onlyNew) 100 else profile.values[0].coerceIn(0, 100)
    val (new, known) = ranked.partition(fresh)
    val diversity = profile.values[4]
    val pool =
        listOf(new, known).map {
            (if (diversity >= 25) diverseArtists(it, artist, previous) else it).toMutableList()
        }
    val positions = intArrayOf(0, 0)
    return buildList {
        val recent = ArrayDeque<List<String>>()
        previous?.let { recent.addFirst(it.credits()) }
        val window = (diversity / 25).coerceIn(1, 4)
        while (true) {
            val preferNew = positions[0] < ((size + 1) * share + 50) / 100
            val group =
                when {
                    share > 0 &&
                        positions[0] < new.size &&
                        (preferNew || positions[1] == known.size) -> 0
                    share < 100 && positions[1] < known.size -> 1
                    else -> break
                }
            val candidates = pool[group]
            val index = positions[group]++
            if (diversity >= 25 && recent.isNotEmpty()) {
                // A duet also counts as a repeat of either performer. Search a
                // bounded prefix so variety cannot promote an arbitrary low score.
                val end = min(candidates.size, index + 2 + diversity / 15)
                var best = index
                var distance = -1
                for (i in index until end) {
                    val names = artist(candidates[i]).credits()
                    val gap = recent.indexOfFirst { it.any(names::contains) }
                        .let { if (it < 0) window else it }
                    if (gap > distance) {
                        best = i
                        distance = gap
                    }
                    if (gap == window) break
                }
                if (best != index) java.util.Collections.rotate(candidates.subList(index, best + 1), 1)
            }
            val item = candidates[index]
            add(item)
            recent.addFirst(artist(item).credits())
            if (recent.size > window) recent.removeLast()
        }
    }
}

fun rank(
    library: List<Song>,
    p: Profile,
    seed: Song?,
    mix: Int,
    online: Set<String>,
    now: Long = System.currentTimeMillis(),
    history: List<PlaybackHistory> = emptyList(),
): List<Song> {
    if (p.onlyNew || !p.downloaded) {
        return emptyList()
    }
    val v = p.values.map { it / 100.0 }
    val filters = WaveFilters(p)
    val taste = Taste(library, now)
    val recent = RecentTaste(history, now)
    val sound = SoundProfile(
        if (mix == 1 && seed != null) listOf(seed)
        else recommendationSeeds(library, p, now = now) + listOfNotNull(seed)
    )
    val ranked =
        library
            .filter { s ->
                val t = s.track
                s.path != null &&
                    !t.banned &&
                    p.allowsHistory(s.countPlayed > 0) &&
                    freshnessAllows(isNew(s), p) &&
                    (t.liked ||
                        p.own ||
                        (trackKey(t.source, t.remote) in online || t.id in online) &&
                            p.mode != "OFFLINE") &&
                    filters.accepts(t.artist, t.genre, t.year, s)
            }
            .map { s ->
                val t = s.track
                val age = ((now - (s.lastAt ?: 0)) / 3600000.0).coerceAtLeast(0.0)
                val unheard = s.countPlayed == 0 && !t.liked
                val similar = sound.fit(s)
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
                        (if (
                            (trackKey(t.source, t.remote) in online || t.id in online) &&
                                p.mode != "OFFLINE"
                        )
                            if (p.mode == "ONLINE") 5.0 else 2.0
                        else 0.0) +
                        taste.affinity(t.artist, t.genre, mix, p.values[1]) +
                        recent.score(t.title, t.artist, t.genre, p) +
                        similar * (if (mix == 1) 5.0 else 3.2 * v[1]) +
                        (if (unheard) (if (mix == 3) 6.0 else v[0] * 2) else 0.0) +
                        s.recentLike(now) * 2.5 * (1 - v[0] / 2) +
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
                        (it.track.genre == null || it.track.genre != prev.genre)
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

// Automatic continuation must not send a local file name to a catalog.
suspend fun seedRemote(
    api: io.exempale.provider.MusicProvider,
    seed: Song?,
): List<Remote> {
    val id = seed?.track?.remote ?: return api.wave()
    val similar = try {
        api.similar(id)
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        emptyList()
    }
    return similar.ifEmpty { api.wave() }
}

fun discovery(
    rows: List<Remote>,
    library: List<Song>,
    p: Profile,
    played: Set<String> = emptySet(),
    includeFrequent: Boolean = false,
    mix: Int = 0,
    now: Long = System.currentTimeMillis(),
    history: List<PlaybackHistory> = emptyList(),
    rankedFeed: Boolean = false,
): List<Remote> {
    if (rows.isEmpty()) return emptyList()
    val recent = RecentTaste(history, now)
    val byRemote =
        library
            .filter { it.track.remote != null }
            .associateBy { it.track.source to it.track.remote }
    val byTitle = library.groupBy { it.track.title.normal() }
    val taste = Taste(library, now)
    val filters = WaveFilters(p)
    val familiar = library.asSequence().filter { !isNew(it) }
        .flatMap { it.track.artist.credits() }.toSet()
    val energyTarget =
        when (mix) {
            4 -> 1.0
            5 -> 0.0
            else -> p.values[2] / 100.0
        }
    return rows
        .distinctBy { it.source to it.id }
        .mapIndexedNotNull { index, r ->
            val copies = byTitle[r.title.normal()].orEmpty()
            val saved =
                byRemote[r.source to r.id]
                    ?: copies.firstOrNull { matches(it.track, r.title, r.artist, r.ms) }
            val same = copies.filter { matches(it.track, r.title, r.artist, r.ms) }
            if (same.any { it.track.banned }) return@mapIndexedNotNull null
            val heard = trackKey(r.source, r.id) in played || (saved?.countPlayed ?: 0) > 0 ||
                same.any { it.countPlayed > 0 || trackKey(it.track.source, it.track.remote) in played }
            val fresh = !heard && (saved == null || isNew(saved)) && remoteIsNew(r, copies, played)
            if (
                !filters.accepts(r.artist, r.genre, r.year, saved) ||
                    (!p.downloaded && saved?.path != null) ||
                    !p.allowsHistory(heard) ||
                    !freshnessAllows(fresh, p)
            )
                return@mapIndexedNotNull null
            val track = saved?.track
            val energy = saved?.energy?.toDouble() ?: taste.energyEstimate(r.artist)
            val energyFit =
                energy?.let { (.5 - abs(it - energyTarget)) * (if (mix in 4..5) 7 else 2) } ?: 0.0
            val mood = track?.mood?.let { abs(it - p.values[3]) / 100.0 } ?: 0.0
            val popular = track?.popularity?.let { abs(it - p.values[5]) / 100.0 } ?: 0.0
            val bass = saved?.bass?.let { abs(it - p.values[6] / 100.0) } ?: 0.0
            val age = (now - (saved?.lastAt ?: 0L)).coerceAtLeast(0) / 3600000.0
            val score =
                taste.affinity(r.artist, track?.genre ?: r.genre, mix, p.values[1]) +
                    recent.score(r.title, r.artist, track?.genre ?: r.genre, p) +
                    (if (rankedFeed) 1.8 / (1.0 + index / 8.0) else 0.0) +
                    (saved?.recentLike(now) ?: 0.0) * 2 +
                    energyFit +
                    (if (mix == 3 && fresh) 6.0 else 0.0) +
                    (if (fresh && r.artist.credits().none { it in familiar })
                        (if (mix == 3) 4.0 else 1.5) * p.values[4] / 100.0 else 0.0) +
                    (if (includeFrequent && saved != null && saved.countPlayed - saved.skips >= 3)
                        1.0
                    else 0.0) +
                    (if (fresh) p.values[0] else 100 - p.values[0]) / 30.0 -
                    (if (heard) (100 - p.values[7]) / 25.0 else 0.0) -
                    exp(-age / 48) * p.values[8] / 25.0 -
                    3.0 * (saved?.skips ?: 0) / max(1, saved?.countPlayed ?: 0) -
                    mood * abs(p.values[3] - 50) / 20 -
                    popular * abs(p.values[5] - 50) / 25 -
                    bass
            r to score
        }
        .sortedByDescending { it.second }
        .map { it.first }
}

fun remoteIsNew(r: io.exempale.provider.Remote, library: List<Song>, played: Set<String>): Boolean =
    trackKey(r.source, r.id) !in played &&
        library.none {
            ((it.track.source == r.source && it.track.remote == r.id) ||
                matches(it.track, r.title, r.artist, r.ms) ||
                ((it.track.ms <= 0 || r.ms <= 0) &&
                    it.track.title.equals(r.title, true) &&
                    it.track.artist.equals(r.artist, true))) && !isNew(it)
        }

fun <T> diverseArtists(items: List<T>, artist: (T) -> String, previous: String? = null): List<T> {
    val groups =
        items
            .groupBy { artist(it).trim().lowercase() }
            .mapValues { java.util.ArrayDeque(it.value) }
            .toMutableMap()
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

suspend fun recommendationRows(
    api: io.exempale.provider.MusicProvider,
    library: List<Song>,
    seed: Song?,
    mix: Int,
    profile: Profile,
    offset: Int,
): List<Remote> =
    kotlinx.coroutines.coroutineScope {
        // Keep local files and other services' metadata on-device. Only the selected
        // service's own IDs are sent to its similarity endpoint.
        val anchors =
            recommendationSeeds(
                library.filter {
                    it.track.source == profile.source && it.track.remote != null &&
                        (mix != 1 || it.track.remote != seed?.track?.remote)
                },
                profile,
                offset,
            )
        val requests =
            listOf(
                async {
                    try {
                        if (mix == 1) seedRemote(api, seed) else api.wave()
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        emptyList()
                    }
                }
            ) +
                anchors.map { song ->
                    async {
                        try {
                            val t = song.track
                            api.similar(requireNotNull(t.remote))
                        } catch (e: CancellationException) {
                            throw e
                        } catch (_: Exception) {
                            emptyList()
                        }
                    }
                }
        val liked =
            library
                .asSequence()
                .map { it.track }
                .filter {
                    it.source == profile.source && it.liked && !it.banned && it.remote != null
                }
                .sortedByDescending { it.addedAt }
                .take(60)
                .map { it.asRemote() }
                .toList()
        val results = requests.awaitAll()
        (fuseRecommendations(results) + liked).distinctBy { it.source to it.id }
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

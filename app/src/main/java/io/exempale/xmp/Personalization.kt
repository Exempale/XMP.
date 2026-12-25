package io.exempale.xmp

import io.exempale.provider.Remote
import kotlin.math.*

// Only a bounded, local window of completed listening events. A seek or a skip
// near the end is very different from rejecting a song in the first seconds.
internal class RecentTaste(history: List<PlaybackHistory>, now: Long) {
    private val artists = mutableMapOf<String, Double>()
    private val genres = mutableMapOf<String, Double>()
    private val fatigue = mutableMapOf<Pair<String, String>, Double>()

    init {
        for (h in history) {
            if (h.finished == false || h.id.startsWith("stream-") || h.heard <= 0) continue
            val artist = h.artist?.recordingText()?.takeIf { it.isNotBlank() } ?: continue
            val hours = (now - h.at).coerceAtLeast(0L) / 3600000.0
            val portion = h.duration?.takeIf { it > 0 }?.let { h.heard.toDouble() / it }
            val response = when {
                h.liked == true -> 2.0
                h.completed == true || (portion ?: 0.0) >= .82 -> 1.0
                h.skipped && h.heard < 25000 && (portion ?: 0.0) < .3 -> -1.7
                h.heard >= 60000 -> .35
                else -> 0.0
            }
            val weight = response * (.65 * exp(-hours / 3) + .35 * exp(-hours / 168))
            for (name in artist.split(',').map { it.trim() }.distinct())
                artists[name] = (artists[name] ?: 0.0) + weight
            h.genre?.recordingText()?.let { genres[it] = (genres[it] ?: 0.0) + weight }
            val key = h.title.orEmpty().recordingText() to artist
            fatigue[key] = (fatigue[key] ?: 0.0) + exp(-hours / 12) * if (response < 0) 2 else 1
        }
    }

    fun score(title: String, artist: String, genre: String?, profile: Profile): Double {
        val name = artist.recordingText()
        val byArtist = name.split(',').map { artists[it.trim()] ?: 0.0 }.average()
        val byGenre = genres[genre?.recordingText()] ?: 0.0
        val repeats = fatigue[title.recordingText() to name] ?: 0.0
        return profile.values[1] / 100.0 * (2.6 * tanh(byArtist / 2) + 1.3 * tanh(byGenre / 3)) -
            ln(1 + repeats) * (2 + (100 - profile.values[7]) / 24.0)
    }
}

// Decode each vector once per candidate. Missing measurements provide no evidence.
private class Sound(val song: Song) {
    val bands = song.spectrum?.split(',')?.map { it.toDoubleOrNull() ?: Double.NaN }
        ?.takeIf { it.isNotEmpty() && it.all(Double::isFinite) }

    fun fit(other: Sound): Double {
        val a = song
        val b = other.song
        var total = 0.0
        var mass = 0.0
        fun vote(value: Double, weight: Double) {
            total += weight * value.coerceIn(0.0, 1.0)
            mass += weight
        }
        if (bands != null && other.bands != null && bands.size == other.bands.size)
            vote(bands.indices.sumOf { bands[it] * other.bands[it] }, 2.0)
        if (a.bpm != null && b.bpm != null) {
            val delta = minOf(abs(a.bpm - b.bpm), abs(2 * a.bpm - b.bpm), abs(a.bpm - 2 * b.bpm))
            vote(exp(-delta / 24.0), 1.3)
        }
        if (a.energy != null && b.energy != null) vote(1.0 - abs(a.energy - b.energy), 1.3)
        if (a.bass != null && b.bass != null) vote(1.0 - abs(a.bass - b.bass), .8)
        if (a.tonal != null && b.tonal != null) vote(if (a.tonal == b.tonal) 1.0 else .45, .5)
        if (a.track.genre != null && b.track.genre != null)
            vote(if (a.track.genre.equals(b.track.genre, true)) 1.0 else 0.0, 1.5)
        if (a.track.artist.equals(b.track.artist, true)) vote(1.0, 1.0)
        return total / (mass + 1.0)
    }
}

internal class SoundProfile(seeds: List<Song>) {
    private val anchors = seeds.distinctBy { it.track.id }.map(::Sound)

    fun fit(song: Song): Double {
        if (anchors.isEmpty()) return 0.0
        val candidate = Sound(song)
        val scores = anchors.map { it.fit(candidate) }
        // Keep distinct tastes separate, e.g. ambient and drum and bass.
        return .72 * scores.max() + .28 * scores.average()
    }
}

// Reciprocal rank fusion. Agreement between independent seeds matters more
// than the number of copies returned by any single endpoint.
internal fun fuseRecommendations(groups: List<List<Remote>>): List<Remote> {
    val scores = linkedMapOf<Pair<String, String>, Double>()
    val rows = mutableMapOf<Pair<String, String>, Remote>()
    groups.forEachIndexed { index, group ->
        group.distinctBy { it.source to it.id }.forEachIndexed { rank, row ->
            val key = row.source to row.id
            rows.putIfAbsent(key, row)
            scores[key] = (scores[key] ?: 0.0) + (if (index == 0) .75 else 1.0) / (8 + rank)
        }
    }
    return scores.keys.sortedByDescending { scores[it] }.map { rows.getValue(it) }
}

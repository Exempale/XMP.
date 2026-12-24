package io.exempale.provider

import java.time.Instant
import kotlinx.serialization.json.*
import retrofit2.HttpException

/** One instance per explicit press of Я. Волна. Never reused by XMP recommendation jobs. */
class PersonalRadio(val provider: Yandex) {
    private var session: String? = null
    private var legacy = false
    private val queue = ArrayDeque<String>()
    private val buffered = ArrayDeque<RadioTrack>()

    suspend fun next(limit: Int, excluded: Set<String>): List<RadioTrack> {
        require(limit > 0)
        if (buffered.isEmpty()) {
            val current = session
            val data =
                try {
                    when {
                        legacy -> null
                        current == null ->
                            provider.rotorPage(
                                "new",
                                buildJsonObject {
                                    putJsonArray("seeds") { add("user:onyourwave") }
                                    put("includeTracksInResponse", true)
                                    putJsonArray("queue") {}
                                },
                            )
                        else ->
                            provider.rotorPage(
                                "$current/tracks",
                                buildJsonObject {
                                    putJsonArray("queue") { queue.forEach { add(it) } }
                                },
                            )
                    }
                } catch (e: HttpException) {
                    // Older servers only expose the station endpoint. Never hide account/network
                    // errors.
                    if (current != null || e.code() !in setOf(404, 405, 501)) throw e
                    legacy = true
                    null
                }
            val rows =
                if (data == null) provider.wave(queue.lastOrNull())
                else {
                    val id = data.str("radioSessionId") ?: current
                    if (id == null || !id.matches(Regex("[a-zA-Z0-9_:-]{1,256}")))
                        throw ProviderException("Яндекс не вернул идентификатор волны")
                    session = id
                    data.array("sequence").mapNotNull {
                        (it as? JsonObject)?.get("track")?.let(::parse)
                    }
                }
            val batch = data?.str("batchId")
            for (row in rows.distinctBy { it.id }) {
                if (row.id !in excluded && row.id !in queue)
                    buffered.addLast(RadioTrack(row, batch))
                queue.addLast(row.id)
                if (queue.size > 40) queue.removeFirst()
            }
        }
        return buildList {
            while (size < limit && buffered.isNotEmpty()) {
                val item = buffered.removeFirst()
                if (item.track.id !in excluded) add(item)
            }
        }
    }

    suspend fun report(event: RadioEvent) {
        val id = session ?: return
        val body = buildJsonObject {
            event.batch?.let { put("batchId", it) }
            putJsonObject("event") {
                put("type", event.type)
                put("timestamp", event.time.toString())
                event.track?.let { put("trackId", it) }
                event.heardMs?.let { put("totalPlayedSeconds", it.coerceAtLeast(0) / 1000.0) }
            }
        }
        provider.rotor("$id/feedback", body).close()
    }
}

data class RadioTrack(val track: Remote, val batch: String?)

data class RadioEvent(
    val type: String,
    val batch: String?,
    val track: String? = null,
    val heardMs: Long? = null,
    val time: Instant = Instant.now(),
)

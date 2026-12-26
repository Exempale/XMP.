package io.exempale.xmp

import android.content.Context
import kotlinx.coroutines.*

internal class LyricsSession(
    private val scope: CoroutineScope,
    private val lookup: (Track) -> List<Verse>,
) {
    constructor(context: Context, scope: CoroutineScope) : this(scope, { loadWords(context, it) })

    private var activeId: String? = null
    private var pending: Deferred<List<Verse>>? = null
    var enabled = false

    fun existing(id: String) = pending?.takeIf { id == activeId }

    fun stop() {
        pending?.cancel()
        pending = null
        activeId = null
    }

    fun start(track: Track) {
        if (!enabled || track.id == activeId || track.id.startsWith("stream-podcast-")) return
        stop()
        activeId = track.id
        pending = scope.async(Dispatchers.IO) {
            try {
                lookup(track)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                emptyList()
            }
        }
    }
}

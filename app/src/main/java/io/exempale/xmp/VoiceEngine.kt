package io.exempale.xmp

import android.content.Context
import android.content.res.AssetManager
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal object VoiceEngine {
    init { System.loadLibrary("xmpvoice") }
    external fun open(assets: AssetManager): Long
    external fun decode(handle: Long, pcm: FloatArray): ByteArray?
    external fun close(handle: Long)
}

// Downmix and average input frames into 16 kHz bins without accumulating clock drift.
internal class VoiceSamples(private val emit: (FloatArray) -> Unit) {
    private var data = FloatArray(16000 * 12)
    private var used = 0
    private var phase = 0
    private var total = 0f
    private var frames = 0
    @Synchronized fun accept(buffer: ByteBuffer, rate: Int, channels: Int) {
        if (rate < 8000 || channels !in 1..16) return
        val samples = buffer.duplicate().order(ByteOrder.nativeOrder()).asShortBuffer()
        while (samples.remaining() >= channels) {
            var sum = 0
            repeat(channels) { sum += samples.get().toInt() }
            total += sum / (32768f * channels)
            frames++
            phase += 16000
            if (phase >= rate) {
                val value = total / frames
                total = 0f
                frames = 0
                while (phase >= rate) {
                    phase -= rate
                    data[used++] = value
                    if (used == data.size) {
                        emit(data)
                        data = FloatArray(16000 * 12)
                        used = 0
                    }
                }
            }
        }
    }

    @Synchronized fun finish() {
        if (used >= 16000) emit(data.copyOf(used))
        used = 0
    }
}

internal data class VoiceResult(val id: String, val text: String = "", val failed: Boolean = false)
internal val voiceResult = MutableStateFlow(VoiceResult(""))
private val inferenceLock = Mutex()

internal class LyricsSession(private val context: Context, private val scope: CoroutineScope) {
    private var task: Job? = null
    private var activeId: String? = null
    @Volatile private var sink: VoiceSamples? = null
    private var queue: Channel<FloatArray>? = null
    var enabled = false
    var recognition = true
    var pending: Deferred<List<Verse>>? = null
        private set

    fun existing(id: String) = pending?.takeIf { id == activeId }

    fun stop() {
        sink = null
        queue?.cancel()
        queue = null
        task?.cancel()
        pending?.cancel()
        pending = null
        activeId = null
        voiceResult.value = VoiceResult("")
    }

    fun accept(buffer: ByteBuffer, rate: Int, channels: Int) {
        sink?.accept(buffer, rate, channels)
    }

    fun finish() {
        sink?.finish()
        queue?.close()
    }

    fun start(track: Track) {
        if (!enabled || track.id == activeId || track.id.startsWith("stream-podcast-")) return
        stop()
        activeId = track.id
        val chunks = Channel<FloatArray>(3)
        queue = chunks
        val samples = VoiceSamples { chunks.trySend(it) }
        if (recognition && !Audio.saving) sink = samples
        val lookup = scope.async(Dispatchers.IO) {
            try {
                loadWords(context, track)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                emptyList()
            }
        }
        pending = lookup
        task = scope.launch {
            if (lookup.await().isNotEmpty() || sink !== samples) {
                if (sink === samples) sink = null
                chunks.cancel()
                return@launch
            }
            voiceResult.value = VoiceResult(track.id)
            try {
                withContext(Dispatchers.Default) {
                    inferenceLock.withLock {
                        var handle = 0L
                        var lines = emptyList<String>()
                        try {
                            for (chunk in chunks) {
                                ensureActive()
                                if (Audio.saving || chunk.none { kotlin.math.abs(it) > .005f }) continue
                                if (handle == 0L) handle = VoiceEngine.open(context.assets)
                                check(handle != 0L)
                                val bytes = checkNotNull(VoiceEngine.decode(handle, chunk))
                                val text = bytes.toString(Charsets.UTF_8).trim()
                                if (text.isBlank() || text == lines.lastOrNull()) continue
                                lines = (lines + text).takeLast(100)
                                val current = VoiceResult(track.id, lines.joinToString("\n"))
                                withContext(Dispatchers.Main) { voiceResult.value = current }
                            }
                        } finally {
                            if (handle != 0L) VoiceEngine.close(handle)
                        }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: LinkageError) {
                voiceResult.value = VoiceResult(track.id, failed = true)
            } catch (_: Exception) {
                voiceResult.value = VoiceResult(track.id, failed = true)
            } finally {
                if (sink === samples) sink = null
                chunks.cancel()
            }
        }
    }
}

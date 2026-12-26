package io.exempale.xmp

import androidx.core.net.toUri

import android.content.Context
import android.media.*
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.audio.*
import androidx.work.*
import java.nio.*
import kotlin.math.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
class Reactive(c: Context) : DefaultRenderersFactory(c) {
    @Volatile internal var lyrics: LyricsSession? = null
    override fun buildAudioSink(
        context: Context,
        enableFloatOutput: Boolean,
        enableAudioTrackPlaybackParams: Boolean,
    ): AudioSink {
        val tee =
            TeeAudioProcessor(
                object : TeeAudioProcessor.AudioBufferSink {
                    var pcm = false
                    var rate = 0
                    var channels = 0
                    var at = 0L
                    var low = 0f

                    override fun flush(sampleRateHz: Int, channelCount: Int, encoding: Int) {
                        pcm = encoding == 2
                        rate = sampleRateHz
                        channels = channelCount
                        low = 0f
                    }

                    override fun handleBuffer(buffer: ByteBuffer) {
                        if (Audio.saving) return
                        if (pcm) lyrics?.accept(buffer, rate, channels)
                        val time = android.os.SystemClock.elapsedRealtime()
                        if (!pcm || time - at < 32) return
                        at = time
                        val data = buffer.order(ByteOrder.nativeOrder()).asShortBuffer()
                        var sum = 0f
                        for (i in 0 until data.limit()) {
                            val x = data[i] / 32768f
                            low += .015f * (x - low)
                            sum += x * x + 4 * low * low
                        }
                        Audio.meter.value =
                            (sqrt(sum / max(1, data.limit())) * 1.65f).coerceIn(0f, 1f)
                    }
                }
            )
        return DefaultAudioSink.Builder(context).setAudioProcessors(arrayOf(tee)).build()
    }
}

fun analyzeLater(c: Context) {
    WorkManager.getInstance(c)
        .enqueueUniqueWork(
            "analysis",
            ExistingWorkPolicy.APPEND_OR_REPLACE,
            OneTimeWorkRequestBuilder<Analyze>()
                .setConstraints(Constraints.Builder().setRequiresBatteryNotLow(true).build())
                .build(),
        )
}

class Analyze(c: Context, p: WorkerParameters) : CoroutineWorker(c, p) {
    override suspend fun doWork(): Result =
        withContext(Dispatchers.Default) {
            val dao = (applicationContext as Xmp).repo.dao
            for (s in dao.songs().first().filter { it.path != null && it.revision != 3 }) {
                ensureActive()
                if (PowerSaver.active(applicationContext.settings.data.first(), PowerSaver.battery.value) &&
                    !applicationContext.getSystemService(android.os.BatteryManager::class.java).isCharging) {
                    WorkManager.getInstance(applicationContext).enqueueUniqueWork(
                        "analysis-on-charge", ExistingWorkPolicy.KEEP,
                        OneTimeWorkRequestBuilder<Analyze>()
                            .setConstraints(Constraints.Builder().setRequiresCharging(true).build()).build()
                    )
                    return@withContext Result.success()
                }
                try {
                    val feat = decode(applicationContext,s.track.id, requireNotNull(s.path))
                    if (dao.find(s.track.id) != null) dao.feature(feat)
                } catch (e: Exception) {
                    ensureActive()
                    android.util.Log.w("XMP","Analysis failed: "+e.javaClass.simpleName)
                }
            }
            Result.success()
        }
}

class Measure(val rate: Int) {
    private val fft = Spectrum(rate)
    private val alpha = 1 - exp(-2 * PI * 150 / rate)
    var n = 0
    var sum = 0.0
    var bass = 0.0
    var low = 0.0
    var window = 0.0
    val env = mutableListOf<Double>()

    fun sample(x: Double) {
        fft.add(x)
        low += alpha * (x - low)
        bass += low * low
        sum += x * x
        window += x * x
        if (++n % (rate / 100) == 0) {
            env.add(sqrt(window))
            window = 0.0
        }
    }

    fun result(id: String): TrackAudioFeatures {
        require(n > 0)
        val db = 10 * log10(max(sum / n, 1e-10))
        val onset = env.zipWithNext { a, b -> max(0.0, b - a - .15 * b) }
        val power = onset.sumOf { it * it }
        val lag =
            if (env.size > 800 && power > .01 && power > env.sumOf { it * it } * .0005)
                (33..100)
                    .map { k ->
                        k to (k until onset.size).sumOf { onset[it] * onset[it - k] } / power
                    }
                    .maxByOrNull { it.second }
                    ?.takeIf { it.second > .28 }
                    ?.first
            else null
        return TrackAudioFeatures(
            id,
            ((db + 45) / 42).toFloat().coerceIn(0f, 1f),
            (bass / max(sum, 1e-10)).toFloat(),
            db.toFloat(),
            lag?.let { (6000.0 / it).roundToInt() },
            fft.centroid(),
            fft.vector(),
            fft.key(),
            3,
        )
    }
}

suspend fun decode(context:Context,id: String, path: String): TrackAudioFeatures {
    val ex = MediaExtractor()
    try {
        if(path.startsWith("content:")) ex.setDataSource(context,path.toUri(),null)
        else ex.setDataSource(path)
        val i =
            (0 until ex.trackCount).first {
                ex.getTrackFormat(it).getString("mime")?.startsWith("audio/") == true
            }
        ex.selectTrack(i)
        val format = ex.getTrackFormat(i)
        val codec = MediaCodec.createDecoderByType(requireNotNull(format.getString("mime")))
        try {
            codec.configure(format, null, null, 0)
            codec.start()
            val info = MediaCodec.BufferInfo()
            var channels = format.getInteger("channel-count")
            var m = Measure(format.getInteger("sample-rate"))
            var encoding = 2
            var eof = false
            var idle = 0
            while (m.n < m.rate * 40 && idle++ < 400) {
                currentCoroutineContext().ensureActive()
                if (!eof) {
                    val index = codec.dequeueInputBuffer(5000)
                    if (index >= 0) {
                        val size = ex.readSampleData(requireNotNull(codec.getInputBuffer(index)), 0)
                        eof = size < 0
                        codec.queueInputBuffer(
                            index,
                            0,
                            max(size, 0),
                            max(0L, ex.sampleTime),
                            if (eof) 4 else 0,
                        )
                        if (!eof) ex.advance()
                    }
                }
                val out = codec.dequeueOutputBuffer(info, 5000)
                if (out == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    val f = codec.outputFormat
                    channels = f.getInteger("channel-count")
                    if (f.containsKey("pcm-encoding")) encoding = f.getInteger("pcm-encoding")
                    m = Measure(f.getInteger("sample-rate"))
                }
                if (out >= 0) {
                    idle = 0
                    val b =
                        requireNotNull(codec.getOutputBuffer(out))
                            .order(ByteOrder.nativeOrder())
                    when(encoding) {
                        2 -> b.asShortBuffer().let { data -> for(j in 0 until data.limit() step channels) m.sample(data[j]/32768.0) }
                        4 -> b.asFloatBuffer().let { data -> for(j in 0 until data.limit() step channels) m.sample(data[j].toDouble()) }
                        else -> error("PCM $encoding")
                    }
                    codec.releaseOutputBuffer(out, false)
                    if (info.flags and 4 != 0) break
                }
            }
            return m.result(id)
        } finally {
            codec.release()
        }
    } finally {
        ex.release()
    }
}

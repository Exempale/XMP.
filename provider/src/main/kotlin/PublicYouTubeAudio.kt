package io.exempale.provider

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.RequestBody.Companion.toRequestBody
import org.schabi.newpipe.extractor.NewPipe
import org.schabi.newpipe.extractor.downloader.Downloader
import org.schabi.newpipe.extractor.downloader.Request
import org.schabi.newpipe.extractor.downloader.Response
import org.schabi.newpipe.extractor.stream.StreamInfo
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

internal object PublicYouTubeAudio {
    private val ready by lazy {
        val http = OkHttpClient()
        NewPipe.init(object : Downloader() {
            override fun execute(request: Request): Response {
                val method = request.httpMethod()
                val builder = okhttp3.Request.Builder().url(request.url())
                request.headers().forEach { (name, values) -> values.forEach { builder.addHeader(name, it) } }
                builder.method(method, request.dataToSend()?.toRequestBody()
                    ?: if (method == "POST") ByteArray(0).toRequestBody() else null)
                http.newCall(builder.build()).execute().use {
                    return Response(it.code, it.message, it.headers.toMultimap(), it.body?.string().orEmpty(), it.request.url.toString())
                }
            }
        })
    }

    suspend fun formats(id: String): List<AudioVariant> = withContext(Dispatchers.IO) {
        ready
        require(id.matches(Regex("[A-Za-z0-9_-]{11}")))
        val info = StreamInfo.getInfo("https://www.youtube.com/watch?v=$id")
        info.audioStreams.mapNotNull { stream ->
            val url = stream.content.toHttpUrlOrNull() ?: return@mapNotNull null
            if (!url.isHttps || !url.host.endsWith(".googlevideo.com") || !stream.isUrl) return@mapNotNull null
            val codec = when (stream.format?.suffix) {
                "m4a" -> "m4a"
                "webm" -> "opus"
                else -> return@mapNotNull null
            }
            AudioVariant(codec, stream.averageBitrate.coerceAtLeast(1), url.toString(), false, Sources.YOUTUBE)
        }
    }
}

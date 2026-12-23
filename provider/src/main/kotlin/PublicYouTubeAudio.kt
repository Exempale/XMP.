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

internal fun isYouTubeAudioUrl(raw: String): Boolean {
    val url = raw.toHttpUrlOrNull() ?: return false
    return url.isHttps && url.host.endsWith(".googlevideo.com") && url.username.isEmpty() && url.password.isEmpty()
}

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
        val info = try {
            StreamInfo.getInfo("https://www.youtube.com/watch?v=$id")
        } catch (e: org.schabi.newpipe.extractor.exceptions.SignInConfirmNotBotException) {
            throw ProviderException("YouTube требует подтверждения входа для публичного потока", 401)
        } catch (e: org.schabi.newpipe.extractor.exceptions.ReCaptchaException) {
            throw ProviderException("YouTube требует проверку в браузере", 403)
        }
        info.audioStreams.mapNotNull { stream ->
            val url = stream.content
            if (!stream.isUrl || !isYouTubeAudioUrl(url)) return@mapNotNull null
            val codec = when (stream.format?.suffix) {
                "m4a" -> "m4a"
                "webm" -> "opus"
                else -> return@mapNotNull null
            }
            AudioVariant(codec, stream.averageBitrate.coerceAtLeast(1), url, false, Sources.YOUTUBE)
        }
    }
}

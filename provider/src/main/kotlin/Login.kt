package io.exempale.provider

import java.security.*
import java.util.Base64
import kotlinx.serialization.json.*
import okhttp3.*
import okhttp3.HttpUrl.Companion.toHttpUrl

private fun encode(bytes: ByteArray) = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)

internal fun challenge(secret: String) =
    encode(MessageDigest.getInstance("SHA-256").digest(secret.toByteArray()))

class LoginFailure(val reason: String) : Exception()

class Login(val client: String) {
    private val verifier = encode(ByteArray(48).also { SecureRandom().nextBytes(it) })

    init {
        require(client.matches(Regex("[a-zA-Z0-9_-]{8,128}")))
    }

    val url =
        "https://oauth.yandex.ru/authorize"
            .toHttpUrl()
            .newBuilder()
            .addQueryParameter("response_type", "code")
            .addQueryParameter("client_id", client)
            .addQueryParameter("redirect_uri", "https://oauth.yandex.ru/verification_code")
            .addQueryParameter("code_challenge", challenge(verifier))
            .addQueryParameter("code_challenge_method", "S256")
            .build()
            .toString()

    fun exchange(code: String): String {
        val form =
            FormBody.Builder()
                .add("client_id", client)
                .add("grant_type", "authorization_code")
                .add("code", code)
                .add("code_verifier", verifier)
                .build()
        val req = Request.Builder().url("https://oauth.yandex.ru/token").post(form).build()
        return OkHttpClient.Builder().followRedirects(false).build().newCall(req).execute().use {
            val data = Json.parseToJsonElement(requireNotNull(it.body).string()).jsonObject
            data["access_token"]?.jsonPrimitive?.contentOrNull?.takeIf { token ->
                it.isSuccessful && token.isNotBlank()
            }
                ?: throw LoginFailure(
                    when (data["error"]?.jsonPrimitive?.contentOrNull) {
                        "invalid_grant" -> "Код устарел или неверен. Запросите новый."
                        "invalid_client",
                        "unauthorized_client" -> "Проверьте Client ID и разрешения приложения."
                        else -> "Яндекс не подтвердил вход."
                    }
                )
        }
    }
}

fun failure(e: Throwable): String =
    when (e) {
        is LoginFailure -> e.reason
        is ProviderException -> e.message ?: "Ошибка музыкального сервиса"
        is retrofit2.HttpException ->
            when (e.code()) {
                401 -> "Срок доступа истёк или токен неверен. Войдите снова."
                403 -> "Нет доступа к Яндекс Музыке. Проверьте права приложения."
                451 -> "Сервис недоступен для этой сети или региона (HTTP 451)."
                429 -> "Слишком много запросов. Повторим позже."
                else -> "Ошибка Яндекса · HTTP ${e.code()}"
            }
        is java.io.IOException -> "Ошибка соединения или чтения данных"
        else -> "Не удалось обработать ответ"
    }

fun transient(e: Throwable) =
    e is java.io.IOException || e is retrofit2.HttpException && (e.code() == 429 || e.code() >= 500) ||
        e is ProviderException && (e.statusCode == 429 || (e.statusCode ?: 0) >= 500)

fun yandexIdentity(token:String):String {
    val request=Request.Builder().url("https://login.yandex.ru/info?format=json")
        .header("Authorization","OAuth $token").build()
    return OkHttpClient.Builder().followRedirects(false).build().newCall(request).execute().use {
        if(!it.isSuccessful) throw LoginFailure("Не удалось подтвердить Яндекс ID")
        Json.parseToJsonElement(requireNotNull(it.body).string()).jsonObject["id"]?.jsonPrimitive?.content
            ?.takeIf { id -> id.toLongOrNull()?.let { n -> n>0 } == true } ?: throw LoginFailure("Нет идентификатора Яндекс ID")
    }
}

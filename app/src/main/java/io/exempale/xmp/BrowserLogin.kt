package io.exempale.xmp

import androidx.core.content.edit
import androidx.core.net.toUri

import android.app.Activity
import android.content.ActivityNotFoundException
import androidx.activity.compose.setContent
import androidx.browser.customtabs.CustomTabsIntent
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import android.content.Context
import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import io.exempale.provider.*
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import net.openid.appauth.*
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

private const val PREFIX = "oauth1:"
private const val SP_TOKEN = "https://accounts.spotify.com/api/token"

class BrowserLogin : ComponentActivity() {
    private val source by lazy { intent.getStringExtra("service").orEmpty() }
    private val spotify get() = source == Sources.SPOTIFY
    private val redirect get() = "io.exempale.xmp://oauth/" + if (spotify) "spotify" else "soundcloud"
    private val prefs by lazy { getSharedPreferences("oauth-config", MODE_PRIVATE) }
    private lateinit var client: AuthorizationService

    private var busy by mutableStateOf(false)
    private var problem by mutableStateOf<String?>(null)
    private var expectedState: String? = null

    private fun retry(message: String) {
        expectedState = null
        busy = false
        problem = message
    }

    private val browser = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val data = result.data
        val response = data?.let { AuthorizationResponse.fromIntent(it) }
        val error = data?.let { AuthorizationException.fromIntent(it) }
        if (result.resultCode != RESULT_OK || response?.authorizationCode.isNullOrBlank()) {
            retry(if (error != null) oauthProblem(error) else "Вход отменён. Можно попробовать ещё раз.")
            return@registerForActivityResult
        }
        if (response.request.redirectUri.toString() != redirect || expectedState == null ||
            response.state != expectedState || response.state != response.request.state) {
            retry("Не удалось подтвердить возврат из браузера. Начните вход заново.")
            return@registerForActivityResult
        }
        expectedState = null
        busy = true
        client.performTokenRequest(response.createTokenExchangeRequest()) { tokens, failure ->
            if (isDestroyed || isFinishing) return@performTokenRequest
            if (tokens?.accessToken.isNullOrBlank() || failure != null) {
                retry(oauthProblem(failure))
            } else {
                prefs.edit {
                    putString(source, response.request.clientId)
                    if (!spotify) putString("endpoint", response.request.configuration.tokenEndpoint.toString())
                }
                val state = AuthState(response, tokens, null)
                setResult(Activity.RESULT_OK, Intent().putExtra("service", source)
                    .putExtra("payload", PREFIX + state.jsonSerializeString()))
                finish()
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (source != Sources.SPOTIFY && source != Sources.SOUNDCLOUD) {
            finish()
            return
        }
        client = AuthorizationService(this)
        expectedState = savedInstanceState?.getString("pending")
        busy = expectedState != null
        if (!busy && savedInstanceState?.getBoolean("exchanging") == true)
            retry("Подключение было прервано. Повторите вход.")
        val id = prefs.getString(source, null) ?: if (spotify) BuildConfig.SPOTIFY_ID else BuildConfig.SOUNDCLOUD_ID
        val endpoint = if (spotify) SP_TOKEN else prefs.getString("endpoint", null) ?: BuildConfig.SOUNDCLOUD_TOKEN_URL
        setContent {
            MaterialTheme(colorScheme = colors) {
                Surface(color = AppBlack) { LoginScreen(id, endpoint) }
            }
        }
        if (savedInstanceState == null && validOAuthSettings(id, endpoint)) start(id, endpoint)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString("pending", expectedState)
        outState.putBoolean("exchanging", busy && expectedState == null)
    }

    @Composable
    private fun LoginScreen(initialId: String, initialUrl: String) {
        var id by rememberSaveable { mutableStateOf(initialId) }
        var endpoint by rememberSaveable { mutableStateOf(initialUrl) }
        var settings by rememberSaveable { mutableStateOf(false) }
        val title = Sources.title(source)
        val ready = validOAuthSettings(id.trim(), endpoint.trim())
        Column(
            Modifier.fillMaxSize().safeDrawingPadding().imePadding()
                .verticalScroll(rememberScrollState()).padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Text("Вход в $title", style = MaterialTheme.typography.headlineSmall, color = MaterialTheme.colorScheme.onBackground)
            if (busy) {
                LinearProgressIndicator(Modifier.fillMaxWidth())
                Text("Ожидаем подтверждения от $title…")
            } else {
                problem?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                if (ready && !settings) {
                    Text("Подтвердите доступ к медиатеке в браузере. После входа вы вернётесь в XMP.")
                    Button({ start(id.trim(), endpoint.trim()) }, Modifier.fillMaxWidth()) {
                        Text("Подключить $title")
                    }
                } else if (!ready) {
                    Text("В этой сборке подключение $title к XMP ещё не настроено.")
                }
                Text("На сайте можно войти в свой аккаунт. Лайки и плейлисты появятся в XMP только после подключения через OAuth.", color = Ink)
                OutlinedButton({ openSite() }, Modifier.fillMaxWidth()) { Text("Открыть $title в браузере") }
                TextButton({ settings = !settings }) { Text(if (settings) "Скрыть настройки" else "Настроить OAuth") }
                if (settings) {
                    Text("Укажите публичный Client ID приложения. Адрес возврата для регистрации")
                    SelectionContainer { Text(redirect, color = Ink) }
                    OutlinedTextField(id, { id = it }, Modifier.fillMaxWidth(), singleLine = true,
                        label = { Text("Client ID") })
                    if (!spotify) {
                        Text("Укажите свой сервер обмена кода. Секрет приложения остаётся на сервере.", color = Ink)
                        OutlinedTextField(endpoint, { endpoint = it }, Modifier.fillMaxWidth(), singleLine = true,
                            label = { Text("HTTPS-адрес сервера") })
                    }
                    if (!ready) Text("Проверьте Client ID" + if (spotify) "." else " и HTTPS-адрес.", color = Ink)
                    Button({ start(id.trim(), endpoint.trim()) }, Modifier.fillMaxWidth(), enabled = ready) {
                        Text("Войти через OAuth")
                    }
                }
            }
            TextButton({ finish() }) { Text("Назад") }
        }
    }

    private fun openSite() {
        val url = if (spotify) "https://accounts.spotify.com/login" else "https://soundcloud.com/signin"
        try {
            val tab = CustomTabsIntent.Builder().setShowTitle(true).build()
            tab.intent.setPackage(client.browserDescriptor?.packageName ?: throw ActivityNotFoundException())
            tab.launchUrl(this, url.toUri())
        } catch (_: ActivityNotFoundException) {
            retry("Установите или включите браузер для входа.")
        }
    }

    private fun start(id: String, endpoint: String) {
        if (busy || !validOAuthSettings(id, endpoint)) return
        val authorize = if (spotify) "https://accounts.spotify.com/authorize" else "https://secure.soundcloud.com/authorize"
        val config = AuthorizationServiceConfiguration(authorize.toUri(), endpoint.toUri())
        val req = AuthorizationRequest.Builder(config, id, ResponseTypeValues.CODE, redirect.toUri())
            .setNonce(null)
        if (spotify) req.setScopes(
            "user-read-private", "user-library-read", "user-library-modify", "playlist-read-private",
            "playlist-read-collaborative", "playlist-modify-private", "user-modify-playback-state",
            "streaming", "user-read-playback-state", "user-top-read", "user-read-recently-played",
        )
        try {
            val request = req.build()
            expectedState = request.state
            busy = true
            problem = null
            browser.launch(client.getAuthorizationRequestIntent(request))
        } catch (_: ActivityNotFoundException) {
            retry("Установите или включите браузер для входа.")
        }
    }

    override fun onDestroy() {
        if (::client.isInitialized) client.dispose()
        super.onDestroy()
    }
}

private fun oauthProblem(error: AuthorizationException?): String = when {
    error?.cause is java.io.IOException -> "Не удалось связаться с сервером. Проверьте сеть и повторите вход."
    error?.error == "access_denied" -> "Доступ отклонён. Подтвердите разрешения в браузере."
    error?.error == "invalid_grant" -> "Доступ истёк или отозван. Войдите снова."
    error?.error == "invalid_scope" -> "Приложению недоступны запрошенные разрешения."
    error?.code == AuthorizationException.GeneralErrors.USER_CANCELED_AUTH_FLOW.code -> "Вход отменён."
    else -> "Не удалось завершить вход. Проверьте настройки OAuth и адрес возврата."
}

internal fun browserProvider(context: Context, source: String, payload: String): MusicProvider {
    if (!payload.startsWith(PREFIX)) {
        if (source == Sources.SPOTIFY) return Spotify(payload)
        val parts = payload.split('\n', limit = 2)
        return Soundcloud(parts.first(), parts.getOrNull(1))
    }
    val state = AuthState.jsonDeserialize(payload.removePrefix(PREFIX))
    val lock = Mutex()
    var saved = payload
    val token: suspend (Boolean) -> String = { force ->
        lock.withLock {
            if (force) state.setNeedsTokenRefresh(true)
            if (!state.needsTokenRefresh) state.accessToken ?: throw LoginFailure("Повторите вход")
            else withContext(NonCancellable + Dispatchers.IO) {
                // A rotated refresh token must be saved even if the initiating search was cancelled.
                val accessToken = withContext(Dispatchers.Main) {
                    refreshAccessToken(context, state)
                }
                val vault = Vault(context, source)
                synchronized(Vault::class.java) {
                    if (vault.read() == saved) {
                        val updated = PREFIX + state.jsonSerializeString()
                        vault.save(updated)
                        saved = updated
                    }
                }
                accessToken
            }
        }
    }
    return if (source == Sources.SPOTIFY) Spotify(token) else Soundcloud(token)
}

private suspend fun refreshAccessToken(context: Context, state: AuthState): String {
    if (state.refreshToken.isNullOrBlank()) throw LoginFailure("Срок доступа истёк. Войдите снова.")
    val service = AuthorizationService(context.applicationContext)
    try {
        return suspendCancellableCoroutine { continuation ->
            state.performActionWithFreshTokens(service) { access, _, error ->
                if (access.isNullOrBlank() || error != null) {
                    continuation.resumeWithException(
                        error?.cause as? java.io.IOException ?: LoginFailure(oauthProblem(error))
                    )
                } else continuation.resume(access)
            }
        }
    } finally {
        service.dispose()
    }
}

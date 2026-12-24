package io.exempale.xmp

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.widget.EditText
import android.widget.LinearLayout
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

    private fun fail(message: String) {
        setResult(RESULT_CANCELED, Intent().putExtra("error", message))
        finish()
    }

    private val browser = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val response = result.data?.let { AuthorizationResponse.fromIntent(it) }
        if (response?.authorizationCode.isNullOrBlank() ||
            response.request.redirectUri.toString() != redirect || response.state != response.request.state) {
            fail("Вход не завершён. Проверьте разрешения и адрес возврата.")
            return@registerForActivityResult
        }
        client.performTokenRequest(response.createTokenExchangeRequest()) { tokens, error ->
            if (isDestroyed) return@performTokenRequest
            if (tokens?.accessToken.isNullOrBlank() || error != null) {
                fail("Сервис не подтвердил вход. Проверьте настройки OAuth.")
            } else {
                prefs.edit().putString(source, response.request.clientId).apply {
                    if (!spotify) putString("endpoint", response.request.configuration.tokenEndpoint.toString())
                }.apply()
                val state = AuthState(response, tokens, null)
                setResult(Activity.RESULT_OK, Intent().putExtra("service", source)
                    .putExtra("payload", PREFIX + state.jsonSerializeString()))
                finish()
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        client = AuthorizationService(this)
        started = savedInstanceState?.getBoolean("started") == true
        if (started) return
        val id = prefs.getString(source, null) ?: if (spotify) BuildConfig.SPOTIFY_ID else BuildConfig.SOUNDCLOUD_ID
        val endpoint = if (spotify) SP_TOKEN else prefs.getString("endpoint", null) ?: BuildConfig.SOUNDCLOUD_TOKEN_URL
        if (valid(id, endpoint)) start(id, endpoint) else setup(id, endpoint)
    }

    private fun valid(id: String, url: String) = id.matches(Regex("[a-zA-Z0-9_-]{8,128}")) &&
        Uri.parse(url).let { it.scheme == "https" && !it.host.isNullOrBlank() && it.userInfo == null && it.fragment == null && it.query == null }

    private var started = false
    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean("started", started)
    }

    private fun setup(id: String, endpoint: String) {
        val fields = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val app = EditText(this).apply { hint = "Client ID"; setText(id); setSingleLine() }
        val url = EditText(this).apply { hint = "https://…/soundcloud/token"; setText(endpoint); setSingleLine() }
        fields.addView(app)
        if (!spotify) fields.addView(url)
        val dialog = AlertDialog.Builder(this).setTitle(Sources.title(source) + " · OAuth")
            .setMessage("Для этой сборки нужна регистрация приложения. Адрес возврата\n$redirect" +
                if (spotify) "" else "\nУкажите только собственный сервер обмена кода. Не вводите секретный ключ.")
            .setView(fields).setPositiveButton("Войти", null)
            .setNegativeButton("Назад") { _, _ -> finish() }.setOnCancelListener { finish() }.show()
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val value = app.text.toString().trim()
            val target = url.text.toString().trim()
            if (!valid(value, target)) app.error = "Проверьте параметры OAuth"
            else {
                dialog.dismiss()
                start(value, target)
            }
        }
    }

    private fun start(id: String, endpoint: String) {
        val authorize = if (spotify) "https://accounts.spotify.com/authorize" else "https://secure.soundcloud.com/authorize"
        val config = AuthorizationServiceConfiguration(Uri.parse(authorize), Uri.parse(endpoint))
        val req = AuthorizationRequest.Builder(config, id, ResponseTypeValues.CODE, Uri.parse(redirect))
        if (spotify) req.setScope("user-read-private user-library-read user-library-modify playlist-read-private playlist-read-collaborative playlist-modify-private user-modify-playback-state streaming")
        try {
            started = true
            browser.launch(client.getAuthorizationRequestIntent(req.build()))
        } catch (_: android.content.ActivityNotFoundException) {
            fail("Установите браузер для входа")
        }
    }

    override fun onDestroy() {
        client.dispose()
        super.onDestroy()
    }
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
            else withContext(Dispatchers.Main) {
                val service = AuthorizationService(context.applicationContext)
                try {
                    suspendCancellableCoroutine<String> { continuation ->
                        state.performActionWithFreshTokens(service) { access, _, error ->
                            if (access.isNullOrBlank() || error != null) continuation.resumeWithException(LoginFailure("Повторите вход"))
                            else continuation.resume(access)
                        }
                    }
                } finally {
                    service.dispose()
                }
            }.also {
                val vault = Vault(context, source)
                synchronized(Vault::class.java) {
                    if (vault.read() == saved) {
                        saved = PREFIX + state.jsonSerializeString()
                        vault.save(saved)
                    }
                }
            }
        }
    }
    return if (source == Sources.SPOTIFY) Spotify(token) else Soundcloud(token)
}

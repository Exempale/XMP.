package io.exempale.xmp

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import io.exempale.provider.Soundcloud
import io.exempale.provider.SoundcloudId
import io.exempale.provider.Sources
import io.exempale.provider.Spotify
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Вход в Spotify и SoundCloud как в YouTube Music: WebView со страницей сервиса, где пользователь
 * входит в аккаунт сам, а cookies (sp_dc / oauth_token) подтягиваются автоматически по кнопке
 * «Готово». User-Agent маскируется под мобильный Chrome: сайты не блокируют встроенный браузер, а
 * вход через Google, Facebook и Apple работает, потому что провайдеры отсекают WebView по признаку
 * "; wv)" в агенте. Ошибки сети показываются на экране с кнопкой повтора. Дополнительно остаются
 * ручная вставка токена и OAuth-редирект через BrowserLogin.
 */
class TokenLogin : ComponentActivity() {
    private val service by lazy { intent.getStringExtra("service").orEmpty() }
    private val spotify
        get() = service == Sources.SPOTIFY

    private val cookieName
        get() = if (spotify) "sp_dc" else "oauth_token"

    /** Страница входа и адреса, из которых читаем cookies (cookie домена верхнего уровня). */
    private val startUrl
        get() =
            if (spotify) "https://accounts.spotify.com/login" else "https://soundcloud.com/signin"

    private val cookieUrls
        get() =
            if (spotify) listOf("https://accounts.spotify.com", "https://open.spotify.com")
            else listOf("https://soundcloud.com", "https://secure.soundcloud.com")

    /** Запасной вход через зарегистрированное OAuth-приложение. */
    private val browser =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            setResult(result.resultCode, result.data)
            finish()
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent { LoginScreen() }
    }

    /** Значение cookie из стека WebView или null, если пользователь ещё не вошёл. */
    private fun captureCookie(): String? {
        val manager = CookieManager.getInstance()
        for (url in cookieUrls) {
            val jar = manager.getCookie(url).orEmpty()
            for (entry in jar.split(';')) {
                val trimmed = entry.trim()
                if (trimmed.startsWith("$cookieName=")) {
                    val value = trimmed.substringAfter('=', "").trim()
                    if (value.isNotBlank()) return value
                }
            }
        }
        return null
    }

    /** Вставленное значение без имени cookie и лишних кавычек. */
    private fun normalize(raw: String): String {
        var value = raw.trim()
        val prefix =
            listOf("sp_dc=", "oauth_token=").firstOrNull { value.startsWith(it, ignoreCase = true) }
        if (prefix != null) value = value.substring(prefix.length)
        return value.trim().trim('"', '\'').trim()
    }

    @SuppressLint("SetJavaScriptEnabled")
    @Composable
    private fun LoginScreen() {
        var mode by rememberSaveable { mutableStateOf("web") }
        var found by remember { mutableStateOf(false) }
        var progress by remember { mutableStateOf(0) }
        var pageError by remember { mutableStateOf<String?>(null) }
        var webRef by remember { mutableStateOf<WebView?>(null) }
        var token by remember { mutableStateOf("") }
        var manualId by remember { mutableStateOf("") }
        var needId by remember { mutableStateOf(false) }
        var busy by remember { mutableStateOf(false) }
        var status by remember { mutableStateOf<String?>(null) }
        var error by remember { mutableStateOf<String?>(null) }
        val scope = rememberCoroutineScope()

        fun connect(value: String) {
            if (value.isBlank()) {
                error = "Не найден $cookieName — войдите в аккаунт и нажмите «Готово»"
                return
            }
            busy = true
            error = null
            status = if (spotify) "Проверяем вход…" else "Определяем client_id SoundCloud…"
            scope.launch {
                try {
                    val payload =
                        withContext(Dispatchers.IO) {
                            if (spotify) {
                                Spotify(value).account()
                                value
                            } else {
                                status = "Проверяем вход…"
                                val id = manualId.trim().ifBlank { SoundcloudId.fetch() }
                                Soundcloud(id, value).account()
                                "$id\n$value"
                            }
                        }
                    setResult(
                        Activity.RESULT_OK,
                        Intent().putExtra("service", service).putExtra("payload", payload),
                    )
                    finish()
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    status = null
                    busy = false
                    val message = e.message ?: "Не удалось подтвердить вход"
                    if (!spotify && message.contains("client_id")) {
                        needId = true
                        token = value
                        mode = "manual"
                    }
                    error = message
                }
            }
        }

        Column(
            Modifier.fillMaxSize().background(Color(0xff0d0d0f)).padding(horizontal = 14.dp),
            verticalArrangement = Arrangement.spacedBy(9.dp),
        ) {
            Row(
                Modifier.fillMaxWidth().padding(top = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f)) {
                    Text(
                        "Вход в " + Sources.title(service),
                        color = Color.White,
                        fontSize = 20.sp,
                        fontWeight = FontWeight.Bold,
                    )
                    Text(
                        "Сессия из WebView · cookies подтянутся сами",
                        color = Ink,
                        fontSize = 12.sp,
                    )
                }
            }
            if (mode == "web") {
                Text(
                    "Войдите в аккаунт на странице ниже: по e-mail или через Google, Facebook, Apple. Когда вход выполнен, нажмите «Готово» внизу — cookies сохранятся сами.",
                    color = Ink,
                    fontSize = 12.sp,
                )
                AndroidView(
                    factory = { context ->
                        WebView(context).apply {
                            settings.javaScriptEnabled = true
                            settings.domStorageEnabled = true
                            // Маскировка под Chrome: убираем метки WebView "; wv)" и Version/4.0,
                            // которые выдают встроенный браузер и по которым режут вход.
                            settings.userAgentString =
                                WebSettings.getDefaultUserAgent(context)
                                    .replace("; wv)", ")")
                                    .replace(" Version/4.0", "")
                            val cookies = CookieManager.getInstance()
                            cookies.setAcceptCookie(true)
                            cookies.setAcceptThirdPartyCookies(this, true)
                            webChromeClient =
                                object : WebChromeClient() {
                                    override fun onProgressChanged(
                                        view: WebView?,
                                        newProgress: Int,
                                    ) {
                                        progress = newProgress
                                    }
                                }
                            webViewClient =
                                object : WebViewClient() {
                                    override fun onPageFinished(view: WebView?, url: String?) {
                                        found = captureCookie() != null
                                    }

                                    override fun onReceivedError(
                                        view: WebView,
                                        request: WebResourceRequest,
                                        error: WebResourceError,
                                    ) {
                                        if (request.isForMainFrame)
                                            pageError =
                                                error.description?.toString() ?: "сеть недоступна"
                                    }

                                    override fun onReceivedHttpError(
                                        view: WebView,
                                        request: WebResourceRequest,
                                        response: WebResourceResponse,
                                    ) {
                                        if (request.isForMainFrame)
                                            pageError = "HTTP ${response.statusCode}"
                                    }
                                }
                            loadUrl(startUrl)
                        }
                    },
                    update = { webRef = it },
                    modifier = Modifier.fillMaxWidth().weight(1f),
                    onRelease = {
                        webRef = null
                        it.stopLoading()
                        it.destroy()
                    },
                )
                if (progress in 1..99 && pageError == null)
                    LinearProgressIndicator(
                        progress = progress / 100f,
                        modifier = Modifier.fillMaxWidth(),
                        color = Ruby,
                        trackColor = Color(0xff292929),
                    )
                pageError?.let { fail ->
                    Text(
                        "Страница не загрузилась: $fail",
                        color = Color(0xffffb199),
                        fontSize = 12.sp,
                    )
                    TextButton(
                        {
                            pageError = null
                            webRef?.reload()
                        },
                        enabled = !busy,
                    ) {
                        Text("Повторить загрузку", color = Ruby, fontSize = 13.sp)
                    }
                }
                if (found && !busy && pageError == null)
                    Text(
                        "✓ Аккаунт распознан — нажмите «Готово»",
                        color = Color(0xff9fdf9f),
                        fontSize = 12.sp,
                    )
            } else {
                Text(
                    if (spotify)
                        "1. Откройте open.spotify.com в браузере и войдите.\n2. Нажмите F12 → Application (Приложение) → Cookies → https://open.spotify.com.\n3. Найдите строку sp_dc и скопируйте её значение.\n4. Вставьте значение ниже. XMP сам продлевает доступ — повторный вход не нужен."
                    else
                        "1. Откройте soundcloud.com в браузере и войдите.\n2. Нажмите F12 → Application (Приложение) → Cookies → https://soundcloud.com.\n3. Найдите строку oauth_token и скопируйте её значение.\n4. Вставьте значение ниже — client_id XMP подберёт автоматически.",
                    color = Ink,
                    fontSize = 12.sp,
                )
                OutlinedTextField(
                    value = token,
                    onValueChange = { token = it },
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text("Значение cookie $cookieName") },
                    singleLine = true,
                    visualTransformation = PasswordVisualTransformation(),
                )
                if (needId && !spotify) {
                    Text(
                        "Автоопределение не удалось. Загрузите любую страницу soundcloud.com, откройте F12 → Network (Сеть), нажмите на любой запрос к api-v2.soundcloud.com и найдите параметр client_id.",
                        color = Ink,
                        fontSize = 11.sp,
                    )
                    OutlinedTextField(
                        value = manualId,
                        onValueChange = { manualId = it },
                        modifier = Modifier.fillMaxWidth(),
                        label = { Text("client_id вручную") },
                        singleLine = true,
                    )
                }
            }
            if (busy) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    CircularProgressIndicator(
                        Modifier.size(18.dp),
                        strokeWidth = 2.dp,
                        color = Ruby,
                    )
                    Spacer(Modifier.width(10.dp))
                    Text(status.orEmpty(), color = Ink, fontSize = 13.sp)
                }
            }
            error?.let { Text(it, color = Color(0xffffb199), fontSize = 13.sp) }
            if (mode == "web") {
                Button(
                    onClick = { connect(captureCookie().orEmpty()) },
                    enabled = !busy,
                    modifier = Modifier.fillMaxWidth().height(52.dp),
                    shape = RoundedCornerShape(16.dp),
                    colors =
                        ButtonDefaults.buttonColors(
                            containerColor = Ruby,
                            contentColor = Color.White,
                        ),
                ) {
                    Text("Готово", fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
                }
            } else {
                Button(
                    onClick = { connect(normalize(token)) },
                    enabled = !busy && token.isNotBlank(),
                    modifier = Modifier.fillMaxWidth().height(52.dp),
                    shape = RoundedCornerShape(16.dp),
                    colors =
                        ButtonDefaults.buttonColors(
                            containerColor = Ruby,
                            contentColor = Color.White,
                        ),
                ) {
                    Text("Подключить аккаунт", fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
                }
            }
            Row(
                Modifier.fillMaxWidth().padding(bottom = 10.dp),
                horizontalArrangement = Arrangement.Center,
            ) {
                TextButton(
                    onClick = {
                        mode = if (mode == "web") "manual" else "web"
                        error = null
                        pageError = null
                    },
                    enabled = !busy,
                ) {
                    Text(
                        if (mode == "web") "Вставить токен вручную" else "Войти на странице",
                        color = Ink,
                        fontSize = 13.sp,
                    )
                }
                TextButton(
                    onClick = {
                        browser.launch(
                            Intent(this@TokenLogin, BrowserLogin::class.java)
                                .putExtra("service", service)
                        )
                    },
                    enabled = !busy,
                ) {
                    Text("OAuth-приложение", color = Ink, fontSize = 13.sp)
                }
            }
        }
    }
}

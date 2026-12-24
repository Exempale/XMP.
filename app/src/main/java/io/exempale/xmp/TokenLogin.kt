package io.exempale.xmp

import android.app.Activity
import android.content.Intent
import android.os.Bundle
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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.exempale.provider.Soundcloud
import io.exempale.provider.SoundcloudId
import io.exempale.provider.Sources
import io.exempale.provider.Spotify
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Вход в Spotify и SoundCloud по значению cookie из браузера — без регистрации OAuth-приложения и
 * сервера обмена кода. Spotify работает по sp_dc (токены веб-плеера продлеваются сами), SoundCloud
 * — по oauth_token, client_id подбирается автоматически. Классический OAuth-редирект остаётся
 * доступным как запасной путь через BrowserLogin.
 */
class TokenLogin : ComponentActivity() {
    private val service by lazy { intent.getStringExtra("service").orEmpty() }
    private val spotify
        get() = service == Sources.SPOTIFY

    private val cookieName
        get() = if (spotify) "sp_dc" else "oauth_token"

    /** Запасной вход через зарегистрированное OAuth-приложение. */
    private val browser =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            setResult(result.resultCode, result.data)
            finish()
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent { TokenScreen() }
    }

    /** Вставленное значение без имени cookie и лишних кавычек. */
    private fun normalize(raw: String): String {
        var value = raw.trim()
        val prefix =
            listOf("sp_dc=", "oauth_token=").firstOrNull { value.startsWith(it, ignoreCase = true) }
        if (prefix != null) value = value.substring(prefix.length)
        return value.trim().trim('"', '\'').trim()
    }

    @Composable
    private fun TokenScreen() {
        var token by remember { mutableStateOf("") }
        var manualId by remember { mutableStateOf("") }
        var needId by remember { mutableStateOf(false) }
        var busy by remember { mutableStateOf(false) }
        var status by remember { mutableStateOf<String?>(null) }
        var error by remember { mutableStateOf<String?>(null) }
        val scope = rememberCoroutineScope()

        Column(
            Modifier.fillMaxSize()
                .background(Color(0xff0d0d0f))
                .verticalScroll(rememberScrollState())
                .padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(
                "Вход в " + Sources.title(service),
                color = Color.White,
                fontSize = 20.sp,
                fontWeight = FontWeight.Bold,
            )
            Text("Cookie из браузера · без регистрации приложения", color = Ink, fontSize = 12.sp)
            Column(
                Modifier.fillMaxWidth().pane(15).padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(7.dp),
            ) {
                Text(
                    if (spotify)
                        "1. Откройте open.spotify.com в браузере телефона или ПК и войдите.\n" +
                            "2. Нажмите F12 → Application (Приложение) → Cookies → https://open.spotify.com.\n" +
                            "3. Найдите строку sp_dc и скопируйте её значение.\n" +
                            "4. Вставьте значение ниже. XMP сам продлевает доступ — повторный вход не нужен."
                    else
                        "1. Откройте soundcloud.com в браузере телефона или ПК и войдите.\n" +
                            "2. Нажмите F12 → Application (Приложение) → Cookies → https://soundcloud.com.\n" +
                            "3. Найдите строку oauth_token и скопируйте её значение.\n" +
                            "4. Вставьте значение ниже — client_id XMP подберёт автоматически.",
                    color = Color.White,
                    fontSize = 13.sp,
                    lineHeight = 20.sp,
                )
                Text(
                    "Токен заменяет пароль: не публикуйте его. XMP хранит его на устройстве в зашифрованном виде.",
                    color = Ink,
                    fontSize = 11.sp,
                )
            }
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
            Button(
                onClick = {
                    val value = normalize(token)
                    if (value.isBlank()) {
                        error = "Вставьте значение cookie $cookieName из браузера"
                        return@Button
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
                            if (!spotify && message.contains("client_id")) needId = true
                            error = message
                        }
                    }
                },
                enabled = !busy,
                modifier = Modifier.fillMaxWidth().height(52.dp),
                shape = RoundedCornerShape(16.dp),
                colors =
                    ButtonDefaults.buttonColors(containerColor = Ruby, contentColor = Color.White),
            ) {
                Text(
                    if (busy) "Подключаем…" else "Подключить аккаунт",
                    fontSize = 15.sp,
                    fontWeight = FontWeight.SemiBold,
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
                modifier = Modifier.align(Alignment.CenterHorizontally),
            ) {
                Text("Вход через OAuth-приложение", color = Ink, fontSize = 13.sp)
            }
            Spacer(Modifier.height(8.dp))
        }
    }
}

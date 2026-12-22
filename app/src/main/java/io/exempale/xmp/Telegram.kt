package io.exempale.xmp

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Send
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import androidx.work.*
import java.io.File
import java.io.IOException
import java.net.URI
import java.security.MessageDigest
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import java.util.concurrent.TimeUnit
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLContext
import javax.net.ssl.X509TrustManager
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject

private val telegramGate = Mutex()
private const val TELEGRAM_WORK = "telegram-delivery"

internal fun scheduleTelegram(context: Context) {
    val request = PeriodicWorkRequestBuilder<TelegramWorker>(15, TimeUnit.MINUTES)
        .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED)
            .setRequiresStorageNotLow(true).build())
        .build()
    WorkManager.getInstance(context).enqueueUniquePeriodicWork(
        TELEGRAM_WORK, ExistingPeriodicWorkPolicy.KEEP, request)
}

data class TelegramState(
    val url: String = "",
    val pin: String = "",
    val botUrl: String? = null,
    val name: String? = null,
    val message: String = "",
    val busy: Boolean = false,
)

private class TelegramUnauthorized : IOException()

private fun telegramBase(value: String): String {
    val uri = URI(value.trim().trimEnd('/'))
    require(uri.scheme == "https" && uri.host != null && uri.userInfo == null &&
        uri.query == null && uri.fragment == null && uri.path.isNullOrEmpty()) {
        "Укажи HTTPS-адрес сервера"
    }
    return uri.toString()
}

private fun telegramPin(value: String): String {
    val pin = value.filterNot { it == ':' || it.isWhitespace() }.lowercase()
    require(pin.isEmpty() || pin.matches(Regex("[0-9a-f]{64}"))) {
        "Отпечаток TLS должен содержать 64 шестнадцатеричные цифры"
    }
    return pin
}

private class TelegramHttp(private val base: String, pin: String, private val secret: String?) {
    private val ssl = pin.takeIf { it.isNotEmpty() }?.let { expected ->
        SSLContext.getInstance("TLS").apply {
            init(null, arrayOf<X509TrustManager>(object : X509TrustManager {
                override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
                override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) {
                    throw CertificateException("Client certificate not supported")
                }
                override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) {
                    val certificate = chain.firstOrNull() ?: throw CertificateException("No certificate")
                    certificate.checkValidity()
                    val actual = MessageDigest.getInstance("SHA-256").digest(certificate.encoded)
                    val wanted = expected.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
                    if (!MessageDigest.isEqual(actual, wanted))
                        throw CertificateException("Certificate fingerprint differs")
                }
            }), null)
        }.socketFactory
    }

    private fun open(path: String, post: Boolean): HttpsURLConnection {
        require(path.startsWith("/") && !path.startsWith("//"))
        return (URI(base + path).toURL().openConnection() as HttpsURLConnection).apply {
            instanceFollowRedirects = false
            connectTimeout = 12_000
            readTimeout = 60_000
            requestMethod = if (post) "POST" else "GET"
            ssl?.let { sslSocketFactory = it }
            secret?.let { setRequestProperty("Authorization", "Bearer $it") }
            if (post) {
                doOutput = true
                setFixedLengthStreamingMode(0)
                outputStream.close()
            }
        }
    }

    private fun check(response: HttpsURLConnection) {
        if (response.responseCode == 401) throw TelegramUnauthorized()
        if (response.responseCode != 200) throw IOException("HTTP " + response.responseCode)
    }

    fun json(path: String, post: Boolean = false): JSONObject {
        val response = open(path, post)
        try {
            check(response)
            return response.inputStream.bufferedReader().use { JSONObject(it.readText()) }
        } finally {
            response.disconnect()
        }
    }

    suspend fun download(path: String, file: File, expected: Long) {
        val response = open(path, false)
        try {
            check(response)
            val length = response.contentLengthLong
            require(length > 0 && (expected <= 0 || expected == length)) { "Неверный размер файла" }
            require(file.parentFile!!.usableSpace > length * 2 + 16 * 1024 * 1024) { "Недостаточно места" }
            var total = 0L
            response.inputStream.use { input ->
                file.outputStream().use { output ->
                    val buffer = ByteArray(65536)
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val size = input.read(buffer)
                        if (size < 0) break
                        total += size
                        if (total > length) throw IOException("Неверный размер файла")
                        output.write(buffer, 0, size)
                    }
                }
            }
            if (total != length) throw IOException("Файл загружен не полностью")
        } finally {
            response.disconnect()
        }
    }
}

class TelegramBridge(private val repo: Repository) {
    private val context = repo.context
    private val prefs = context.getSharedPreferences("telegram_bridge", 0)
    private val vault = Vault(context, "telegram-session")
    val state = MutableStateFlow(readState())

    private fun readState() = TelegramState(
        url = prefs.getString("url", BuildConfig.TELEGRAM_URL).orEmpty(),
        pin = prefs.getString("pin", BuildConfig.TELEGRAM_PIN).orEmpty(),
        botUrl = prefs.getString("botUrl", null),
        name = prefs.getString("name", null),
    )

    private fun client(): TelegramHttp? {
        val secret = vault.read() ?: return null
        val current = readState()
        return TelegramHttp(telegramBase(current.url), telegramPin(current.pin), secret)
    }

    private fun clear() {
        vault.clear()
        prefs.edit().remove("botUrl").remove("name").apply()
        state.value = readState()
    }

    suspend fun pair(url: String, pin: String): String? = withContext(Dispatchers.IO) {
        telegramGate.withLock {
            state.value = state.value.copy(busy = true, message = "Создаём ссылку…")
            try {
                val address = url.trim()
                val inlinePin = address.substringAfter("#sha256=", "")
                val base = telegramBase(address.substringBefore("#sha256="))
                val fingerprint = telegramPin(pin.ifBlank { inlinePin })
                val data = TelegramHttp(base, fingerprint, null).json("/pair", true)
                val link = data.getString("bot_url")
                val parsed = URI(link)
                require(parsed.scheme == "https" && parsed.host == "t.me" && parsed.userInfo == null)
                vault.save(data.getString("secret"))
                prefs.edit().putString("url", base).putString("pin", fingerprint)
                    .putString("botUrl", link).remove("name").commit()
                state.value = readState()
                scheduleTelegram(context)
                link
            } catch (e: CancellationException) {
                throw e
            } catch (e: IllegalArgumentException) {
                state.value = state.value.copy(busy = false, message = e.message ?: "Проверь адрес")
                null
            } catch (e: Exception) {
                state.value = state.value.copy(busy = false, message = "Не удалось подключиться к серверу. Проверь адрес, TLS и сеть.")
                null
            }
        }
    }

    suspend fun unlink() = withContext(Dispatchers.IO) {
        telegramGate.withLock {
            try {
                client()?.json("/unlink", true)
            } catch (e: TelegramUnauthorized) {
                // Already revoked, including unconfirmed pairing.
            } catch (e: Exception) {
                currentCoroutineContext().ensureActive()
                state.value = state.value.copy(message = "Сервер недоступен. Повтори отвязку при подключении.")
                return@withLock
            }
            clear()
            WorkManager.getInstance(context).cancelUniqueWork(TELEGRAM_WORK)
        }
    }

    suspend fun sync(): Boolean = withContext(Dispatchers.IO) {
        telegramGate.withLock {
            try {
                val http = client() ?: return@withLock true
                val status = http.json("/status")
                if (!status.getBoolean("linked")) {
                    state.value = readState().copy(message = "Открой бот и нажми Start")
                    return@withLock true
                }
                prefs.edit().putString("name", status.optString("name", "Telegram"))
                    .remove("botUrl").apply()
                val items = http.json("/queue").getJSONArray("items")
                var delivered = 0
                var failed = false
                for (i in 0 until items.length()) {
                    currentCoroutineContext().ensureActive()
                    val item = items.getJSONObject(i)
                    val id = item.getString("id")
                    if (!id.matches(Regex("[0-9a-f]{32}"))) continue
                    val name = item.getString("name").replace(Regex("[\\\\/:*?\"<>|\\p{Cntrl}]"), "_")
                        .trim().take(180).let { if (it.isBlank() || it == "." || it == "..") "audio" else it }
                    val dir = File(context.cacheDir, "telegram/$id").apply { mkdirs() }
                    val file = File(dir, name)
                    try {
                        state.value = readState().copy(message = "Загружаем $name", busy = true)
                        http.download("/file/$id", file, item.optLong("bytes"))
                        val imported = repo.import(listOf(Uri.fromFile(file)), false, "Telegram", sourceMarker = "Telegram") {}
                        if (imported == 0) throw IOException("Неподдерживаемый аудиофайл")
                        http.json("/ack/$id", true)
                        delivered++
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: TelegramUnauthorized) {
                        throw e
                    } catch (e: Exception) {
                        failed = true
                    } finally {
                        dir.deleteRecursively()
                    }
                }
                if (delivered > 0) analyzeLater(context)
                state.value = readState().copy(message = when {
                    failed -> "Некоторые файлы ожидают повторной загрузки"
                    delivered > 0 -> "Добавлено в медиатеку · $delivered"
                    else -> state.value.message.takeIf { it.startsWith("Добавлено") }.orEmpty()
                })
                !failed
            } catch (e: CancellationException) {
                throw e
            } catch (e: TelegramUnauthorized) {
                clear()
                state.value = state.value.copy(message = "Привязка завершена или истекла. Подключись снова.")
                true
            } catch (e: Exception) {
                state.value = readState().copy(message = "Сервер временно недоступен")
                false
            }
        }
    }
}

class TelegramWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result =
        if (TelegramBridge((applicationContext as Xmp).repo).sync()) Result.success()
        else Result.retry()
}

@Composable
fun TelegramForeground(vm: Model) {
    val owner = LocalLifecycleOwner.current
    LaunchedEffect(owner) {
        owner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (isActive) {
                val success = vm.telegram.sync()
                delay(if (!success) 60000 else if (vm.telegram.state.value.botUrl != null) 2000 else 8000)
            }
        }
    }
}

@Composable
fun TelegramLoginButton(vm: Model, showStatus: Boolean = true, configure: (() -> Unit)? = null) {
    val state by vm.telegram.state.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    Button(
        onClick = {
            if (state.url.isBlank()) {
                configure?.invoke()
            } else scope.launch {
                val link = state.botUrl ?: vm.telegram.pair(state.url, state.pin)
                link?.let {
                    runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(it))) }
                        .onFailure { vm.notice.value = "Не удалось открыть Telegram" }
                }
            }
        },
        enabled = !state.busy,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Icon(Icons.Outlined.Send, null, modifier = Modifier.size(19.dp))
        Spacer(Modifier.width(8.dp))
        Text(if (state.botUrl != null) "Открыть Telegram" else "Войти через Telegram")
    }
    if (showStatus) {
        if (state.busy) LinearProgressIndicator(Modifier.fillMaxWidth(), color = Red)
        if (state.botUrl != null && state.name == null)
            Text("Нажми Start в боте и вернись в XMP", color = Ink, fontSize = 12.sp)
        else if (state.message.isNotBlank() && state.name == null)
            Text(state.message, color = Ink, fontSize = 12.sp)
    }
}

@Composable
fun TelegramPanel(vm: Model) {
    val state by vm.telegram.state.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var url by rememberSaveable { mutableStateOf(state.url) }
    var pin by rememberSaveable { mutableStateOf(state.pin) }
    var configure by rememberSaveable { mutableStateOf(state.url.isBlank()) }

    fun openBot(link: String) {
        runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(link))) }
            .onFailure { vm.notice.value = "Не удалось открыть Telegram" }
    }

    Column(Modifier.fillMaxWidth().pane(22).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Icon(Icons.Outlined.Send, null, tint = Red)
            Text("Telegram", fontWeight = FontWeight.Bold)
        }
        if (state.name != null) {
            Text("Подключено · ${state.name}", color = Red)
            Text("Введи /addmusic в боте и отправь аудио. Оно появится в медиатеке этого телефона.", color = Ink, fontSize = 13.sp)
            OutlinedButton(onClick = { scope.launch { vm.telegram.unlink() } }, enabled = !state.busy,
                modifier = Modifier.fillMaxWidth()) { Text("Отвязать Telegram") }
        } else if (state.botUrl != null) {
            Text("Подтверди вход в боте. Вернись в XMP после нажатия Start.", color = Ink)
            TelegramLoginButton(vm, showStatus = false)
            TextButton(onClick = { scope.launch { vm.telegram.unlink() } }) { Text("Отмена") }
        } else {
            Text("Вход через Telegram и доставка музыки с бота", color = Ink, fontSize = 13.sp)
            if (!configure && state.url.isNotBlank()) TelegramLoginButton(vm, showStatus = false) { configure = true }
            TextButton(onClick = { configure = !configure }) {
                Text(if (configure) "Скрыть настройки сервера" else "Другой сервер", color = Ink)
            }
            if (configure) {
                OutlinedTextField(url, { url = it }, label = { Text("Адрес сервера или ссылка подключения") },
                    singleLine = true, modifier = Modifier.fillMaxWidth())
                OutlinedTextField(pin, { pin = it }, label = { Text("Отпечаток TLS (локальный сервер)") },
                    singleLine = true, modifier = Modifier.fillMaxWidth())
                Button(onClick = { scope.launch { vm.telegram.pair(url, pin)?.let(::openBot) } },
                    enabled = !state.busy && url.isNotBlank(), modifier = Modifier.fillMaxWidth()) {
                    Text("Войти через Telegram")
                }
            }
        }
        if (state.busy) LinearProgressIndicator(Modifier.fillMaxWidth(), color = Red)
        if (state.message.isNotBlank()) Text(state.message, color = Ink, fontSize = 12.sp)
    }
}

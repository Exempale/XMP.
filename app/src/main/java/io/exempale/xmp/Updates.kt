package io.exempale.xmp

import androidx.core.content.edit
import androidx.core.net.toUri

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.SystemUpdate
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.*
import androidx.core.content.FileProvider
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.repeatOnLifecycle
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.saveable.rememberSaveable
import java.io.File
import java.io.IOException
import java.net.URL
import javax.net.ssl.HttpsURLConnection
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import org.json.JSONObject

internal fun newerTag(tag: String, installed: String): Boolean {
    fun parts(value: String) =
        Regex("""\d+(?:\.\d+)+""")
            .find(value)
            ?.value
            ?.split(".")
            ?.map { it.toIntOrNull() ?: return@map 0 }
            .orEmpty()
    val remote = parts(tag)
    val local = parts(installed)
    require(remote.isNotEmpty())
    for (i in 0 until maxOf(remote.size, local.size)) {
        val a = remote.getOrNull(i) ?: 0
        val b = local.getOrNull(i) ?: 0
        if (a != b) return a > b
    }
    return false
}

data class Release(val tag: String, val notes: String, val link: String, val bytes: Long)

data class UpdateState(
    val message: String = "Обновления из GitHub Releases",
    val release: Release? = null,
    val busy: Boolean = false,
    val progress: Float? = null,
    val file: File? = null,
)

private class UpdateFailure(val text: String) : Exception()

private val releaseCheckLock = Any()
private const val ACTIVE_CHECK_INTERVAL = 30_000L

class ReleaseUpdater(private val context: Context, private val scope: CoroutineScope) {
    private val cache = context.getSharedPreferences("release_cache", 0)
    val state = MutableStateFlow(cachedRelease() ?: UpdateState())

    private fun releaseLink(tag: String) =
        "https://github.com/Exempale/XMP./releases/download/$tag/XMP-${tag.removePrefix("v")}.apk"

    private fun cachedRelease(): UpdateState? {
        val tag = cache.getString("tag", null) ?: return null
        if (!tag.matches(Regex("v[0-9]+(?:\\.[0-9]+)+"))) return null
        if (!newerTag(tag, BuildConfig.VERSION_NAME)) return UpdateState("Установлена актуальная версия")
        return UpdateState("Доступна версия $tag", Release(
            tag, cache.getString("notes", "").orEmpty(), releaseLink(tag), cache.getLong("bytes", 0L)
        ))
    }

    private fun recentlyChecked(interval: Long): Boolean {
        val now = System.currentTimeMillis()
        val previous = cache.getLong("lastAttempt", 0L)
        return now >= previous && now - previous < interval
    }

    private fun retryPending() = System.currentTimeMillis() < cache.getLong("retryAfter", 0L)

    private fun claimCheck(): Boolean = synchronized(releaseCheckLock) {
        if (retryPending() || recentlyChecked(ACTIVE_CHECK_INTERVAL)) return@synchronized false
        cache.edit { putLong("lastAttempt", System.currentTimeMillis()) }
        true
    }

    fun checkAutomatically() {
        val current = state.value
        if (current.busy || current.file != null) return
        val cached = cachedRelease()
        if (cached?.release != null && cached.release.tag != current.release?.tag) state.value = cached
        if (retryPending() || recentlyChecked(ACTIVE_CHECK_INTERVAL)) return
        runUpdate()
    }

    suspend fun checkInBackground(): Release? = withContext(Dispatchers.IO) {
        if (!claimCheck()) return@withContext cachedRelease()?.release
        try {
            latest().release
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            cachedRelease()?.release
        }
    }

    private fun connection(link: String): HttpsURLConnection =
        (URL(link).openConnection() as HttpsURLConnection).apply {
            connectTimeout = 12000
            readTimeout = 25000
            setRequestProperty("User-Agent", "XMP-Android/" + BuildConfig.VERSION_NAME)
        }

    private fun defer(request: HttpsURLConnection): Nothing {
        val seconds = request.getHeaderField("Retry-After")?.toLongOrNull() ?: 3600L
        cache.edit { putLong("retryAfter", System.currentTimeMillis() + seconds.coerceIn(60, 86400) * 1000) }
        throw UpdateFailure("Повторная проверка обновлений позже")
    }

    private fun latest(): UpdateState {
        // The public releases redirect gives the current tag without the REST API quota.
        // A short time bucket avoids stale redirects in intermediate HTTP caches.
        val bucket = System.currentTimeMillis() / ACTIVE_CHECK_INTERVAL
        val request = connection("https://github.com/Exempale/XMP./releases/latest?xmp=$bucket")
        request.instanceFollowRedirects = false
        request.useCaches = false
        request.setRequestProperty("Cache-Control", "no-cache")
        val tag = try {
            when (request.responseCode) {
                301, 302, 307, 308 -> {
                    val location = request.getHeaderField("Location") ?: throw IOException()
                    val prefix = "https://github.com/Exempale/XMP./releases/tag/"
                    location.takeIf { it.startsWith(prefix) }?.removePrefix(prefix)
                        ?.takeIf { it.matches(Regex("v[0-9]+(?:\\.[0-9]+)+")) } ?: throw IOException()
                }
                404 -> return UpdateState("Пока нет опубликованных релизов")
                403, 429 -> defer(request)
                else -> throw IOException()
            }
        } finally {
            request.disconnect()
        }

        if (!newerTag(tag, BuildConfig.VERSION_NAME)) {
            cache.edit { putString("tag", tag).remove("notes").remove("bytes") }
            return UpdateState("Установлена актуальная версия")
        }

        val existing = cachedRelease()?.release
        if (existing?.tag == tag && existing.bytes > 0) return UpdateState("Доступна версия $tag", existing)

        // Releases may include a small metadata asset. Older releases still work via their APK URL.
        var notes = ""
        var bytes = 0L
        val metadata = connection("https://github.com/Exempale/XMP./releases/download/$tag/update.json")
        try {
            if (metadata.responseCode == 200) {
                val data = JSONObject(metadata.inputStream.bufferedReader().use { it.readText().take(16384) })
                if (data.optString("tag") == tag) {
                    notes = data.optString("notes").trim().take(500)
                    bytes = data.optLong("bytes").coerceAtLeast(0)
                }
            }
        } catch (_: Exception) {
            // The public tag and signed APK remain sufficient for updating.
        } finally {
            metadata.disconnect()
        }
        cache.edit { putString("tag", tag).putString("notes", notes).putLong("bytes", bytes) }
        return UpdateState("Доступна версия $tag", Release(tag, notes, releaseLink(tag), bytes))
    }

    @Suppress("DEPRECATION")
    private fun verify(file: File) {
        val pm = context.packageManager
        val installed = pm.getPackageInfo(context.packageName, PackageManager.GET_SIGNATURES)
        val apk =
            pm.getPackageArchiveInfo(file.absolutePath, PackageManager.GET_SIGNATURES)
                ?: throw UpdateFailure("Не удалось прочитать APK")
        if (apk.packageName != context.packageName || apk.versionCode <= installed.versionCode)
            throw UpdateFailure("Проверь пакет и номер сборки в релизе")
        if (
            apk.signatures.isNullOrEmpty() ||
                apk.signatures?.toSet() != installed.signatures?.toSet()
        )
            throw UpdateFailure("Подпись APK отличается от установленного XMP")
    }

    private suspend fun download(release: Release): UpdateState {
        val dir = File(context.cacheDir, "updates").apply { mkdirs() }
        val part = File(dir, "pending.apk")
        val apk = File(dir, "XMP.apk")
        val request = connection(release.link)
        try {
            if (request.responseCode != 200) throw IOException()
            val expected = release.bytes.takeIf { it > 0 } ?: request.contentLengthLong
            request.inputStream.use { input ->
                part.outputStream().use { output ->
                    val buffer = ByteArray(65536)
                    var total = 0L
                    var percent = -1
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val size = input.read(buffer)
                        if (size < 0) break
                        total += size
                        if (expected > 0 && total > expected) throw IOException()
                        output.write(buffer, 0, size)
                        if (expected > 0) {
                            val current = (total * 100 / expected).toInt()
                            if (current != percent) {
                                percent = current
                                state.value = UpdateState("Загрузка · $percent%", release, true, percent / 100f)
                            }
                        }
                    }
                    if (total <= 0 || expected > 0 && total != expected) throw IOException()
                }
            }
            state.value = UpdateState("Проверяем подпись…", release, true)
            verify(part)
            if (!part.renameTo(apk)) throw IOException()
            return UpdateState("Обновление готово", release, file = apk)
        } finally {
            request.disconnect()
            part.delete()
        }
    }

    fun runUpdate(release: Release? = null) {
        if (state.value.busy) return
        if (release == null) {
            if (!claimCheck()) {
                state.value = cachedRelease() ?: UpdateState("Повторная проверка обновлений позже")
                return
            }
        }
        state.value =
            UpdateState(if (release == null) "Проверяем релизы…" else "Загрузка…", release, true)
        scope.launch(Dispatchers.IO) {
            state.value =
                try {
                    if (release == null) latest() else download(release)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: UpdateFailure) {
                    if (release == null) cachedRelease() ?: UpdateState(e.text) else UpdateState(e.text, release)
                } catch (e: IOException) {
                    if (release == null) cachedRelease() ?: UpdateState("Проверка обновлений временно недоступна")
                    else UpdateState("Ошибка соединения или записи. Повтори попытку.", release)
                } catch (e: Exception) {
                    UpdateState("Не удалось обработать релиз", release)
                }
        }
    }
}

@Composable
fun UpdatePrompt(vm: Model) {
    val owner = LocalLifecycleOwner.current
    val status by vm.updater.state.collectAsStateWithLifecycle()
    var dismissedTag by rememberSaveable { mutableStateOf<String?>(null) }

    val config by vm.config.collectAsStateWithLifecycle()
    val battery by PowerSaver.battery.collectAsStateWithLifecycle()
    val saving = PowerSaver.active(config, battery)
    LaunchedEffect(owner, saving) {
        owner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (isActive) {
                vm.updater.checkAutomatically()
                delay(if (saving) 900_000L else ACTIVE_CHECK_INTERVAL)
            }
        }
    }

    val release = status.release ?: return
    if (release.tag == dismissedTag) return
    AlertDialog(
        onDismissRequest = { dismissedTag = release.tag },
        containerColor = Panel,
        title = { Text("Доступно обновление", fontWeight = FontWeight.Bold) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                UpdatePanel(vm)
            }
        },
        confirmButton = {
            TextButton(onClick = { dismissedTag = release.tag }) {
                Text("Позже", color = Ink)
            }
        },
    )
}

@Composable
fun UpdatePanel(vm: Model) {
    val status by vm.updater.state.collectAsStateWithLifecycle()
    val context = LocalContext.current
    fun install() {
        val file = status.file ?: return
        if (!file.exists()) {
            vm.updater.runUpdate(status.release)
            return
        }
        if (!context.packageManager.canRequestPackageInstalls()) {
            vm.notice.value = "Разреши установку приложений из XMP"
            return
        }
        try {
            val uri = FileProvider.getUriForFile(context, context.packageName + ".updates", file)
            context.startActivity(
                Intent(Intent.ACTION_VIEW)
                    .setDataAndType(uri, "application/vnd.android.package-archive")
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            )
        } catch (e: Exception) {
            vm.notice.value = "Не удалось открыть установщик Android"
        }
    }
    val permission =
        rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
            install()
        }
    Column(
        Modifier.fillMaxWidth().pane(22).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Outlined.SystemUpdate, null, tint = Red)
            Text(
                "Обновление XMP",
                Modifier.weight(1f).padding(start = 10.dp),
                fontWeight = FontWeight.Bold,
            )
            Text(BuildConfig.VERSION_NAME, color = Ink)
        }
        Text(status.message, color = Color.White, fontSize = 14.sp)
        status.release
            ?.notes
            ?.takeIf { it.isNotBlank() }
            ?.let { Text(it, color = Ink, fontSize = 13.sp) }
        val progress = status.progress
        if (progress != null)
            LinearProgressIndicator(
                progress = { progress },
                modifier = Modifier.fillMaxWidth(),
                color = Red,
            )
        else if (status.busy) LinearProgressIndicator(Modifier.fillMaxWidth(), color = Red)
        if (!status.busy)
            Button(
                {
                    when {
                        status.file == null -> vm.updater.runUpdate(status.release)
                        context.packageManager.canRequestPackageInstalls() -> install()
                        else ->
                            try {
                                permission.launch(
                                    Intent(
                                        Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                                        ("package:" + context.packageName).toUri(),
                                    )
                                )
                            } catch (e: Exception) {
                                vm.notice.value = "Разреши установку из XMP в настройках Android"
                            }
                    }
                },
                Modifier.fillMaxWidth(),
                shape = CircleShape,
                colors =
                    ButtonDefaults.buttonColors(containerColor = Ruby, contentColor = Color.White),
            ) {
                Text(
                    when {
                        status.file != null -> "Установить обновление"
                        status.release != null ->
                            if (status.release!!.bytes > 0) "Скачать · %.1f МБ".format(status.release!!.bytes / 1048576.0)
                            else "Скачать обновление"
                        else -> "Проверить обновления"
                    }
                )
            }
    }
}

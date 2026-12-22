package io.exempale.xmp

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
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

class ReleaseUpdater(private val context: Context, private val scope: CoroutineScope) {
    val state = MutableStateFlow(UpdateState())
    private var lastAutomaticCheck: Long? = null

    fun checkAutomatically() {
        val current = state.value
        if (current.busy || current.file != null) return
        val now = android.os.SystemClock.elapsedRealtime()
        if (lastAutomaticCheck?.let { now - it < 30 * 60 * 1000L } == true) return
        lastAutomaticCheck = now
        runUpdate()
    }

    private fun connection(link: String): HttpsURLConnection =
        (URL(link).openConnection() as HttpsURLConnection).apply {
            connectTimeout = 12000
            readTimeout = 25000
            setRequestProperty("User-Agent", "XMP-Android/" + BuildConfig.VERSION_NAME)
        }

    private fun latest(): UpdateState {
        val request = connection("https://api.github.com/repos/Exempale/XMP./releases/latest")
        val data =
            try {
                when (request.responseCode) {
                    404 -> return UpdateState("Пока нет опубликованных релизов")
                    403,
                    429 -> throw UpdateFailure("GitHub ограничил запросы. Попробуй позже.")
                    200 -> JSONObject(request.inputStream.bufferedReader().use { it.readText() })
                    else -> throw IOException()
                }
            } finally {
                request.disconnect()
            }
        val tag = data.getString("tag_name")
        if (!newerTag(tag, BuildConfig.VERSION_NAME))
            return UpdateState("Установлена актуальная версия")
        val assets = data.getJSONArray("assets")
        val asset =
            (0 until assets.length())
                .map { assets.getJSONObject(it) }
                .filter { it.getString("name").endsWith(".apk", true) }
                .sortedByDescending { it.getString("name").contains("universal", true) }
                .firstOrNull() ?: throw UpdateFailure("В релизе $tag пока нет APK")
        val link = asset.getString("browser_download_url")
        if (!link.startsWith("https://github.com/Exempale/XMP./releases/download/", true))
            throw UpdateFailure("Не удалось подтвердить адрес APK")
        val release =
            Release(tag, data.optString("body").trim().take(500), link, asset.getLong("size"))
        return UpdateState("Доступна версия $tag", release)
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
            if (request.responseCode != 200 || release.bytes <= 0) throw IOException()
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
                        if (total > release.bytes) throw IOException()
                        output.write(buffer, 0, size)
                        val current = (total * 100 / release.bytes).toInt()
                        if (current != percent) {
                            percent = current
                            state.value =
                                UpdateState("Загрузка · $percent%", release, true, percent / 100f)
                        }
                    }
                    if (total != release.bytes) throw IOException()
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
        state.value =
            UpdateState(if (release == null) "Проверяем релизы…" else "Загрузка…", release, true)
        scope.launch(Dispatchers.IO) {
            state.value =
                try {
                    if (release == null) latest() else download(release)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: UpdateFailure) {
                    UpdateState(e.text, release)
                } catch (e: IOException) {
                    UpdateState("Ошибка соединения или записи. Повтори попытку.", release)
                } catch (e: Exception) {
                    UpdateState("Не удалось обработать релиз", release)
                }
        }
    }
}

@Composable
fun UpdatePrompt(vm: Model) {
    val owner = LocalLifecycleOwner.current
    val online by vm.connected.collectAsStateWithLifecycle()
    val status by vm.updater.state.collectAsStateWithLifecycle()
    var dismissedTag by rememberSaveable { mutableStateOf<String?>(null) }

    LaunchedEffect(owner, online) {
        if (online) owner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (isActive) {
                vm.updater.checkAutomatically()
                delay(60_000)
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
                                        Uri.parse("package:" + context.packageName),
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
                            "Скачать · %.1f МБ"
                                .format(requireNotNull(status.release).bytes / 1048576.0)
                        else -> "Проверить обновления"
                    }
                )
            }
    }
}

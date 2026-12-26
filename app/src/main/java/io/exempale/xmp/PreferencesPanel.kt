package io.exempale.xmp

import androidx.core.graphics.get

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.*
import androidx.core.graphics.drawable.toBitmap
import androidx.datastore.preferences.core.*
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil.Coil
import coil.request.ImageRequest
import java.io.File
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import org.json.JSONObject

private val accents =
    listOf(0xffff3030, 0xffff8533, 0xffed4085, 0xff9061ee, 0xff357afb, 0xff009f91, 0xff53aa49,
        0xffffbf38, 0xffff786f, 0xffce81ff, 0xff97baff, 0xff26c7e8, 0xff54dfad, 0xffb7c3d6).map {
        Color(it)
    }
val rmsEnabledKey = booleanPreferencesKey("norm")
val rmsLevelKey = intPreferencesKey("rmsLevel")
const val DEFAULT_RMS = -18
fun rmsLevel(config: Preferences) = (config[rmsLevelKey] ?: DEFAULT_RMS).coerceIn(-24, -6)

val saverKey = booleanPreferencesKey("powerSaver")
private val autoKey = booleanPreferencesKey("autoSettings")
private val backupTimes = MutableStateFlow<List<Long>>(emptyList())

@Composable
fun ThemeSync(vm: Model, art: String?) {
    val config by vm.config.collectAsStateWithLifecycle()
    val base = accents.getOrElse(config[intPreferencesKey("accent")] ?: 0) { accents.first() }
    val battery by PowerSaver.battery.collectAsStateWithLifecycle()
    val dynamic = !PowerSaver.active(config, battery) && config[booleanPreferencesKey("dynamic")] == true
    val oled = config[booleanPreferencesKey("oled")] == true
    LaunchedEffect(oled) { oledState.value = oled }
    val palette = rememberCoverColors(art.takeIf { dynamic })
    LaunchedEffect(palette, dynamic, base) {
        accentState.value = if (dynamic) palette?.first ?: base else base
    }
}

@Composable
internal fun rememberCoverColors(art: String?): Pair<Color, Color>? {
    val context = androidx.compose.ui.platform.LocalContext.current
    val palette by produceState<Pair<Color, Color>?>(null, art) {
        if (art.isNullOrBlank()) {
            value = null
            return@produceState
        }
        value = withContext(Dispatchers.IO) {
            val request = ImageRequest.Builder(context).data(coverModel(art))
                .size(48).allowHardware(false).build()
            val bitmap = Coil.imageLoader(context).execute(request).drawable?.toBitmap(48, 48)
                ?: return@withContext null
            val sampler = CoverSampler()
            val hsv = FloatArray(3)
            for (x in 0 until bitmap.width) for (y in 0 until bitmap.height) {
                val pixel = bitmap[x, y]
                if (android.graphics.Color.alpha(pixel) < 128) continue
                android.graphics.Color.colorToHSV(pixel, hsv)
                sampler.add(hsv[0], hsv[1], hsv[2])
            }
            sampler.colors()
        }
    }
    return palette
}

private fun File.snapshots() =
    listFiles().orEmpty().filter { it.extension == "json" }.sortedByDescending { it.name }

fun startSnapshots(repo: Repository) {
    val directory = File(repo.context.filesDir, "settings-history")
    CoroutineScope(Dispatchers.IO + SupervisorJob()).launch {
        directory.mkdirs()
        fun refresh() {
            backupTimes.value =
                directory.snapshots().mapNotNull { it.nameWithoutExtension.toLongOrNull() }
        }
        refresh()
        combine(repo.context.settings.data, repo.dao.profiles()) { prefs, profiles ->
                if (prefs[autoKey] == false) return@combine null
                val settings = JSONObject()
                prefs.asMap().forEach { (key, value) ->
                    if (key != avatarKey && key != autoKey) settings.put(key.name, value)
                }
                val waves = JSONObject()
                profiles.forEach { waves.put(it.name, it.json) }
                JSONObject().put("settings", settings).put("profiles", waves).toString()
            }
            .distinctUntilChanged()
            .collect { data ->
                if (data == null) return@collect
                try {
                    val last = directory.snapshots().firstOrNull()
                    if (last?.readText() == data) return@collect
                    val temp = File(directory, "pending")
                    temp.writeText(data)
                    check(
                        temp.renameTo(
                            File(directory, System.currentTimeMillis().toString() + ".json")
                        )
                    )
                    directory.snapshots().drop(10).forEach { it.delete() }
                    refresh()
                } catch (e: java.io.IOException) {
                    android.util.Log.w("XMP", "Settings backup failed", e)
                }
            }
    }
}

private fun Model.restoreSettings(time: Long) = task {
    val snapshot =
        withContext(Dispatchers.IO) {
            JSONObject(File(c.filesDir, "settings-history/$time.json").readText())
        }
    val data = snapshot.getJSONObject("settings")
    val waves = snapshot.getJSONObject("profiles")
    waves.keys().forEach { name -> dao.profile(WaveProfile(name, waves.getString(name))) }
    c.settings.edit { values ->
        val avatar = values[avatarKey]
        val auto = values[autoKey]
        values.clear()
        if (avatar != null) values[avatarKey] = avatar
        if (auto != null) values[autoKey] = auto
        data.keys().forEach { name ->
            when (val value = data.get(name)) {
                is Int -> values[intPreferencesKey(name)] = value
                is String -> values[stringPreferencesKey(name)] = value
                is Boolean -> values[booleanPreferencesKey(name)] = value
            }
        }
    }
    notice.value = "Настройки восстановлены"
}

@Composable
fun PersonalSettings(vm: Model, config: Preferences) {
    var open by remember { mutableStateOf(false) }
    Column(
        Modifier.fillMaxWidth().pane(22).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(
            Modifier.fillMaxWidth().clickable { open = !open }.padding(vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(Icons.Outlined.Tune, null, tint = Red)
            Text(
                "Звук и оформление",
                Modifier.weight(1f).padding(start = 12.dp),
                fontWeight = FontWeight.Bold,
            )
            Icon(if (open) Icons.Outlined.ExpandLess else Icons.Outlined.ExpandMore, null)
        }
        if (open) {
            val seconds = config[intPreferencesKey("fadeSeconds")] ?: 0
            var value by remember(seconds) { mutableFloatStateOf(seconds.toFloat()) }
            Text(if (value < 1) "Без пауз · Gapless" else "Crossfade · " + value.toInt() + " с")
            Slider(
                remember { SliderState(value, 11, 0f..12f) }.also { it.value = value },
                { value = it },
                onValueChangeFinished = { vm.setting("fadeSeconds", value.toInt()) },
            )
            HorizontalDivider(color = Line)
            LabelFontPicker(vm)
            Text("Цвет акцента")
            val active = config[intPreferencesKey("accent")] ?: 0
            FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp), maxItemsInEachRow = 7) {
                accents.forEachIndexed { index, color ->
                    Box(
                        Modifier.size(40.dp).clip(CircleShape).background(color).clickable {
                            vm.setting("accent", index)
                        },
                        contentAlignment = Alignment.Center,
                    ) {
                        if (index == active)
                            Icon(Icons.Outlined.Check, "Выбран", tint = if (color.luminance() > .3f) Color.Black else Color.White)
                    }
                }
            }
            ProfileSwitch("Цвет из обложки", config[booleanPreferencesKey("dynamic")] == true) {
                vm.setting("dynamic", it)
            }
            ProfileSwitch("Анимированный фон плеера", config[booleanPreferencesKey("coverMotion")] != false) {
                vm.setting("coverMotion", it)
            }
            ProfileSwitch("OLED · чёрный фон", config[booleanPreferencesKey("oled")] == true) {
                vm.setting("oled", it)
            }
        }
    }
}

@Composable
fun SettingsCopies(vm: Model, config: Preferences) {
    var restore by remember { mutableStateOf<Long?>(null) }
    val times by backupTimes.collectAsStateWithLifecycle()
    var expanded by remember { mutableStateOf(false) }
    Column(Modifier.fillMaxWidth()) {
        ProfileSwitch("Автокопии настроек", config[autoKey] != false) {
            vm.setting("autoSettings", it)
        }
        Text("Последние 10 изменений на этом устройстве", fontSize = 12.sp, color = Ink)
        if (times.isNotEmpty())
            TextButton({ expanded = !expanded }) {
                Text(if (expanded) "Свернуть" else "Восстановить настройки", color = Red)
            }
        if (expanded)
            times.forEach { time ->
                TextButton({ restore = time }) {
                    Text(
                        java.text
                            .SimpleDateFormat(
                                "dd.MM.yyyy · HH:mm:ss",
                                androidx.compose.ui.platform.LocalLocale.current.platformLocale,
                            )
                            .format(java.util.Date(time)),
                        color = Color.White,
                    )
                }
            }
    }
    restore?.let { time ->
        AlertDialog(
            onDismissRequest = { restore = null },
            title = { Text("Восстановить настройки?") },
            text = {
                Text(
                    "Текущие параметры приложения будут заменены. Сохранённые профили волны с совпадающими именами обновятся."
                )
            },
            confirmButton = {
                TextButton({
                    vm.restoreSettings(time)
                    restore = null
                }) {
                    Text("Восстановить")
                }
            },
            dismissButton = { TextButton({ restore = null }) { Text("Отмена") } },
        )
    }
}

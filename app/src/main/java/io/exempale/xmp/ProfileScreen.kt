package io.exempale.xmp

import androidx.compose.material.icons.automirrored.outlined.Logout

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.*
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.*
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.exempale.provider.Sources

@Composable
fun Settings(vm: Model, status: String, all: List<Song>, statsOpen: () -> Unit) {
    var editProfile by rememberSaveable { mutableStateOf(false) }
    val config by vm.config.collectAsStateWithLifecycle()
    val states by remember { vm.dao.states() }.collectAsStateWithLifecycle(emptyList())
    val pending by remember { vm.dao.unsent() }.collectAsStateWithLifecycle(0)
    val transfers by remember { vm.dao.transfers() }.collectAsStateWithLifecycle(emptyList())
    val connected by vm.authenticated.collectAsStateWithLifecycle()
    val services by vm.services.collectAsStateWithLifecycle()
    val anyConnected = connected || services.isNotEmpty()
    val telegram by vm.telegram.state.collectAsStateWithLifecycle()
    val stats =
        remember(all) {
            Triple(
                all.count { it.track.liked },
                all.count { it.path != null },
                all.sumOf { it.bytes ?: 0L },
            )
        }
    val syncing = status.contains("Свер", true) || status.contains("Синхронизация", true)
    var accountOpen by rememberSaveable { mutableStateOf(false) }
    var downloadsOpen by rememberSaveable { mutableStateOf(false) }
    var audioOpen by rememberSaveable { mutableStateOf(false) }
    var backupOpen by rememberSaveable { mutableStateOf(false) }
    var logout by remember { mutableStateOf(false) }
    var timer by rememberSaveable { mutableIntStateOf(0) }
    val backup =
        rememberLauncherForActivityResult(
            ActivityResultContracts.CreateDocument("application/json")
        ) {
            it?.let { vm.backup(it, false) }
        }
    val restore =
        rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) {
            it?.let { vm.backup(it, true) }
        }
    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 18.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Box(Modifier.fillMaxWidth().padding(top = 12.dp, bottom = 3.dp)) {
            LibraryDots(Modifier.matchParentSize())
            Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
                Logo()
                ProfileTitle()
            }
        }
        Column(
            Modifier.fillMaxWidth().pane(22).padding(15.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                ProfileImage(config[avatarKey], 53) { editProfile = true }
                Column(Modifier.weight(1f).clickable { editProfile = true }) {
                    Text(
                        config[displayNameKey].orEmpty().ifBlank { "Мой профиль" },
                        fontSize = 19.sp,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Box(
                            Modifier.size(7.dp)
                                .clip(CircleShape)
                                .background(
                                    if (anyConnected || telegram.name != null) Color(0xff64d499)
                                    else Ink
                                )
                        )
                        Text(
                            if (anyConnected) status.ifBlank { "Подключено" }
                            else telegram.name?.let { "Telegram · $it" } ?: "Аккаунт не подключён",
                            color = Ink,
                            fontSize = 12.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                Btn(Icons.Outlined.Edit, "Редактировать профиль") { editProfile = true }
                if (anyConnected)
                    Btn(Icons.Outlined.Sync, "Обновить", Red) {
                        schedule(vm.c, force = true)
                        vm.notice.value = "Запрошена синхронизация"
                    }
            }
            if (editProfile)
                EditProfile(vm, config[displayNameKey].orEmpty(), config[avatarKey]) {
                    editProfile = false
                }
            if (!connected) SignIn(vm)
            else {
                val stamp = states.find { it.key == "last" }?.status?.toLongOrNull()
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(
                            if (pending > 0) "В очереди · $pending" else "Нет изменений в очереди",
                            fontSize = 13.sp,
                        )
                        if (stamp != null)
                            Text(
                                java.text.DateFormat.getDateTimeInstance(3, 3)
                                    .format(java.util.Date(stamp)),
                                color = Ink,
                                fontSize = 11.sp,
                            )
                    }
                    if (syncing) CircularProgressIndicator(Modifier.size(22.dp), strokeWidth = 2.dp)
                }
            }
            HorizontalDivider(color = Color(0xff282828))
            ProfileRow(
                Icons.Outlined.Settings,
                "Настройки аккаунта",
                if (accountOpen) "Свернуть" else "Telegram · вход и загрузки",
                accountOpen,
            ) {
                accountOpen = !accountOpen
            }
            if (accountOpen) {
                TelegramPanel(vm)
                ServicesPanel(vm)
                if (anyConnected) {
                    ProfileSwitch(
                        "Удалять HTTPS-копию при снятии лайка",
                        config[booleanPreferencesKey("removeUnliked")] == true,
                    ) {
                        vm.setting("removeUnliked", it)
                    }
                    Text(
                        "Импортированные файлы и текущая очередь сохраняются.",
                        color = Ink,
                        fontSize = 12.sp,
                    )
                    ProfileSwitch(
                        "Скачивать лайки автоматически",
                        config[booleanPreferencesKey("autoDl")] ?: true,
                    ) {
                        vm.setting("autoDl", it)
                    }
                    Text("Качество загрузки", fontSize = 13.sp, fontWeight = FontWeight.Medium)
                    val quality = config[intPreferencesKey("dlq")] ?: 0
                    LazyRow(horizontalArrangement = Arrangement.spacedBy(7.dp)) {
                        itemsIndexed(listOf("Лучшее", "320", "192", "128")) { index, label ->
                            val value = listOf(0, 320, 192, 128)[index]
                            FilterChip(
                                quality == value,
                                { vm.setting("dlq", value) },
                                { Text(label) },
                            )
                        }
                    }
                    val names by vm.playlists.collectAsStateWithLifecycle()
                    val listSource by vm.playlistSource.collectAsStateWithLifecycle()
                    Text("Плейлисты сервисов", fontWeight = FontWeight.Medium)
                    LazyRow(horizontalArrangement = Arrangement.spacedBy(7.dp)) {
                        itemsIndexed(
                            (if (connected) listOf(Sources.YANDEX) else emptyList()) +
                                services.toList()
                        ) { _, source ->
                            FilterChip(
                                listSource == source,
                                { vm.userLists(source) },
                                { Text(serviceLabel(source)) },
                            )
                        }
                    }
                    names.forEach { ref ->
                        OutlinedButton({ vm.importList(ref, listSource) }) {
                            Text("+  " + ref.title)
                        }
                    }
                    if (connected) {
                        OAuthSettings(vm, connected = true)
                        TextButton({ logout = true }) {
                            Icon(Icons.AutoMirrored.Outlined.Logout, null, tint = Red)
                            Spacer(Modifier.width(8.dp))
                            Text("Выйти из Яндекс Музыки", color = Red)
                        }
                    }
                }
            }
        }
        Box(Modifier.fillMaxWidth().pane(20).padding(horizontal = 14.dp)) {
            ProfileRow(
                Icons.Outlined.BarChart,
                "Статистика",
                "Мои итоги и история",
                false,
                statsOpen,
            )
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(9.dp)) {
            MetricCard(
                Modifier.weight(1f),
                Icons.Outlined.FavoriteBorder,
                stats.first.toString(),
                "Лайки",
            )
            MetricCard(
                Modifier.weight(1f),
                Icons.Outlined.DownloadDone,
                stats.second.toString(),
                "На устройстве",
            )
            MetricCard(
                Modifier.weight(1f),
                Icons.Outlined.Storage,
                "%.0f".format(stats.third / 1048576.0),
                "МБ музыки",
            )
        }
        PersonalSettings(vm, config)
        UpdatePanel(vm)
        Text("Настройки", fontSize = 19.sp, fontWeight = FontWeight.SemiBold)
        Column(Modifier.fillMaxWidth().pane(20).padding(horizontal = 14.dp, vertical = 5.dp)) {
            val active = transfers.count { it.active }
            ProfileRow(
                Icons.Outlined.Download,
                "Загрузки",
                if (active > 0) "$active в очереди" else "Файлы и обложки",
                downloadsOpen,
            ) {
                downloadsOpen = !downloadsOpen
            }
            if (downloadsOpen) {
                Downloads(vm, all, showHeading = false)
                ProfileSwitch("Только Wi-Fi", config[booleanPreferencesKey("wifi")] ?: false) {
                    vm.task {
                        vm.setting("wifi", it).join()
                        vm.repo.scheduleArt()
                    }
                }
                ProfileSwitch(
                    "Пауза загрузки обложек",
                    config[booleanPreferencesKey("paused")] ?: false,
                ) {
                    vm.task {
                        vm.setting("paused", it).join()
                        vm.repo.scheduleArt()
                    }
                }
                Text(
                    "Обложки · " + (states.find { it.key == "art" }?.status ?: "нет загрузок"),
                    color = Ink,
                    fontSize = 12.sp,
                    modifier = Modifier.padding(bottom = 12.dp),
                )
            }
            HorizontalDivider(color = Color(0xff282828))
            ProfileRow(
                Icons.Outlined.Equalizer,
                "Звук и воспроизведение",
                "Эквалайзер · таймер сна",
                audioOpen,
            ) {
                audioOpen = !audioOpen
            }
            if (audioOpen) {
                ProfileSwitch("Энергосбережение", config[saverKey] == true) {
                    vm.setting("powerSaver", it)
                }
                ProfileSwitch("Автоматическое энергосбережение", config[autoSaverKey] == true) {
                    vm.setting("autoPowerSaver", it)
                }
                if (config[autoSaverKey] == true) {
                    val threshold = config[saverThresholdKey] ?: 20
                    var selectedThreshold by
                        remember(threshold) { mutableFloatStateOf(threshold.toFloat()) }
                    Text("Включать при заряде ≤ ${selectedThreshold.toInt()}%", color = Ink)
                    Slider(
                        state = remember { SliderState(selectedThreshold, 98, 1f..100f) }.also { it.value = selectedThreshold },
                        onValueChange = { selectedThreshold = it },
                        onValueChangeFinished = {
                            vm.setting("powerSaverThreshold", selectedThreshold.toInt())
                        },
                    )
                }
                val battery by PowerSaver.battery.collectAsStateWithLifecycle()
                Text(
                    if (battery.plugged) "На зарядке · энергосбережение отключено"
                    else if (PowerSaver.active(config, battery)) "Энергосбережение активно"
                    else "Энергосбережение выключено",
                    color = Ink,
                    fontSize = 12.sp,
                )
                Text(
                    "Отключает визуализацию, цвет из обложки, кроссфейд и предзагрузку. Анализ треков — на зарядке. Виджет и проверка обновлений работают реже.",
                    color = Ink,
                    fontSize = 12.sp,
                )
                ProfileSwitch("Искать текст заранее", config[autoLyricsKey] != false) {
                    vm.setting(autoLyricsKey.name, it)
                }
                Text("При старте трека XMP отправляет в LRCLIB название и исполнителя для поиска текста.", color = Ink, fontSize = 12.sp)
                if (config[autoLyricsKey] != false) {
                    ProfileSwitch("Распознавание Whisper", config[voiceLyricsKey] != false) {
                        vm.setting(voiceLyricsKey.name, it)
                    }
                    Text("Если текста нет, XMP распознаёт вокал на устройстве. Возможны ошибки и повышенный расход батареи. При энергосбережении распознавание отключается.", color = Ink, fontSize = 12.sp)
                }
                ProfileSwitch("Автозамена источника", config[replacementKey] != false) {
                    vm.setting(replacementKey.name, it)
                }
                Text("Если запись недоступна, XMP ищет копию на устройстве и в подключённых сервисах по названию, артисту и длительности.", color = Ink, fontSize = 12.sp)
                ProfileSwitch("Умная очередь", config[booleanPreferencesKey("smartQueue")] != false) {
                    vm.setting("smartQueue", it)
                }
                Text("После последнего трека продолжать по настройкам «Моей волны». При повторе и перемешивании подбор приостанавливается.", color = Ink, fontSize = 12.sp)
                ProfileSwitch("Визуализация", config[booleanPreferencesKey("visual")] ?: true) {
                    vm.setting("visual", it)
                }
                ProfileSwitch("Нормализация по RMS", config[rmsEnabledKey] ?: false) {
                    vm.setting("norm", it)
                }
                if (config[rmsEnabledKey] == true) {
                    val savedLevel = rmsLevel(config)
                    var level by remember(savedLevel) { mutableFloatStateOf(savedLevel.toFloat()) }
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Text("Уровень RMS", Modifier.weight(1f))
                        Text("${level.toInt()} дБ", color = Red, fontWeight = FontWeight.Bold)
                    }
                    Slider(
                        state = remember { SliderState(level, 17, -24f..-6f) }.also { it.value = level },
                        onValueChange = { level = it },
                        onValueChangeFinished = { vm.setting(rmsLevelKey.name, level.toInt()) },
                        colors = SliderDefaults.colors(thumbColor = Red, activeTrackColor = Red),
                    )
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        Text("Тише", color = Ink, fontSize = 12.sp)
                        Text("Громче", color = Ink, fontSize = 12.sp)
                    }
                    TextButton(onClick = { vm.setting(rmsLevelKey.name, DEFAULT_RMS) }) {
                        Text("Вернуть $DEFAULT_RMS дБ", color = Red)
                    }
                }
                Text("Таймер сна · минуты", fontSize = 13.sp)
                LazyRow(horizontalArrangement = Arrangement.spacedBy(7.dp)) {
                    itemsIndexed(listOf(0, 15, 30, 45, 60, 90)) { _, minutes ->
                        FilterChip(
                            timer == minutes,
                            {
                                timer = minutes
                                Audio.engine?.timer(minutes)
                                vm.notice.value =
                                    if (minutes == 0) "Таймер отключён"
                                    else "Пауза через $minutes мин"
                            },
                            { Text(if (minutes == 0) "Выкл" else "$minutes") },
                        )
                    }
                }
                Text("Эквалайзер", fontSize = 13.sp)
                val presets = remember(audioOpen) { Audio.engine?.presets().orEmpty() }
                if (presets.isEmpty())
                    Text(
                        "Нет доступных пресетов аудиосессии",
                        color = Ink,
                        fontSize = 12.sp,
                        modifier = Modifier.padding(vertical = 8.dp),
                    )
                else
                    LazyRow(horizontalArrangement = Arrangement.spacedBy(7.dp)) {
                        itemsIndexed(listOf("Выкл") + presets) { index, name ->
                            TextButton({
                                vm.notice.value =
                                    if (Audio.engine?.preset(index - 1) == true) name
                                    else "Недоступно"
                            }) {
                                Text(name)
                            }
                        }
                    }
            }
            HorizontalDivider(color = Color(0xff282828))
            ProfileRow(
                Icons.Outlined.Backup,
                "Резервная копия",
                "Медиатека и настройки",
                backupOpen,
            ) {
                backupOpen = !backupOpen
            }
            if (backupOpen) {
                SettingsCopies(vm, config)
                HorizontalDivider(Modifier.padding(vertical = 12.dp))
                Text(
                    "Сохраните теги, отметки, плейлисты и профили в JSON. Восстановление заменяет совпадающие записи.",
                    color = Ink,
                    fontSize = 13.sp,
                )
                Row {
                    TextButton({ backup.launch("XMP.json") }) { Text("Сохранить") }
                    TextButton({ restore.launch(arrayOf("application/json")) }) {
                        Text("Восстановить")
                    }
                }
            }
        }
        Text(
            "XMP.  ·  " + BuildConfig.VERSION_NAME,
            color = Ink,
            fontSize = 12.sp,
            modifier = Modifier.align(Alignment.CenterHorizontally).padding(bottom = 18.dp),
        )
    }
    SpotifyOfferDialog(vm)
    TransferDialog(vm)
    if (logout)
        AlertDialog(
            onDismissRequest = { logout = false },
            title = { Text("Выйти из аккаунта?") },
            confirmButton = {
                TextButton({
                    logout = false
                    vm.logout()
                }) {
                    Text("Выйти", color = Red)
                }
            },
            dismissButton = { TextButton({ logout = false }) { Text("Отмена") } },
        )
}

@Composable
private fun ProfileTitle() {
    val glyphs = remember {
        listOf(
                "11111/10001/10001/10001/10001/10001/10001",
                "11110/10001/10001/11110/10000/10000/10000",
                "01110/10001/10001/10001/10001/10001/01110",
                "00100/01110/10101/10101/01110/00100/00100",
                "10001/10011/10011/10101/11001/11001/10001",
                "00111/01001/01001/01001/01001/10001/10001",
                "10000/10000/10000/11110/10001/10001/11110",
            )
            .map { it.split('/') }
    }
    Canvas(
        Modifier.height(32.dp).aspectRatio(41f / 7f).semantics { contentDescription = "Профиль" }
    ) {
        val pitch = size.height / 7f
        glyphs.forEachIndexed { index, lines ->
            lines.forEachIndexed { y, line ->
                line.forEachIndexed { x, dot ->
                    if (dot == '1')
                        drawCircle(
                            Color.White,
                            pitch * .33f,
                            Offset((index * 6 + x + .5f) * pitch, (y + .5f) * pitch),
                        )
                }
            }
        }
    }
}

@Composable
private fun MetricCard(modifier: Modifier, icon: ImageVector, value: String, label: String) {
    Column(modifier.pane(17).padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Icon(icon, null, tint = Red, modifier = Modifier.size(19.dp))
        Text(value, fontSize = 23.sp, fontWeight = FontWeight.SemiBold, maxLines = 1)
        Text(label, color = Ink, fontSize = 10.sp, maxLines = 1)
    }
}

@Composable
private fun ProfileRow(
    icon: ImageVector,
    title: String,
    subtitle: String,
    expanded: Boolean,
    click: () -> Unit,
) {
    Row(
        Modifier.fillMaxWidth().clickable(onClick = click).padding(vertical = 13.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Box(
            Modifier.size(38.dp).clip(RoundedCornerShape(12.dp)).background(Color(0xff251b1c)),
            contentAlignment = Alignment.Center,
        ) {
            Icon(icon, null, tint = Red, modifier = Modifier.size(21.dp))
        }
        Column(Modifier.weight(1f)) {
            Text(title, fontWeight = FontWeight.Medium, fontSize = 15.sp)
            Text(subtitle, color = Ink, fontSize = 12.sp)
        }
        Icon(
            if (expanded) Icons.Outlined.ExpandLess else Icons.Outlined.ExpandMore,
            null,
            tint = Ink,
        )
    }
}

@Composable
internal fun ProfileSwitch(label: String, checked: Boolean, change: (Boolean) -> Unit) {
    Row(
        Modifier.fillMaxWidth().padding(vertical = 3.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(label, Modifier.weight(1f).padding(end = 10.dp), fontSize = 13.sp)
        Switch(
            checked,
            change,
            colors =
                SwitchDefaults.colors(checkedTrackColor = Ruby, checkedThumbColor = Color.White),
        )
    }
}

// ——— Подключение музыкальных сервисов ———

private fun serviceIntent(vm: Model, service: String) =
    android.content
        .Intent(
            vm.c,
            when (service) {
                Sources.YOUTUBE -> ServiceAuthActivity::class.java
                else -> BrowserLogin::class.java
            },
        )
        .putExtra("service", service)

@Composable
internal fun ServicesPanel(vm: Model) {
    val services by vm.services.collectAsStateWithLifecycle()
    val premium by vm.spotifyPremium.collectAsStateWithLifecycle()
    val connected by vm.authenticated.collectAsStateWithLifecycle()
    val syncStates by vm.dao.states().collectAsStateWithLifecycle(emptyList())
    fun status(source: String) = syncStates.find { it.key == "sync:$source" }?.status
    val auth =
        rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result
            ->
            val service = result.data?.getStringExtra("service").orEmpty()
            val payload = result.data?.getStringExtra("payload")
            if (payload != null && service.isNotBlank()) vm.connectService(service, payload)
            else vm.notice.value = result.data?.getStringExtra("error") ?: "Вход не завершён"
        }
    fun open(service: String) {
        auth.launch(serviceIntent(vm, service))
    }
    Column(Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
        Text("Музыкальные сервисы", fontSize = 15.sp, fontWeight = FontWeight.Medium)
        ServiceRow(
            Sources.title(Sources.YANDEX),
            if (connected) status(Sources.YANDEX) ?: "Подключено" else "Не подключено",
        )
        val scConnected = Sources.SOUNDCLOUD in services
        ServiceRow(
            Sources.title(Sources.SOUNDCLOUD),
            if (scConnected) status(Sources.SOUNDCLOUD) ?: "Подключено" else "Не подключено",
            { open(Sources.SOUNDCLOUD) },
            if (scConnected) ({ vm.disconnectService(Sources.SOUNDCLOUD) }) else null,
        )
        val spConnected = Sources.SPOTIFY in services
        val spStatus =
            when {
                !spConnected -> "Не подключено"
                premium == true -> "Подключено · Premium"
                premium == false -> "Подключено · без Premium"
                else -> "Подключено · подписка не определена"
            }
        ServiceRow(
            Sources.title(Sources.SPOTIFY),
            listOfNotNull(spStatus, status(Sources.SPOTIFY).takeIf { spConnected }).joinToString(" · "),
            { open(Sources.SPOTIFY) },
            if (spConnected) ({ vm.disconnectService(Sources.SPOTIFY) }) else null,
        )
        val ytConnected = Sources.YOUTUBE in services
        ServiceRow(
            Sources.title(Sources.YOUTUBE),
            if (ytConnected) status(Sources.YOUTUBE) ?: "Подключено" else "Не подключено",
            { open(Sources.YOUTUBE) },
            if (ytConnected) ({ vm.disconnectService(Sources.YOUTUBE) }) else null,
        )
        for (service in listOf(Sources.SOUNDCLOUD, Sources.SPOTIFY, Sources.YOUTUBE)) {
            if (service in services) TextButton({ open(service) }) {
                Text("Повторно войти в " + Sources.title(service))
            }
        }
    }
    if (Sources.SPOTIFY in services) {
        TextButton({ vm.checkSpotify() }) { Text("Проверить Spotify Premium") }
        Text(
            "Librespot встроен в XMP. Для запуска трека из кэша требуется действующая сессия Spotify.",
            color = Ink,
            fontSize = 12.sp,
        )
        LazyRow(horizontalArrangement = Arrangement.spacedBy(7.dp)) {
            itemsIndexed(
                (if (connected) listOf(Sources.YANDEX) else emptyList()) +
                    services.filter { it != Sources.SPOTIFY }
            ) { _, source ->
                TextButton({ vm.transferSpotify(source) }) {
                    Text("Перенос в " + serviceLabel(source))
                }
            }
        }
    }
}

@Composable
private fun ServiceRow(
    name: String,
    status: String,
    connect: (() -> Unit)? = null,
    disconnect: (() -> Unit)? = null,
) {
    Row(
        Modifier.fillMaxWidth().padding(vertical = 5.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(name, fontSize = 14.sp)
            Text(status, color = Ink, fontSize = 12.sp)
        }
        if (disconnect != null)
            TextButton(onClick = disconnect) { Text("Отключить", color = Red, fontSize = 13.sp) }
        if (connect != null && disconnect == null) Button(onClick = connect) { Text("Войти") }
    }
}

@Composable
private fun SpotifyOfferDialog(vm: Model) {
    val offer by vm.spotifyOffer.collectAsStateWithLifecycle()
    val services by vm.services.collectAsStateWithLifecycle()
    val connected by vm.authenticated.collectAsStateWithLifecycle()
    var choose by rememberSaveable { mutableStateOf(false) }
    val auth =
        rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result
            ->
            val payload = result.data?.getStringExtra("payload")
            if (payload != null) {
                val service = result.data?.getStringExtra("service") ?: Sources.YOUTUBE
                vm.connectService(service, payload, transferAfter = true)
                vm.dismissSpotifyOffer()
            } else vm.notice.value = result.data?.getStringExtra("error") ?: "Вход не завершён"
        }
    if (!offer) return
    AlertDialog(
        onDismissRequest = { vm.dismissSpotifyOffer() },
        title = { Text("У вас отсутствует Spotify Premium") },
        text = {
            Text(
                "Предлагаем найти ваши любимые композиции в других музыкальных сервисах и " +
                    "перенести их в вашу медиатеку XMP.",
                fontSize = 14.sp,
            )
        },
        confirmButton = {
            Column {
                Button(
                    {
                        if (Sources.YOUTUBE in services) {
                            vm.dismissSpotifyOffer()
                            vm.transferSpotify(Sources.YOUTUBE)
                        } else auth.launch(serviceIntent(vm, Sources.YOUTUBE))
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = Ruby),
                ) {
                    Text("Подключить YouTube Music")
                }
                TextButton({ choose = !choose }) { Text("Выбрать другой сервис") }
                if (choose) {
                    if (connected)
                        TextButton({
                            vm.dismissSpotifyOffer()
                            vm.transferSpotify(Sources.YANDEX)
                        }) {
                            Text("Яндекс Музыка")
                        }
                    TextButton({
                        if (Sources.SOUNDCLOUD in services) {
                            vm.dismissSpotifyOffer()
                            vm.transferSpotify(Sources.SOUNDCLOUD)
                        } else auth.launch(serviceIntent(vm, Sources.SOUNDCLOUD))
                    }) {
                        Text("SoundCloud")
                    }
                }
                TextButton({ vm.dismissSpotifyOffer() }) { Text("Позже") }
            }
        },
    )
}

@Composable
private fun TransferDialog(vm: Model) {
    val state by vm.transfer.collectAsStateWithLifecycle()
    state ?: return
    val current = state ?: return
    AlertDialog(
        onDismissRequest = {},
        title = { Text("Перенос из Spotify") },
        text = {
            Column {
                Text(current.label, fontSize = 14.sp)
                Spacer(Modifier.height(10.dp))
                LinearProgressIndicator(
                    progress = {
                        if (current.total == 0) 0f
                        else current.done.toFloat() / current.total.coerceAtLeast(1)
                    },
                    modifier = Modifier.fillMaxWidth(),
                    color = Red,
                )
                Spacer(Modifier.height(8.dp))
                Text(
                    "${current.done} из ${current.total} · совпало ${current.matched}",
                    color = Ink,
                    fontSize = 12.sp,
                )
            }
        },
        confirmButton = {},
    )
}

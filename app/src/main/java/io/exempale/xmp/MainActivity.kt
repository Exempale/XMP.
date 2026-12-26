package io.exempale.xmp

import android.os.Bundle
import androidx.activity.*
import androidx.activity.compose.*
import androidx.activity.result.contract.ActivityResultContracts.*
import androidx.compose.animation.*
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.shape.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.List
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.font.*
import androidx.compose.ui.text.style.*
import androidx.compose.ui.unit.*
import androidx.core.content.edit
import androidx.core.net.toUri
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.media3.common.Player
import androidx.media3.session.MediaController
import dagger.hilt.android.AndroidEntryPoint
import io.exempale.provider.Sources
import kotlin.math.*
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

@AndroidEntryPoint
class MainActivity : ComponentActivity() {
    private val vm by viewModels<Model>()
    private val notificationPermission = registerForActivityResult(RequestPermission()) {}

    private fun handleMediaSearch(intent: android.content.Intent) {
        if (intent.action == android.provider.MediaStore.INTENT_ACTION_MEDIA_PLAY_FROM_SEARCH)
            vm.playLocalSearch(intent.getStringExtra(android.app.SearchManager.QUERY).orEmpty())
    }

    override fun onNewIntent(intent: android.content.Intent) {
        super.onNewIntent(intent)
        handleMediaSearch(intent)
        if (intent.action == "xmp.more") vm.widgetMenu.value = true
        if (intent.action == "xmp.radio") vm.radioTab.value = true
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState == null) handleMediaSearch(intent)
        if (savedInstanceState == null && intent.action == "xmp.more") vm.widgetMenu.value = true
        if (savedInstanceState == null && intent.action == "xmp.radio") vm.radioTab.value = true
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(android.graphics.Color.BLACK),
        )
        setContent { MaterialTheme(colorScheme = colors) { App(vm) } }
        if (
            android.os.Build.VERSION.SDK_INT >= 33 &&
                checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) !=
                    android.content.pm.PackageManager.PERMISSION_GRANTED
        ) {
            val prefs = getSharedPreferences("release_cache", 0)
            if (!prefs.getBoolean("notificationPermissionAsked", false)) {
                prefs.edit { putBoolean("notificationPermissionAsked", true) }
                notificationPermission.launch(android.Manifest.permission.POST_NOTIFICATIONS)
            }
        }
    }
}

fun clock(ms: Long) = "%d:%02d".format(ms / 60000, ms / 1000 % 60)

internal fun showPlaybackBar(modal: String, artistOpen: Boolean, onboard: Boolean) =
    !onboard && (modal.isEmpty() || artistOpen)

@Composable
fun App(vm: Model) {
    val all by vm.songs.collectAsStateWithLifecycle()
    val p by vm.controller.collectAsStateWithLifecycle()
    LaunchedEffect(p) {
        Audio.webPlayback.collect { videoId ->
            if (p?.currentMediaItem?.mediaId == "yt-$videoId") vm.youtubePage.value = videoId
        }
    }
    val youtubePage by vm.youtubePage.collectAsStateWithLifecycle()
    val context = androidx.compose.ui.platform.LocalContext.current
    LaunchedEffect(youtubePage) {
        val videoId = youtubePage ?: return@LaunchedEffect
        vm.youtubePage.value = null
        if (!videoId.matches(Regex("[A-Za-z0-9_-]{11}"))) {
            vm.notice.value = "Некорректная ссылка YouTube Music"
            return@LaunchedEffect
        }
        p?.pause()
        context.startActivity(
            android.content
                .Intent(context, ServiceAuthActivity::class.java)
                .putExtra("service", Sources.YOUTUBE)
                .putExtra("watchId", videoId)
        )
    }
    val online by vm.connected.collectAsStateWithLifecycle()
    val status by vm.sync.collectAsStateWithLifecycle()
    val profile by vm.profile.collectAsStateWithLifecycle()
    val profiles by vm.profiles.collectAsStateWithLifecycle()
    val settings by vm.config.collectAsStateWithLifecycle()
    val notice by vm.notice.collectAsStateWithLifecycle()
    val error by Audio.error.collectAsStateWithLifecycle()
    val busy by vm.busy.collectAsStateWithLifecycle()
    val battery by PowerSaver.battery.collectAsStateWithLifecycle()
    val saving = PowerSaver.active(settings, battery)
    val level by Audio.meter.collectAsStateWithLifecycle()
    var page by androidx.compose.runtime.saveable.rememberSaveable { mutableIntStateOf(0) }
    var podcasts by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf(false) }
    var modal by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf("") }
    var id by remember { mutableStateOf("") }
    var playing by remember { mutableStateOf(false) }
    var tick by remember { mutableIntStateOf(0) }
    val catalog by vm.indexed.collectAsStateWithLifecycle()
    val local = remember(catalog) { catalog.filter { it.path != null } }
    val device by vm.device.collectAsStateWithLifecycle()
    var station by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf(Broadcast.MEDVED) }
    val currentStation = id.broadcast()
    val air = radioNow(station, currentStation == station || (page == 3 && !podcasts && modal.isEmpty()))
    val live = when (currentStation) {
        null -> null
        station -> air.song
        else -> radioNow(currentStation, true).song
    }
    val originalSong =
        remember(id, p, catalog, all, device, live) {
            val parsed = parseTrackKey(id)
            catalog.find { it.track.id == id }
                ?: all.find { it.track.id == id }
                ?: device.find { it.track.id == id }
                ?: if (id.startsWith("stream-") || parsed != null) {
                    val meta = p?.currentMediaItem?.mediaMetadata
                    Song(
                        Track(
                            id,
                            live?.title
                                ?: meta?.title?.toString()
                                ?: if (id.startsWith("stream-")) "Поток"
                                else "Трек " + Sources.title(parsed?.first ?: "ya"),
                            live?.artist ?: meta?.artist?.toString().orEmpty(),
                            album = meta?.albumTitle?.toString().orEmpty(),
                            ms = p?.displayDuration() ?: 0L,
                            art = live?.art ?: meta?.artworkUri?.toString(),
                            remote = parsed?.second,
                            source = parsed?.first ?: "ya",
                            liked =
                                live?.let { vm.radioLiked(it, all) }
                                    ?: parsed?.let { (src, remote) ->
                                        all.any {
                                            it.track.remote == remote &&
                                                it.track.source == src &&
                                                it.track.liked
                                        }
                                    }
                                    ?: false,
                        ),
                        null,
                        null,
                        null,
                        null,
                        null,
                        null,
                        null,
                        0,
                        0,
                        null,
                        0,
                    )
                } else null
        }
    val original = originalSong?.track
    val corrected by produceState<Track?>(null, original, originalSong?.path) {
        value = null
        if (original != null && (original.title.damagedText() || original.artist.damagedText() ||
                original.album.damagedText())) {
            value = vm.repo.restoreLabels(original, originalSong.path)
        }
    }
    val song = originalSong?.let { row ->
        val fix = corrected?.takeIf { it.id == row.track.id }
        if (fix == null) row else row.copy(track = row.track.repairLabels(fix.title, fix.artist, fix.album))
    }
    val t = song?.track
    val selected by vm.selected.collectAsStateWithLifecycle()
    val widgetMenu by vm.widgetMenu.collectAsStateWithLifecycle()
    val radioTab by vm.radioTab.collectAsStateWithLifecycle()
    LaunchedEffect(radioTab) {
        if (radioTab) {
            page = 3
            podcasts = false
            station = currentStation ?: station
            vm.radioTab.value = false
        }
    }
    LaunchedEffect(widgetMenu, song) {
        if (widgetMenu && song != null) {
            vm.selected.value = song
            vm.widgetMenu.value = false
        }
    }
    selected?.let { target -> TrackActions(vm, target, all) { vm.selected.value = null } }
    DisposableEffect(p) {
        fun update() {
            id = p?.currentMediaItem?.mediaId.orEmpty()
            playing = p?.isPlaying == true
        }
        val listener =
            object : androidx.media3.common.Player.Listener {
                override fun onMediaItemTransition(
                    item: androidx.media3.common.MediaItem?,
                    reason: Int,
                ) {
                    id = item?.mediaId.orEmpty()
                }

                override fun onEvents(
                    player: androidx.media3.common.Player,
                    events: androidx.media3.common.Player.Events,
                ) {
                    update()
                    if (
                        events.containsAny(
                            Player.EVENT_POSITION_DISCONTINUITY,
                            Player.EVENT_TIMELINE_CHANGED,
                            Player.EVENT_PLAYBACK_STATE_CHANGED,
                            Player.EVENT_MEDIA_ITEM_TRANSITION,
                        )
                    )
                        tick++
                }
            }
        p?.addListener(listener)
        update()
        onDispose { p?.removeListener(listener) }
    }
    LaunchedEffect(p, modal, saving) {
        while (p != null && modal == "player") {
            delay(if (saving) 1000 else 150)
            tick++
        }
    }
    LaunchedEffect(notice, error, busy) {
        if (!busy) {
            delay(4500)
            vm.notice.value = ""
            Audio.error.value = ""
        }
    }
    val authenticated by vm.authenticated.collectAsStateWithLifecycle()
    val skip = settings[booleanPreferencesKey("onboardSkip")] == true
    val loginPromptRequired by vm.loginPromptRequired.collectAsStateWithLifecycle()
    val telegramState by vm.telegram.state.collectAsStateWithLifecycle()
    val connectedServices by vm.services.collectAsStateWithLifecycle()
    val onboard =
        !authenticated &&
            connectedServices.isEmpty() &&
            telegramState.name == null &&
            (!skip || loginPromptRequired)
    BackHandler(modal != "" || page != 0) { if (modal != "") modal = "" else page = 0 }
    fun like() {
        if (id.isLiveRadio()) {
            live?.let {
                vm.radioLike(it) { vm.notice.value = "Выберите версию трека во вкладке Радио" }
            }
            return
        }
        if (id.startsWith("device-")) {
            song?.path?.let { vm.load(listOf(it.toUri()), false, "♥") }
            return
        }
        if (id.startsWith("stream-")) {
            vm.notice.value = "Сохраните файл в медиатеку, чтобы поставить лайк"
            return
        }
        if (parseTrackKey(id) != null) {
            // Лайк стримовому треку волны: добавляется в медиатеку и синхронизируется, затем
            // трек попадёт в автозагрузку.
            val meta = p?.currentMediaItem?.mediaMetadata
            vm.collectRemote(
                io.exempale.provider.Remote(
                    parseTrackKey(id)!!.second,
                    meta?.title?.toString().orEmpty(),
                    meta?.artist?.toString().orEmpty(),
                    meta?.albumTitle?.toString().orEmpty(),
                    meta?.artworkUri?.toString(),
                    p?.displayDuration() ?: 0L,
                    null,
                    null,
                    null,
                    emptyList(),
                    parseTrackKey(id)!!.first,
                )
            )
            return
        }
        if (t != null)
            vm.task {
                vm.repo.like(t)
                schedule(vm.c)
            }
    }
    fun toggle() {
        vm.toggle()
    }
    val viewed by vm.artistView.collectAsStateWithLifecycle()
    val ownWave =
        Audio.engine?.let { it.wave && it.mix == 0 && it.activeProfile == profile } == true
    fun action(key: String) {
        when (key) {
            "sync" -> page = 4
            "search" -> page = 1
            "open" -> if (t == null) page = 2 else modal = "player"
            "like" -> like()
            "play" -> toggle()
            "wave" ->
                when {
                    ownWave && t != null && p?.playbackState != Player.STATE_ENDED -> vm.toggle()
                    else -> vm.wave(0)
                }
            "prev" -> p?.seekToPrevious()
            "next" -> p?.seekToNext()
            "mix0" -> modal = "wave"
            "mix1" -> vm.yandexWave()
            else -> {
                val mix = key.removePrefix("mix").toInt()
                val chosen = profiles.values.elementAtOrNull(mix - 6) ?: profile
                if (mix >= 6) vm.tune(chosen, "")
                vm.wave(mix, chosen)
            }
        }
    }
    ThemeSync(vm, t?.art)
    UpdatePrompt(vm)
    TelegramForeground(vm)
    Surface(color = AppBlack, modifier = Modifier.fillMaxSize()) {
        Column(Modifier.safeDrawingPadding().imePadding()) {
            if (notice != "" || error != "")
                Text(
                    error.ifEmpty { notice },
                    Modifier.fillMaxWidth().background(Panel).padding(10.dp),
                    fontSize = 13.sp,
                )
            Box(Modifier.weight(1f)) {
                // Плавные переходы экранов: плеер выезжает снизу, остальное сменяется фейдом.
                AnimatedContent(
                    targetState = Triple(modal, page, onboard),
                    transitionSpec = {
                        if (targetState.first == "player")
                            (slideInVertically { it / 4 } + fadeIn()).togetherWith(
                                slideOutVertically { it / 4 } + fadeOut()
                            )
                        else (fadeIn() + scaleIn(initialScale = .97f)).togetherWith(fadeOut())
                    },
                    label = "content",
                ) { (m, pg, ob) ->
                    when {
                        ob ->
                            Onboard(
                                vm,
                                skip = { vm.dismissLogin() },
                                profile = {
                                    page = 4
                                    vm.dismissLogin()
                                },
                            )
                        m == "stats" -> Statistics(vm, all) { modal = "" }
                        m == "wave" ->
                            Tune(profile, profiles, { modal = "" }) { v, n ->
                                vm.tune(v, n)
                                modal = ""
                                page = 0
                                vm.wave(0, v)
                            }
                        m == "player" ->
                            if (p != null)
                                PlayerScreen(
                                    vm,
                                    p!!,
                                    song,
                                    tick,
                                    if (saving) null else level,
                                    ::like,
                                    ::toggle,
                                    { vm.selected.value = song },
                                ) {
                                    modal = ""
                                }
                        else ->
                            when (pg) {
                                0 ->
                                    Home(
                                        playing && ownWave,
                                        !saving &&
                                            settings[booleanPreferencesKey("visual")] != false,
                                        if (playing) level else 0f,
                                        online,
                                        status,
                                        profiles.keys.toList(),
                                        id.hashCode(),
                                        ::action,
                                    )
                                1,
                                2 -> LibraryScreen(vm, all, pg == 1) { page = 1 }
                                3 ->
                                    key(station) {
                                        RadioScreen(vm, p, id, playing, podcasts, air, station) { choice ->
                                            podcasts = choice == null
                                            if (choice != null) station = choice
                                        }
                                    }
                                4 -> Settings(vm, status, all) { modal = "stats" }
                            }
                    }
                }
                viewed?.let { artist -> key(artist) { ArtistOverlay(vm, artist, catalog) } }
            }
            if (showPlaybackBar(modal, viewed != null, onboard)) {
                if (t != null)
                    Mini(
                        t,
                        p,
                        playing,
                        {
                            vm.artistView.value = null
                            modal = "player"
                        },
                        ::toggle,
                        ::like,
                    ) {
                        vm.selected.value = song
                    }
                Tabs(page) {
                    vm.artistView.value = null
                    modal = ""
                    page = it
                }
            }
        }
    }
}

@Composable
fun PlayerScreen(
    vm: Model,
    p: MediaController,
    s: Song?,
    tick: Int,
    level: Float?,
    like: () -> Unit,
    toggle: () -> Unit,
    more: () -> Unit,
    close: () -> Unit,
) {
    val timing = remember(p, tick, s?.track?.id, s?.track?.ms) { p.displayTime(s?.track?.ms ?: 0L) }
    val pos = timing.position
    val duration = timing.duration
    var drag by remember(s?.track?.id) { mutableStateOf<Float?>(null) }
    var sheet by remember { mutableIntStateOf(-1) }
    val labels = listOf("Текст", "Эквалайзер", "Таймер сна", "Очередь")
    val config by vm.config.collectAsStateWithLifecycle()

    // Свайп вниз сворачивает плеер, картинка следует за пальцем и пружинно возвращается.
    val down = remember { Animatable(0f) }
    val gestures = rememberCoroutineScope()
    Box(
        Modifier.fillMaxSize()
            .graphicsLayer { translationY = down.value }
            .pointerInput(Unit) {
                val limit = 130.dp.toPx()
                val back = spring<Float>(stiffness = Spring.StiffnessMediumLow)
                detectVerticalDragGestures(
                    onVerticalDrag = { change, amount ->
                        change.consume()
                        gestures.launch { down.snapTo((down.value + amount).coerceAtLeast(0f)) }
                    },
                    onDragEnd = {
                        if (down.value > limit) close()
                        else gestures.launch { down.animateTo(0f, back) }
                    },
                    onDragCancel = { gestures.launch { down.animateTo(0f, back) } },
                )
            }
    ) {
        if (level != null && !oledState.value && config[booleanPreferencesKey("coverMotion")] != false)
            CoverMotion(s?.track?.art, p.isPlaying)
        Column(
            Modifier.fillMaxSize().padding(horizontal = 24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Spacer(Modifier.height(6.dp))
            Box(Modifier.size(42.dp, 4.dp).background(Color.DarkGray, CircleShape))
            Row(
                Modifier.fillMaxWidth().height(62.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Btn(Icons.Outlined.KeyboardArrowDown, "Свернуть", action = close)
                if (Audio.engine?.wave == true && Audio.engine?.mix == YANDEX_WAVE)
                    Text("Я. Волна", fontSize = 20.sp, fontWeight = FontWeight.Bold)
                else if (Audio.engine?.wave == true) WaveTitle(20.dp)
                else
                    Text(
                        if (s?.track?.id.isLiveRadio()) s?.track?.id.broadcast()?.title.orEmpty()
                        else if (s?.track?.id?.startsWith("stream-medved-track-") == true)
                            "MEDVED RADIO · Демо"
                        else if (s?.track?.id?.startsWith("stream-podcast-") == true) "Подкасты"
                        else if (s?.track?.id?.startsWith("stream-") == true) "Аудиопоток"
                        else if (p.currentMediaItem?.isAutomatic() == true) "Подбор XMP"
                        else "Медиатека",
                        fontSize = 16.sp,
                        fontWeight = FontWeight.Medium,
                    )
                Btn(Icons.Outlined.MoreVert, "Действия", action = more)
            }
            Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                // Свайп влево/вправо по обложке — следующий/предыдущий трек.
                val side = remember(s?.track?.id) { Animatable(0f) }
                Box(
                    Modifier.fillMaxWidth(.86f)
                        .aspectRatio(1f)
                        .graphicsLayer { translationX = side.value }
                        .pointerInput(s?.track?.id) {
                            val limit = 90.dp.toPx()
                            val back = spring<Float>(stiffness = Spring.StiffnessMediumLow)
                            detectHorizontalDragGestures(
                                onHorizontalDrag = { change, amount ->
                                    change.consume()
                                    gestures.launch { side.snapTo(side.value + amount) }
                                },
                                onDragEnd = {
                                    if (side.value < -limit) p.stepTrack(true)
                                    else if (side.value > limit) p.stepTrack(false)
                                    gestures.launch { side.animateTo(0f, back) }
                                },
                                onDragCancel = { gestures.launch { side.animateTo(0f, back) } },
                            )
                        }
                ) {
                    TrackTransition(s?.track, Modifier.fillMaxSize()) { track ->
                        Art(track, Modifier.fillMaxSize().clip(RoundedCornerShape(25.dp)))
                    }
                }
            }
            Row(
                Modifier.fillMaxWidth().padding(top = 14.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                TrackTransition(s?.track, Modifier.weight(1f)) { track ->
                    Column(Modifier.fillMaxWidth()) {
                        Text(
                            track?.title.orEmpty(),
                            fontFamily = labelFont,
                            fontSize = 22.sp,
                            fontWeight = FontWeight.Bold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        ArtistLinks(vm, track, p, 16)
                    }
                }
                val replacement = p.currentMediaItem?.replacementId()
                if (replacement != null) ServiceBadge(parseTrackKey(replacement)?.first)
                else s?.track?.let { TrackBadge(it) }
                if (s?.track?.id?.startsWith("stream-podcast-") != true)
                    HeartButton(s?.track?.liked == true, like)
            }
            Spacer(Modifier.height(6.dp))
            p.currentMediaItem?.replacementId()?.let { replacement ->
                val source = parseTrackKey(replacement)?.first?.let(::serviceLabel) ?: "На устройстве"
                Text("Источник · $source", color = Ink, fontSize = 12.sp)
            }
            if (s?.track?.id.isLiveRadio()) Text("●  ПРЯМОЙ ЭФИР", color = Red)
            else {
                PlaybackScrubber(p, timing, drag, { drag = it })
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Text(
                        clock(drag?.let { (duration * it).toLong() } ?: pos),
                        color = Ink,
                        fontSize = 13.sp,
                    )
                    Text(
                        if (duration > 0) clock(duration) else "—:—",
                        color = Ink,
                        fontSize = 13.sp,
                    )
                }
            }
            Row(
                Modifier.fillMaxWidth().padding(vertical = 9.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Btn(
                    Icons.Outlined.Shuffle,
                    "Перемешать",
                    if (p.shuffleModeEnabled) Ruby else Color.LightGray,
                ) {
                    p.shuffleModeEnabled = !p.shuffleModeEnabled
                }
                Btn(Icons.Outlined.SkipPrevious, "Назад") { p.stepTrack(false) }
                RoundPlay(p.isPlaying, 60, toggle)
                Btn(Icons.Outlined.SkipNext, "Дальше") { p.stepTrack(true) }
                Btn(
                    if (p.repeatMode == 1) Icons.Outlined.RepeatOne else Icons.Outlined.Repeat,
                    "Повтор",
                    if (p.repeatMode == 0) Color.LightGray else Ruby,
                ) {
                    p.repeatMode = (p.repeatMode + 1) % 3
                }
            }
            if (level != null) {
                val bars =
                    remember(s?.track?.id) {
                        mutableStateListOf<Float>().apply { repeat(45) { add(0f) } }
                    }
                LaunchedEffect(tick) {
                    if (p.isPlaying) {
                        bars.removeAt(0)
                        bars.add(level)
                    }
                }
                Canvas(Modifier.fillMaxWidth(.87f).height(68.dp)) {
                    bars.forEachIndexed { i, v ->
                        val x = i * size.width / 44
                        val y = size.height / 2
                        val h = 1.dp.toPx() + v * size.height * .32f
                        drawLine(
                            if (i >= 23) Ruby else Color.LightGray,
                            Offset(x, y - h),
                            Offset(x, y + h),
                            1.dp.toPx(),
                        )
                    }
                }
            } else Spacer(Modifier.height(68.dp))
            Row(
                Modifier.fillMaxWidth().padding(bottom = 34.dp, top = 10.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                labels.forEachIndexed { i, n ->
                    Column(
                        Modifier.weight(1f)
                            .height(65.dp)
                            .clip(RoundedCornerShape(16.dp))
                            .background(Color(0xff101010))
                            .clickable { sheet = i },
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.Center,
                    ) {
                        Icon(
                            listOf(
                                Icons.Outlined.Lyrics,
                                Icons.Outlined.GraphicEq,
                                Icons.Outlined.AccessTime,
                                Icons.AutoMirrored.Outlined.List,
                            )[i],
                            null,
                        )
                        Text(n, fontSize = 12.sp, maxLines = 1)
                    }
                }
            }
        }
    }
    if (sheet >= 0) PlayerTools(vm, sheet, labels[sheet], s?.track, p, pos) { sheet = -1 }
}

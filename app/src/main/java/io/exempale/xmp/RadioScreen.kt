package io.exempale.xmp

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.shape.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.*
import androidx.lifecycle.*
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.media3.common.Player
import coil.compose.AsyncImage
import io.exempale.provider.Remote
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlinx.coroutines.*

private val radioClock = DateTimeFormatter.ofPattern("HH:mm").withZone(ZoneId.systemDefault())

internal data class AirState(val song: AirSong? = null, val failed: Boolean = false)

@Composable
internal fun radioNow(enabled: Boolean): AirState {
    val owner = LocalLifecycleOwner.current
    var state by remember(enabled) { mutableStateOf(AirState()) }
    LaunchedEffect(enabled, owner) {
        if (enabled)
            owner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
                while (isActive) {
                    state =
                        try {
                            AirState(medved("now-playing?channel=medved").airSong())
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            AirState(failed = true)
                        }
                    delay(20000)
                }
            }
    }
    return state
}

@Composable
internal fun RadioScreen(
    vm: Model,
    player: Player?,
    id: String,
    playing: Boolean,
    podcasts: Boolean,
    air: AirState,
    select: (Boolean) -> Unit,
) {
    val now = air.song
    var history by remember { mutableStateOf<List<AirSong>?>(null) }
    var shows by remember { mutableStateOf<List<Episode>?>(null) }
    var error by remember(podcasts) { mutableStateOf(false) }
    var retry by remember { mutableIntStateOf(0) }
    var lookup by remember { mutableStateOf<AirSong?>(null) }
    var choices by remember { mutableStateOf<List<Remote>?>(null) }
    val library by vm.songs.collectAsState()
    var savingChoice by remember { mutableStateOf(false) }
    val owner = LocalLifecycleOwner.current
    LaunchedEffect(owner, podcasts, retry, now.takeUnless { podcasts }) {
        owner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            do {
                try {
                    if (podcasts) shows = medved("podcasts").shows()
                    else {

                        history = medved("history?channel=medved&limit=51").airHistory(now)
                    }
                    error = false
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    error = true
                }
                if (!podcasts) delay(if (error) 20000 else 120000)
            } while (!podcasts)
        }
    }
    LaunchedEffect(lookup) {
        val song = lookup ?: return@LaunchedEffect
        try {
            vm.radioHistory(song) { savingChoice = false; choices = it }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            vm.notice.value = "Проверьте интернет и вход в Яндекс Музыку"
        } finally {
            if (lookup == song) lookup = null
        }
    }
    choices?.let { rows ->
        AlertDialog(
            onDismissRequest = { choices = null },
            containerColor = Panel,
            title = { Text("Яндекс Музыка") },
            text = {
                if (rows.isEmpty()) Text("Совпадений нет")
                else
                    LazyColumn {
                        items(rows) { r ->
                            RadioRow(r.title, r.artist, r.cover, false, false) {
                                choices = null
                                if (savingChoice) vm.radioSave(r) else vm.radioChoice(r)
                            }
                        }
                    }
            },
            confirmButton = {
                TextButton(onClick = { choices = null }) { Text("Закрыть", color = Red) }
            },
        )
    }
    val active = shows?.find { it.id == id }
    key(podcasts) {
        LazyColumn(
            Modifier.fillMaxSize().padding(horizontal = 16.dp),
            contentPadding = PaddingValues(bottom = 14.dp),
        ) {
            item {
                Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                    Image(
                        painterResource(R.drawable.medved),
                        "XMP × MEDVED RADIO",
                        Modifier.widthIn(max = 430.dp)
                            .fillMaxWidth()
                            .aspectRatio(1.86f)
                            .clip(RoundedCornerShape(22.dp)),
                        contentScale = ContentScale.Crop,
                    )
                }
                Row(Modifier.fillMaxWidth().background(Panel, CircleShape).padding(4.dp)) {
                    listOf("Эфир", "Подкасты").forEachIndexed { i, label ->
                        val selected = podcasts == (i == 1)
                        Box(
                            Modifier.weight(1f)
                                .clip(CircleShape)
                                .background(if (selected) Red else Color.Transparent)
                                .clickable {
                                    lookup = null
                                    select(i == 1)
                                }
                                .height(42.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                label,
                                fontWeight = FontWeight.Bold,
                                color = if (selected) Color.White else Ink,
                            )
                        }
                    }
                }
                Spacer(Modifier.height(14.dp))
            }
            if (!podcasts) {
                item {
                    Column(
                        Modifier.fillMaxWidth()
                            .background(Panel, RoundedCornerShape(22.dp))
                            .padding(14.dp)
                    ) {
                        Text(
                            "●   ПРЯМОЙ ЭФИР",
                            color = Red,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Bold,
                            letterSpacing = 2.sp,
                        )
                        RadioRow(
                            now?.title ?: "MEDVED RADIO",
                            now?.artist ?: "Слушать онлайн",
                            now?.art,
                            id == LIVE_ID && playing,
                            false,
                            favorite = now?.let { song -> { vm.radioLike(song) { savingChoice = true; choices = it } } },
                            liked = now?.let { vm.radioLiked(it, library) } == true,
                        ) {
                            lookup = null
                            if (id == LIVE_ID && playing) vm.toggle() else vm.radioPlay(null)
                        }
                    }
                    if (air.failed)
                        Text("Название трека временно недоступно", color = Ink, fontSize = 12.sp)
                    RadioHeading("Звучало в эфире")
                    Text(
                        "Время на устройстве · Треки из медиатеки и Яндекс Музыки",
                        fontSize = 12.sp,
                        color = Ink,
                    )
                }
            } else if (active != null && player != null) {
                item { EpisodeControls(active, player, playing) { vm.toggle() } }
            }
            if (error)
                item {
                    Text(
                        "Не удалось обновить · Повторить",
                        Modifier.clickable { retry++ }.padding(vertical = 16.dp),
                        color = Red,
                    )
                }
            val data = if (podcasts) shows else history
            if (data == null && !error)
                item {
                    LinearProgressIndicator(
                        Modifier.fillMaxWidth().padding(vertical = 16.dp),
                        color = Red,
                    )
                }
            if (data?.isEmpty() == true)
                item { Text("Пока нет записей", Modifier.padding(vertical = 16.dp), color = Ink) }
            if (!podcasts) {
                items(history.orEmpty()) { song ->
                    RadioRow(
                        song.title,
                        listOfNotNull(song.at?.let { radioClock.format(it) }, song.artist)
                            .joinToString("  ·  "),
                        song.art,
                        false,
                        lookup == song,
                        favorite = { vm.radioLike(song) { savingChoice = true; choices = it } },
                        liked = vm.radioLiked(song, library),
                    ) {
                        lookup = song
                    }
                }
            } else {
                shows
                    .orEmpty()
                    .groupBy { it.show }
                    .forEach { (show, episodes) ->
                        item { RadioHeading(show) }
                        items(episodes, key = { it.id }) { ep ->
                            Column {
                                RadioRow(
                                    ep.name,
                                    ep.date + "  ·  " + ep.length,
                                    ep.art,
                                    id == ep.id && playing,
                                    false,
                                ) {
                                    if (id == ep.id) vm.toggle() else vm.radioPlay(ep)
                                }
                                if (ep.description.isNotBlank()) {
                                    var open by remember { mutableStateOf(false) }
                                    Text(
                                        if (open) "Свернуть  ↑" else "Описание выпуска  ↓",
                                        Modifier.clickable { open = !open }
                                            .padding(start = 64.dp, bottom = 12.dp, top = 4.dp),
                                        fontSize = 13.sp,
                                        color = Ink,
                                    )
                                    if (open)
                                        Text(
                                            ep.description,
                                            Modifier.padding(10.dp),
                                            fontSize = 14.sp,
                                        )
                                }
                            }
                        }
                    }
            }
        }
    }
}

@Composable
private fun RadioHeading(label: String) {
    Text(
        label,
        Modifier.padding(top = 16.dp, bottom = 6.dp),
        fontSize = 21.sp,
        fontWeight = FontWeight.Bold,
    )
}

@Composable
private fun RadioRow(
    title: String,
    subtitle: String,
    art: String?,
    pause: Boolean,
    busy: Boolean,
    favorite: (() -> Unit)? = null,
    liked: Boolean = false,
    action: () -> Unit,
) {
    Row(
        Modifier.fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .clickable(onClick = action)
            .padding(vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            Modifier.size(52.dp).clip(RoundedCornerShape(13.dp)).background(Color(0xff242424)),
            contentAlignment = Alignment.Center,
        ) {
            Icon(Icons.Outlined.Radio, null, tint = Ink)
            if (art != null)
                AsyncImage(art, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
        }
        Column(Modifier.weight(1f).padding(horizontal = 12.dp)) {
            Text(
                title,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                fontWeight = FontWeight.SemiBold,
                fontSize = 16.sp,
            )
            Text(
                subtitle,
                color = Ink,
                fontSize = 13.sp,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
        if (favorite != null) HeartButton(liked, favorite)
        Box(
            Modifier.size(40.dp).background(Red.copy(alpha = .14f), CircleShape),
            contentAlignment = Alignment.Center,
        ) {
            if (busy)
                CircularProgressIndicator(Modifier.size(20.dp), color = Red, strokeWidth = 2.dp)
            else
                Icon(
                    if (pause) Icons.Outlined.Pause else Icons.Outlined.PlayArrow,
                    if (pause) "Пауза" else "Слушать",
                    tint = Red,
                )
        }
    }
}

@Composable
private fun EpisodeControls(ep: Episode, p: Player, playing: Boolean, toggle: () -> Unit) {
    var time by remember(ep.id) { mutableStateOf(p.displayTime(ep.ms)) }
    var drag by remember(ep.id) { mutableStateOf<Float?>(null) }
    LaunchedEffect(ep.id, p) {
        while (isActive && p.currentMediaItem?.mediaId == ep.id) {
            time = p.displayTime(ep.ms)
            delay(250)
        }
    }
    Column(Modifier.fillMaxWidth().background(Panel, RoundedCornerShape(20.dp)).padding(14.dp)) {
        Text(ep.name, fontWeight = FontWeight.Bold)
        PlaybackScrubber(p, time, drag) { drag = it }
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                clock(drag?.let { (it * time.duration).toLong() } ?: time.position),
                color = Ink,
                fontSize = 12.sp,
            )
            fun skip(ms: Long) {
                if (p.currentMediaItem?.mediaId == ep.id && time.duration > 0)
                    p.seekTo((p.currentPosition + ms).coerceIn(0L, time.duration - 1))
            }
            TextButton(onClick = { skip(-15000) }) { Text("−15", color = Color.White) }
            IconButton(onClick = toggle, modifier = Modifier.background(Red, CircleShape)) {
                Icon(
                    if (playing) Icons.Outlined.Pause else Icons.Outlined.PlayArrow,
                    "Пуск / пауза",
                )
            }
            TextButton(onClick = { skip(15000) }) { Text("+15", color = Color.White) }
            Text(
                if (time.duration > 0) clock(time.duration) else "—",
                color = Ink,
                fontSize = 12.sp,
            )
        }
    }
}

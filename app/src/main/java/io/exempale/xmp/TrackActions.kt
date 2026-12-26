package io.exempale.xmp

import androidx.core.net.toUri

import androidx.compose.material.icons.automirrored.outlined.PlaylistAdd

import androidx.compose.material.icons.automirrored.outlined.QueueMusic

import android.content.Intent
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.*
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.room.withTransaction

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TrackActions(vm: Model, original: Song, all: List<Song>, close: () -> Unit) {
    val context = LocalContext.current
    val current =
        all.find {
            it.track.id == original.track.id ||
                (original.track.remote != null && it.track.source == original.track.source && it.track.remote == original.track.remote)
        }
    val song = current ?: original
    val t = song.track
    val transfers by vm.dao.transfers().collectAsStateWithLifecycle(emptyList())
    val job = transfers.find { it.id == trackKey(t.source, t.remote) }
    val lists by vm.lists.collectAsStateWithLifecycle()
    var dialog by remember { mutableStateOf("") }
    var name by remember { mutableStateOf("") }
    val device = t.id.startsWith("device-")
    val local = song.path != null
    fun saved(action: suspend (Track) -> Unit) {
        vm.task {
            val track = vm.dao.find(t.id) ?: t.remote?.let { vm.repo.merge(t.asRemote(), t.liked) }
            if (track != null) action(track) else vm.notice.value = "Сначала импортируйте трек"
        }
    }
    if (dialog == "edit") {
        TrackEditor(vm, all, song, close)
        return
    }
    ModalBottomSheet(
        onDismissRequest = close,
        containerColor = Color(0xff141414),
        sheetState = rememberBottomSheetState(SheetValue.Hidden, setOf(SheetValue.Hidden, SheetValue.Expanded)),
    ) {
        Column(
            Modifier.fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 17.dp)
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box {
                    Art(t, Modifier.size(76.dp).clip(RoundedCornerShape(15.dp)))
                    if (!t.id.startsWith("stream-")) {
                        Box(Modifier.align(Alignment.BottomEnd).background(Panel, RoundedCornerShape(10.dp)).padding(3.dp)) {
                            TrackBadge(t)
                        }
                    }
                }
                Column(Modifier.padding(start = 16.dp)) {
                    Text(t.title, fontSize = 18.sp, fontWeight = FontWeight.Bold, maxLines = 2)
                    Text(
                        t.artist + " · " + clock(t.ms),
                        color = Ink,
                        fontSize = 14.sp,
                        maxLines = 2,
                    )
                }
            }
            Row(
                Modifier.fillMaxWidth().padding(vertical = 18.dp),
                horizontalArrangement = Arrangement.spacedBy(7.dp),
            ) {
                @Composable
                fun Tile(
                    icon: ImageVector,
                    label: String,
                    color: Color = Color.White,
                    action: () -> Unit,
                ) {
                    Column(
                        Modifier.weight(1f)
                            .clip(RoundedCornerShape(18.dp))
                            .background(Color(0xff232323))
                            .clickable(onClick = action)
                            .height(82.dp),
                        verticalArrangement = Arrangement.Center,
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        Icon(icon, null, tint = color)
                        Spacer(Modifier.height(6.dp))
                        Text(label, fontSize = 10.sp, color = color, maxLines = 1)
                    }
                }
                Tile(
                    if (t.liked) Icons.Outlined.Favorite else Icons.Outlined.FavoriteBorder,
                    if (t.liked) "В избранном" else "Нравится",
                    if (t.liked) Red else Color.White,
                ) {
                    vm.toggleSong(song)
                }
                Tile(Icons.AutoMirrored.Outlined.PlaylistAdd, "В плейлист") { dialog = "playlist" }
                Tile(Icons.AutoMirrored.Outlined.QueueMusic, "В очередь") {
                    vm.task {
                        val item =
                            if (local) song.item()
                            else t.remote?.let { vm.repo.resolveRecording(t.asRemote(), vm.indexed.value) }
                        if (item == null) vm.notice.value = "Трек недоступен"
                        else
                            vm.ready { player ->
                                if (player.mediaItemCount == 0) vm.playMedia(listOf(item))
                                else player.enqueueManual(item)
                                vm.notice.value = "Добавлено в очередь"
                            }
                    }
                    close()
                }
                Tile(Icons.Outlined.Share, "Поделиться") {
                    val link =
                        when (t.source) {
                            "ya" -> t.remote?.let { "\nhttps://music.yandex.ru/track/$it" }
                            "sp" -> t.remote?.let { "\nhttps://open.spotify.com/track/$it" }
                            "yt" -> t.remote?.let { "\nhttps://music.youtube.com/watch?v=$it" }
                            else -> null
                        }
                    val text = t.artist + " — " + t.title + (link ?: "")
                    context.startActivity(
                        Intent.createChooser(
                            Intent(Intent.ACTION_SEND)
                                .setType("text/plain")
                                .putExtra(Intent.EXTRA_TEXT, text),
                            "Поделиться",
                        )
                    )
                }
            }
            HorizontalDivider(color = Line)
            @Composable
            fun Action(
                icon: ImageVector,
                label: String,
                color: Color = Color.White,
                action: () -> Unit,
            ) {
                Row(
                    Modifier.fillMaxWidth().heightIn(min = 47.dp).clickable(onClick = action),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(icon, null, Modifier.size(21.dp), color)
                    Text(
                        label,
                        Modifier.weight(1f).padding(start = 18.dp),
                        color = color,
                        fontSize = 15.sp,
                    )
                    if (label == "Характеристики трека")
                        Icon(Icons.Outlined.ChevronRight, null, tint = Ink)
                }
            }
            Action(Icons.Outlined.GraphicEq, "Волна по треку") {
                vm.seededWave(listOf(song),t.title)
                close()
            }
            Action(Icons.Outlined.Tune, "Характеристики трека") { dialog = "features" }
            if (device)
                Action(Icons.Outlined.Add, "Импортировать") {
                    val path = song.path
                    if (path.isNullOrBlank()) vm.notice.value = "Файл трека недоступен"
                    else vm.load(listOf(path.toUri()), false, "")
                    close()
                }
            else {
                Action(Icons.Outlined.Edit, "Редактировать информацию") {
                    saved {
                        vm.selected.value = song.copy(track = it)
                        dialog = "edit"
                    }
                }

                Action(
                    Icons.Outlined.Block,
                    if (t.banned) "Вернуть в волну" else "Исключить из волны",
                ) {
                    saved { vm.dao.put(it.copy(banned = !it.banned)) }
                    close()
                }
            }
            if (t.remote != null)
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Outlined.Download, null)
                    val active = job?.active == true
                    Column(Modifier.weight(1f).padding(start = 15.dp)) {
                        Text(if (t.source == "sp") "Скачать в кэш Spotify" else "Скачать на устройство", fontSize = 15.sp)
                        if (t.source == "sp") Text("Для запуска требуется авторизация", color = Ink, fontSize = 12.sp)
                        if (!local && job != null) Text(job.state, color = Ink, fontSize = 12.sp)
                    }
                    Switch(
                        local || active || job?.state == SPOTIFY_CACHED,
                        { on ->
                            if (on) saved { enqueuePriority(vm.repo, it, true) }
                            else if (local) dialog = "copy"
                            else if (job?.state == SPOTIFY_CACHED) vm.transferAction(job, "remove")
                            else if (job != null) vm.transferAction(job, "pause")
                        },
                        enabled = song.path?.startsWith("content:") != true,
                        colors =
                            SwitchDefaults.colors(
                                checkedTrackColor = Ruby,
                                checkedThumbColor = Color.White,
                            ),
                    )
                }
            Action(Icons.Outlined.Info, "О треке") { dialog = "info" }
            if (current != null)
                Action(Icons.Outlined.DeleteOutline, "Удалить из медиатеки", Red) {
                    dialog = "remove"
                }
            Button(
                close,
                Modifier.fillMaxWidth().padding(vertical = 16.dp).height(51.dp),
                colors =
                    ButtonDefaults.buttonColors(
                        containerColor = Color(0xff292929),
                        contentColor = Color.White,
                    ),
            ) {
                Text("Отмена")
            }
        }
    }
    if (dialog.isNotEmpty())
        AlertDialog(
            onDismissRequest = { dialog = "" },
            title = {
                Text(
                    when (dialog) {
                        "playlist" -> "В плейлист"
                        "remove" -> "Удалить из медиатеки?"
                        "copy" -> "Удалить скачанную копию?"
                        "features" -> "Характеристики трека"
                        else -> t.title
                    }
                )
            },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    when (dialog) {
                        "playlist" -> {
                            OutlinedTextField(
                                name,
                                { name = it },
                                label = { Text("Название плейлиста") },
                            )
                            lists.forEach { list ->
                                TextButton({ name = list.name }) { Text(list.name) }
                            }
                        }
                        "features" -> FeaturePanel(vm,song)
                        "remove" ->
                            Text(
                                "Будут удалены запись и локальная копия. Лайк в Яндекс Музыке будет снят."
                            )
                        "copy" -> Text(t.artist + " — " + t.title)
                        else ->
                            Text(
                                listOfNotNull(
                                        t.artist,
                                        t.album,
                                        t.genre,
                                        t.year?.toString(),
                                        clock(t.ms),
                                        song.bytes?.let { (it / 1024).toString() + " КБ" },
                                    )
                                    .filter { it.isNotBlank() }
                                    .joinToString("\n")
                            )
                    }
                }
            },
            confirmButton = {
                TextButton(
                    {
                        when (dialog) {
                            "playlist" -> {
                                saved { vm.repo.add(name.trim(), it.id) }
                                close()
                            }
                            "copy" -> {
                                vm.task {
                                    if (job != null) vm.transferAction(job, "pause").join()
                                    vm.delete(song).join()
                                }
                                close()
                            }
                            "remove" -> {
                                vm.removeFromLibrary(song)
                                close()
                            }
                            else -> dialog = ""
                        }
                    },
                    enabled = dialog != "playlist" || name.isNotBlank(),
                ) {
                    Text(
                        when (dialog) {
                            "playlist" -> "Добавить"
                            "remove",
                            "copy" -> "Удалить"
                            else -> "ОК"
                        }
                    )
                }
            },
            dismissButton = { TextButton({ dialog = "" }) { Text("Назад") } },
        )
}

fun Model.removeFromLibrary(song: Song) = task {
    val t = song.track
    t.remote?.let { remote ->
        trackKey(t.source, remote)?.let { key ->
            dao.transfer(key)?.let { transferAction(it, "remove").join() }
        }
    }
    delete(song).join()
    if (t.remote != null && dao.audio(t.id) == null) {
        repo.db.withTransaction {
            if (t.liked) dao.queue(PendingSyncAction(syncKey(t.source, t.remote), false))
            dao.unlink(t.id)
            dao.remove(t.id)
        }
        schedule(c)
    }
}

@Composable
private fun FeaturePanel(vm:Model,song:Song) {
    var retry by remember { mutableIntStateOf(0) }
    var result by remember(song.track.id) { mutableStateOf<TrackAudioFeatures?>(null) }
    var error by remember { mutableStateOf(false) }
    LaunchedEffect(song.track.id,song.path,retry) {
        error=false
        val id=song.track.id
        try {
            result= kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                val cached=vm.dao.features(id)
                if(cached?.revision==3 && retry==0) cached else {
                    val path=song.path ?: song.track.remote?.let { vm.repo.streamUrl(it, song.track.source) } ?: error("No audio")
                    decode(vm.c,id,path).also { vm.dao.feature(it) }
                }
            }
        } catch(e:kotlinx.coroutines.CancellationException) { throw e }
        catch(e:Exception) { error=true }
    }
    val data=result
    if(error) Text("Аудио недоступно или формат не поддерживается")
    else if(data==null) { LinearProgressIndicator(); Text("Анализируем звук…") }
    else Text("Темп · "+(data.bpm?.let { "$it BPM" } ?: "—")+"\nЭнергия · "+(data.energy*100).toInt()+"%\nБас · "+(data.bass*100).toInt()+"%\nТональность · "+(data.tonal ?: "—")+"\nЦентр спектра · "+(data.centroid?.let { "$it Гц" } ?: "—"))
    if(error || data!=null) TextButton({result=null;retry++}){Text("Повторить анализ")}
}

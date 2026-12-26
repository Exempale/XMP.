package io.exempale.xmp

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.shape.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.*
import androidx.compose.ui.text.style.*
import androidx.compose.ui.unit.*
import androidx.media3.session.MediaController
import coil.compose.AsyncImage
import kotlin.math.*

val Line = Color(0xff393939)
val Ruby
    get() = Red

fun Modifier.pane(radius: Int = 18, selected: Boolean = false) =
    clip(RoundedCornerShape(radius.dp))
        .background(Brush.linearGradient(listOf(Panel, AppBlack)))
        .border(
            if (selected) 2.dp else 1.dp,
            if (selected) Ruby else Line,
            RoundedCornerShape(radius.dp),
        )

@Composable
fun Field(active: Boolean, seed: Int, level: Float) {
    var t by remember { mutableFloatStateOf(0f) }
    val phase by
        androidx.compose.animation.core.animateFloatAsState(
            (seed % 101) / 75f,
            androidx.compose.animation.core.tween(1200),
        )
    LaunchedEffect(active) {
        while (true) {
            kotlinx.coroutines.delay(if (active) 40L else 150L)
            t += if (active) .052f else .009f
        }
    }
    Canvas(Modifier.fillMaxSize()) {
        val accent = Red
        val a = t + phase
        val intensity = if (active) level.coerceIn(0f, 1f) else 0f
        for (k in 0..1) for (i in 0..74) {
            val u = i / 74f
            val x = (u - .5f) * 2
            val arc = sqrt(max(0f, 1 - x * x))
            val edge = if (k == 0) .47f - .25f * arc else .54f + .255f * arc
            val angle = u * 8 + a + k * 2
            for (j in -12..12) {
                val w = j / 12f
                val l = angle + w * 1.03f
                val ridge = sin(l * 1.65f + a) * .036f + cos(l * 2.7f - a) * .015f + sin(l) * .042f
                val y =
                    edge +
                        ridge * (1 + intensity * .75f) +
                        (if (k == 0) -1 else 1) * intensity * .046f * arc +
                        w * (.16f + .048f * cos(angle * 1.8f)) +
                        w * w * sin(l * 3.4f) * .037f
                val xx = u + .035f * sin(l * 1.85f) + .013f * w * sin(12 * u + a)
                val f = (1 - abs(w)).pow(1.26f) * (.68f + .28f * cos(l * 2.05f - a))
                val red = xx + .12f * sin(l * 2 + a) + .08f * w > .54f
                drawCircle(
                    (if (red) accent else Color.White).copy(alpha = (.035f + f).coerceAtMost(1f)),
                    (.36f + f * (.83f + intensity * .61f)).dp.toPx(),
                    Offset(xx * size.width, y * size.height),
                )
            }
        }
    }
}

@Composable
fun RoundPlay(playing: Boolean, diameter: Int = 66, action: () -> Unit) {
    IconButton(action, Modifier.size(diameter.dp).background(Color.White.copy(.87f), CircleShape)) {
        Icon(
            if (playing) androidx.compose.material.icons.Icons.Filled.Pause
            else androidx.compose.material.icons.Icons.Filled.PlayArrow,
            "Пуск / пауза",
            Modifier.size((diameter * .58f).dp),
            tint = Color.Black,
        )
    }
}

/** Модель для Coil: https остаётся строкой, локальный путь отдаётся как файл. */
fun coverModel(art: String?): Any? =
    when {
        art == null -> null
        art.startsWith("http") -> art
        else -> java.io.File(art)
    }

@Composable
fun Art(t: Track?, modifier: Modifier) {
    Box(modifier.background(Panel), contentAlignment = Alignment.Center) {
        val model = coverModel(t?.art)
        if (model != null)
            AsyncImage(
                if (model is String) io.exempale.provider.youtubeCoverUrl(model) else model,
                t?.title,
                Modifier.fillMaxSize(),
                contentScale = ContentScale.Crop,
            )
        else
            Canvas(Modifier.fillMaxSize()) {
                drawRect(
                    Brush.linearGradient(
                        listOf(Color(0xff858585), Color(0xff171717), Color(0xff484848))
                    )
                )
                for (i in 0..104) {
                    val u = i / 104f
                    val x = size.width * u
                    val y = size.height * (.43f + sin(u * 7) * .15f + sin(u * 27) * .04f)
                    drawLine(
                        Color.Black.copy(.6f + .35f * sin(u * 35)),
                        Offset(x, y),
                        Offset(x, size.height),
                        size.width / 100,
                    )
                    drawLine(Color.White.copy(.16f), Offset(x, 0f), Offset(x, y), size.width / 400)
                }
            }
    }
}

@Composable
fun Home(
    playing: Boolean,
    enabled: Boolean,
    level: Float,
    online: Boolean,
    status: String,
    profiles: List<String>,
    seed: Int,
    action: (String) -> Unit,
) {
    Column(Modifier.fillMaxSize(), horizontalAlignment = Alignment.CenterHorizontally) {
        Row(
            Modifier.fillMaxWidth().padding(start = 26.dp, end = 12.dp).height(58.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Logo()
            Spacer(Modifier.weight(1f))
            Text(
                if (online) "ONLINE" else "OFFLINE",
                fontSize = 12.sp,
                fontFamily = FontFamily.Monospace,
                color = Color.LightGray,
            )
            Box(
                Modifier.width(24.dp).clickable { action("sync") },
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    Icons.Outlined.Sync,
                    status,
                    Modifier.size(14.dp),
                    tint = if (status == "Готово") Ruby else Ink,
                )
            }
            Btn(Icons.Outlined.Search, "Поиск") { action("search") }
        }
        Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
            if (enabled) Field(playing, seed, level)
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                modifier = Modifier.offset(y = 18.dp),
            ) {
                WaveTitle(36.dp)
                Spacer(Modifier.height(24.dp))
                RoundPlay(playing) { action("wave") }
            }
        }
        Text(
            "Моя волна · рекомендации XMP",
            color = Ink,
            fontSize = 13.sp,
            modifier = Modifier.padding(bottom = 22.dp),
        )
        val state = rememberLazyListState()
        val activePage by
            remember(state) { derivedStateOf { if (state.firstVisibleItemIndex >= 2) 1 else 0 } }
        val names =
            listOf(
                "Настроить\nволну",
                "Я. Волна",
                "Новые\nоткрытия",
                "Любимые\nартисты",
                "Энергичная",
                "Спокойная",
            ) + profiles
        LazyRow(
            state = state,
            contentPadding = PaddingValues(horizontal = 20.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            itemsIndexed(names) { i, s ->
                Column(
                    Modifier.size(102.dp, 100.dp)
                        .pane(17, i == 0)
                        .clickable {
                            action(
                                "mix" +
                                    when (i) {
                                        2 -> 3
                                        3 -> 2
                                        else -> i
                                    }
                            )
                        }
                        .padding(9.dp),
                    verticalArrangement = Arrangement.SpaceEvenly,
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Icon(
                        listOf(
                                Icons.Outlined.Tune,
                                Icons.Outlined.GraphicEq,
                                Icons.Outlined.Explore,
                                Icons.Outlined.FavoriteBorder,
                                Icons.Outlined.Bolt,
                                Icons.Outlined.NightsStay,
                            )
                            .getOrElse(i) { Icons.Outlined.GraphicEq },
                        null,
                        Modifier.size(23.dp),
                    )
                    Text(
                        s,
                        fontSize = 14.sp,
                        maxLines = 2,
                        lineHeight = 17.sp,
                        textAlign = TextAlign.Center,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
        Row(
            Modifier.height(36.dp),
            horizontalArrangement = Arrangement.spacedBy(7.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            repeat(2) {
                Box(
                    Modifier.size(7.dp)
                        .background(if (it == activePage) Color.White else Line, CircleShape)
                )
            }
        }
    }
}

@Composable
fun Mini(
    t: Track,
    p: MediaController?,
    playing: Boolean,
    open: () -> Unit,
    toggle: () -> Unit,
    like: () -> Unit,
    more: () -> Unit,
) {
    var progress by remember(t.id, p) { mutableFloatStateOf(p?.displayProgress(t.ms) ?: 0f) }
    LaunchedEffect(t.id, t.ms, p) {
        while (p != null) {
            progress = p.displayProgress(t.ms)
            kotlinx.coroutines.delay(150)
        }
    }
    // Плавная интерполяция между редкими обновлениями позиции.
    val shown =
        key(t.id) {
            animateFloatAsState(progress, tween(140, easing = LinearEasing), label = "miniPos")
        }
    Row(
        Modifier.fillMaxWidth()
            .padding(horizontal = 20.dp)
            .pane(17)
            .clickable(onClick = open)
            // Свайп по мини-плееру переключает трек, как в большом плеере.
            .pointerInput(p) {
                if (p == null) return@pointerInput
                val threshold = 110.dp.toPx()
                var dx = 0f
                detectHorizontalDragGestures(
                    onHorizontalDrag = { change, amount ->
                        change.consume()
                        dx += amount
                    },
                    onDragEnd = {
                        if (dx < -threshold) p.stepTrack(true)
                        else if (dx > threshold) p.stepTrack(false)
                        dx = 0f
                    },
                    onDragCancel = { dx = 0f },
                )
            }
            .height(76.dp)
            .padding(horizontal = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        TrackTransition(t, Modifier.weight(1f)) { track ->
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Art(track, Modifier.size(46.dp).clip(RoundedCornerShape(9.dp)))
                Column(Modifier.weight(1f).padding(horizontal = 10.dp)) {
                    Text(
                        track?.title.orEmpty(),
                        fontFamily = labelFont,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        fontSize = 15.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Text(
                        track?.artist.orEmpty(),
                        fontFamily = labelFont,
                        color = Ink,
                        fontSize = 12.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Spacer(Modifier.height(5.dp))
                    if (t.id.isLiveRadio()) Text("● ЭФИР", color = Red, fontSize = 10.sp)
                    else Bar(shown.value, 3, false)
                }
            }
        }
        if (!t.id.startsWith("stream-podcast-")) HeartButton(t.liked, like)
        Btn(Icons.Outlined.MoreVert, "Действия", action = more)
        Btn(
            if (playing) Icons.Outlined.Pause else Icons.Outlined.PlayArrow,
            "Воспроизведение",
            action = toggle,
        )
    }
}

@Composable
fun Bar(value: Float, h: Int = 4, thumb: Boolean = true) {
    Canvas(Modifier.fillMaxWidth().height(if (thumb) 16.dp else h.dp)) {
        val y = size.height / 2
        val px = value.coerceIn(0f, 1f) * size.width
        drawLine(
            Line,
            Offset(0f, y),
            Offset(size.width, y),
            h.dp.toPx(),
            androidx.compose.ui.graphics.StrokeCap.Round,
        )
        drawLine(
            Ruby,
            Offset(0f, y),
            Offset(px, y),
            h.dp.toPx(),
            androidx.compose.ui.graphics.StrokeCap.Round,
        )
        if (thumb) drawCircle(Ruby, 7.dp.toPx(), Offset(px, y))
    }
}

@Composable
fun Scrub(value: Float, change: (Float) -> Unit, enabled: Boolean = true, finish: () -> Unit) {
    Box(Modifier.fillMaxWidth().height(34.dp), contentAlignment = Alignment.Center) {
        Bar(value)
        Box {
            Slider(
                remember { SliderState(value, 0, 0f..1f) }.also { it.value = value },
                change,
                Modifier.fillMaxWidth().height(32.dp).alpha(0f),
                enabled = enabled,
                onValueChangeFinished = finish,
            )
        }
    }
}

@Composable
fun HeartButton(liked: Boolean, action: () -> Unit) {
    val scale = remember { androidx.compose.animation.core.Animatable(1f) }
    LaunchedEffect(liked) {
        if (liked) {
            scale.snapTo(.75f)
            scale.animateTo(1.28f, tween(130))
            scale.animateTo(1f, androidx.compose.animation.core.spring())
        }
    }
    IconButton(action) {
        Icon(
            if (liked) Icons.Outlined.Favorite else Icons.Outlined.FavoriteBorder,
            if (liked) "Убрать лайк" else "Нравится",
            tint = if (liked) Red else Color.White,
            modifier =
                Modifier.size(25.dp).graphicsLayer {
                    scaleX = scale.value
                    scaleY = scale.value
                },
        )
    }
}

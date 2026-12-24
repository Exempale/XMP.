package io.exempale.xmp

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.shape.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.*
import androidx.compose.ui.text.style.*
import androidx.compose.ui.unit.*
import kotlin.math.*

@kotlinx.serialization.Serializable
data class Profile(
    val mode: String = "AUTO",
    val own: Boolean = true,
    val values: List<Int> = listOf(70, 80, 65, 50, 45, 50, 50, 40, 65),
    val filters: List<String> = List(7) { "" },
    val downloaded: Boolean = true,
    val source: String = "ya",
)

@Composable
fun Logo() {
    Canvas(Modifier.size(94.dp, 32.dp)) {
        val d = size.width / 24
        listOf(
                "1000101010001000101010001",
                "1000111011101011000110001",
                "1111010001111101000010000",
                "0000000000000000000011000",
            )
            .forEachIndexed { i, s ->
                s.forEachIndexed { j, c ->
                    if (c == '1')
                        drawCircle(
                            Color.White,
                            d * .41f,
                            Offset((i * 6 + j % 5 + .5f) * d, (j / 5 + 1.6f) * d),
                        )
                }
            }
    }
}

@Composable
fun Btn(icon: ImageVector, name: String, tint: Color = Color.White, action: () -> Unit) {
    val h = androidx.compose.ui.platform.LocalHapticFeedback.current
    IconButton(
        onClick = {
            h.performHapticFeedback(androidx.compose.ui.hapticfeedback.HapticFeedbackType.LongPress)
            action()
        }
    ) {
        Icon(icon, name, tint = tint)
    }
}

@Composable
fun Tabs(page: Int, set: (Int) -> Unit) {
    Row(Modifier.fillMaxWidth().background(AppBlack).padding(vertical = 13.dp)) {
        listOf(
                Icons.Outlined.GraphicEq,
                Icons.Outlined.Search,
                Icons.Outlined.LibraryMusic,
                Icons.Outlined.Radio,
                Icons.Outlined.Person,
            )
            .forEachIndexed { i, icon ->
                Column(
                    Modifier.weight(1f).clickable { set(i) },
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Icon(icon, null, tint = if (i == page) Red else Ink)
                    Text(
                        listOf("Волна", "Поиск", "Медиатека", "Радио", "Профиль")[i],
                        color = if (i == page) Color.White else Ink,
                        fontSize = 11.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
    }
}

@Composable
fun Tune(
    initial: Profile,
    profiles: Map<String, Profile>,
    close: () -> Unit,
    launch: (Profile, String) -> Unit,
) {
    var p by remember { mutableStateOf(initial) }
    var name by remember { mutableStateOf("") }
    var section by remember { mutableIntStateOf(-1) }
    Column(Modifier.fillMaxSize().padding(horizontal = 20.dp)) {
        Box(Modifier.fillMaxWidth().height(70.dp), contentAlignment = Alignment.Center) {
            Box(Modifier.align(Alignment.CenterStart)) {
                Btn(Icons.AutoMirrored.Outlined.ArrowBack, "Назад", action = close)
            }
            Text("Настроить волну", fontSize = 22.sp, fontWeight = FontWeight.Bold)
        }
        Row(
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            modifier = Modifier.padding(vertical = 11.dp),
        ) {
            listOf("Авто", "Онлайн", "Офлайн").forEachIndexed { i, s ->
                val mode = listOf("AUTO", "ONLINE", "OFFLINE")[i]
                Box(
                    Modifier.weight(1f)
                        .height(42.dp)
                        .pane(26)
                        .background(if (mode == p.mode) Ruby else Color.Transparent)
                        .clickable { p = p.copy(mode = mode) },
                    contentAlignment = Alignment.Center,
                ) {
                    Text(s, fontSize = 15.sp, fontWeight = FontWeight.Medium)
                }
            }
        }
        Column(
            Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(11.dp),
        ) {
            Text(
                "XMP учитывает медиатеку, свежие лайки и пропуски. Эти настройки не влияют на Я. Волну.",
                color = Ink,
                fontSize = 13.sp,
                lineHeight = 17.sp,
            )
            Text("Источник рекомендаций", fontWeight = FontWeight.SemiBold)
            LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                items(listOf("ya", "sc", "sp", "yt")) { source ->
                    FilterChip(
                        p.source == source,
                        { p = p.copy(source = source) },
                        { Text(serviceLabel(source)) },
                    )
                }
            }
            Text(
                "Spotify Premium воспроизводится встроенным плеером XMP.",
                color = Ink,
                fontSize = 12.sp,
            )
            @Composable
            fun Adjust(i: Int, label: String, hint: String) {
                Column(
                    Modifier.fillMaxWidth()
                        .pane()
                        .padding(start = 16.dp, end = 16.dp, top = 11.dp, bottom = 3.dp)
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            label,
                            Modifier.weight(1f),
                            fontSize = 15.sp,
                            fontWeight = FontWeight.Medium,
                        )
                        Text("${p.values[i]} %", fontSize = 16.sp)
                    }
                    Text(hint, color = Ink, fontSize = 12.sp, lineHeight = 16.sp)
                    Scrub(
                        p.values[i] / 100f,
                        { value ->
                            p =
                                p.copy(
                                    values =
                                        p.values.toMutableList().apply {
                                            val percent = (100 * value).roundToInt()
                                            set(i, percent)
                                            if (i == 8 && percent == 0) set(0, 100)
                                            if (i == 0 && percent < 100 && get(8) == 0) set(8, 1)
                                        }
                                )
                        },
                    ) {}
                }
            }
            Adjust(0, "Новые треки", "Знакомые и скачанные · ${100-p.values[0]} %")
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 14.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("Треки с телефона", Modifier.weight(1f))
                Switch(
                    checked = p.downloaded && !p.onlyNew,
                    enabled = !p.onlyNew,
                    onCheckedChange = { p = p.copy(downloaded = it) },
                )
            }
            if (p.mode == "OFFLINE" && (p.onlyNew || !p.downloaded))
                Text(
                    "Для офлайн-волны разреши треки с телефона и увеличь долю знакомых.",
                    color = Red,
                )
            Adjust(1, "Сходство с любимой музыкой", "Ближе к твоему вкусу")
            Adjust(2, "Энергичность", "От спокойной к драйвовой")
            Column(Modifier.fillMaxWidth().pane().padding(horizontal = 14.dp)) {
                listOf("Жанры", "Настроение", "Темп (BPM)", "Вокал", "Другие параметры", "Профили")
                    .forEachIndexed { i, label ->
                        if (i > 0) HorizontalDivider(color = Color(0xff222222))
                        Row(
                            Modifier.fillMaxWidth().height(43.dp).clickable {
                                section = if (section == i) -1 else i
                            },
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Icon(
                                listOf(
                                    Icons.Outlined.LibraryMusic,
                                    Icons.Outlined.FavoriteBorder,
                                    Icons.Outlined.GraphicEq,
                                    Icons.Outlined.MicNone,
                                    Icons.Outlined.Tune,
                                    Icons.Outlined.Person,
                                )[i],
                                null,
                                Modifier.size(18.dp),
                            )
                            Text(
                                label,
                                Modifier.weight(1f).padding(start = 10.dp),
                                fontSize = 15.sp,
                            )
                            Text(
                                when (i) {
                                    0 -> p.filters[2].ifBlank { "Все" }
                                    1,
                                    2 ->
                                        if (i == 2) p.filters[0].ifBlank { "Любой" }
                                        else if (p.values[3] == 50) "Любое" else "${p.values[3]} %"
                                    3 -> p.filters[6].ifBlank { "Любой" }
                                    else -> ""
                                },
                                Modifier.widthIn(max = 96.dp),
                                color = Ink,
                                fontSize = 14.sp,
                                maxLines = 1,
                            )
                            Icon(
                                if (section == i) Icons.Outlined.ExpandMore
                                else Icons.Outlined.ChevronRight,
                                null,
                                Modifier.size(19.dp),
                                tint = Ink,
                            )
                        }
                        if (section == i) {
                            @Composable
                            fun Input(idx: Int, s: String) {
                                OutlinedTextField(
                                    p.filters[idx],
                                    { value ->
                                        p =
                                            p.copy(
                                                filters =
                                                    p.filters.toMutableList().apply {
                                                        set(idx, value)
                                                    }
                                            )
                                    },
                                    label = { Text(s) },
                                    modifier = Modifier.fillMaxWidth().padding(bottom = 6.dp),
                                )
                            }
                            when (i) {
                                0 -> {
                                    Input(2, "Включить через запятую")
                                    Input(3, "Исключить")
                                }
                                1 -> Adjust(3, "Настроение", "Грустное — любое — радостное")
                                3 ->
                                    listOf("", "Вокал", "Инструментал").forEach { v ->
                                        TextButton({
                                            p =
                                                p.copy(
                                                    filters =
                                                        p.filters.toMutableList().apply {
                                                            set(6, v)
                                                        }
                                                )
                                            section = -1
                                        }) {
                                            Text(v.ifBlank { "Любой" })
                                        }
                                    }
                                2 -> Input(0, "Диапазон, например 90-140")
                                4 -> {
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        Text("Свои файлы", Modifier.weight(1f))
                                        Switch(p.own, { p = p.copy(own = it) })
                                    }
                                    Adjust(4, "Разнообразие", "Чередование жанров")
                                    Adjust(5, "Популярность", "По меткам в свойствах трека")
                                    Input(5, "Языки через запятую")
                                    Text(
                                        "Неизвестные признаки пропускаются. Метки можно задать в медиатеке.",
                                        color = Ink,
                                        fontSize = 13.sp,
                                    )
                                    Adjust(6, "Бас", "Доля низких частот")
                                    Adjust(7, "Повторы", "0% — исключить все прослушанные в XMP")
                                    Adjust(
                                        8,
                                        "Давно не звучало",
                                        "0% — только новые треки без скачанных",
                                    )
                                    Input(1, "Годы, например 2000-2020")
                                    Input(4, "Исключить исполнителей")
                                }
                                5 -> {
                                    profiles.forEach { (n, v) ->
                                        TextButton({
                                            p = v
                                            name = n
                                        }) {
                                            Text(n)
                                        }
                                    }
                                    OutlinedTextField(
                                        name,
                                        { name = it },
                                        label = { Text("Сохранить под именем") },
                                    )
                                }
                            }
                        }
                    }
            }
        }
        Button(
            { launch(p, name.trim()) },
            Modifier.fillMaxWidth().padding(vertical = 16.dp).height(54.dp),
            enabled = p.mode != "OFFLINE" || (p.downloaded && !p.onlyNew),
            colors = ButtonDefaults.buttonColors(containerColor = Ruby),
        ) {
            Icon(Icons.Outlined.PlayArrow, null)
            Text("  Запустить волну", fontSize = 17.sp, fontWeight = FontWeight.SemiBold)
        }
    }
}

@Composable
fun WaveTitle(height: Dp) {
    val letters = remember {
        listOf(
                "10001/11011/10101/10101/10001/10001/10001",
                "01110/10001/10001/10001/10001/10001/01110",
                "01111/10001/10001/01111/00101/01001/10001",
                "00000/00000/00000/00000/00000/00000/00000",
                "11110/10001/10001/11110/10001/10001/11110",
                "01110/10001/10001/10001/10001/10001/01110",
                "00111/01001/01001/01001/01001/10001/10001",
                "10001/10001/10001/11111/10001/10001/10001",
                "01110/10001/10001/11111/10001/10001/10001",
            )
            .map { it.split('/') }
    }
    Canvas(
        Modifier.height(height).aspectRatio(53f / 7f).semantics { contentDescription = "Моя волна" }
    ) {
        val pitch = minOf(size.width / 53f, size.height / 7f)
        letters.forEachIndexed { index, rows ->
            rows.forEachIndexed { y, row ->
                row.forEachIndexed { x, dot ->
                    if (dot == '1')
                        drawCircle(
                            Color.White,
                            pitch * .32f,
                            Offset((index * 6 + x + .5f) * pitch, (y + .5f) * pitch),
                        )
                }
            }
        }
    }
}

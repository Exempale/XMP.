package io.exempale.xmp

import android.graphics.Typeface
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.text.font.FontFamily
import java.io.File
import kotlinx.coroutines.*

internal var labelFont by mutableStateOf<FontFamily?>(null)

private fun loadFont(file: File): FontFamily =
    FontFamily(requireNotNull(Typeface.Builder(file).build()))

internal fun loadLabelFont(context: android.content.Context) {
    val file = File(context.filesDir, "labels.font")
    if (file.isFile) labelFont = runCatching { loadFont(file) }.getOrNull()
}

@Composable
internal fun LabelFontPicker(vm: Model) {
    val target = File(vm.c.filesDir, "labels.font")
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) vm.task {
            labelFont = withContext(Dispatchers.IO) {
                val temp = File.createTempFile("font", ".tmp", vm.c.filesDir)
                try {
                    requireNotNull(vm.c.contentResolver.openInputStream(uri)).use { input ->
                        temp.outputStream().use { output ->
                            val buffer = ByteArray(16384)
                            var total = 0L
                            while (true) {
                                val n = input.read(buffer)
                                if (n < 0) break
                                total += n
                                require(total <= 40L * 1024 * 1024)
                                output.write(buffer, 0, n)
                            }
                        }
                    }
                    val family = loadFont(temp)
                    check(temp.renameTo(target))
                    family
                } finally {
                    temp.delete()
                }
            }
        }
    }
    Text("Шрифт названий и артистов")
    Text("Аа · 漢字 · 한글 · العربية · ♫ · ✧", fontFamily = labelFont)
    TextButton({ picker.launch(arrayOf("font/*", "application/x-font-ttf", "application/octet-stream", "application/vnd.ms-opentype")) }) {
        Text("Выбрать шрифт TTF или OTF")
    }
    if (labelFont != null) TextButton({
        if (!target.exists() || target.delete()) labelFont = null
    }) { Text("Вернуть системный шрифт") }
}

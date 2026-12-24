package io.exempale.xmp

import androidx.core.net.toUri

import android.graphics.Bitmap
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Person
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.*
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.unit.dp
import androidx.core.graphics.drawable.toBitmap
import androidx.datastore.preferences.core.*
import coil.Coil
import coil.compose.AsyncImage
import coil.request.ImageRequest
import java.io.File
import kotlinx.coroutines.*

val displayNameKey = stringPreferencesKey("displayName")
val avatarKey = stringPreferencesKey("avatarFile")

@Composable
fun ProfileImage(path: String?, size: Int, click: () -> Unit) {
    Box(
        Modifier.size(size.dp)
            .clip(CircleShape)
            .background(Color(0xff291517))
            .clickable(onClick = click),
        contentAlignment = Alignment.Center,
    ) {
        Icon(Icons.Outlined.Person, null, tint = Red, modifier = Modifier.fillMaxSize(.5f))
        if (path != null)
            AsyncImage(
                if (path.startsWith("content:")) path.toUri() else File(path),
                "Фото профиля",
                Modifier.fillMaxSize(),
                contentScale = ContentScale.Crop,
            )
    }
}

suspend fun Model.copyPhoto(photo: String?, directory: String): String? {
    val folder = File(c.filesDir, directory).apply { mkdirs() }
    var replacement: File? = null
    if (photo?.startsWith("content:") == true) {
        val request =
            ImageRequest.Builder(c)
                .data(photo.toUri())
                .size(640, 640)
                .allowHardware(false)
                .build()
        val image = requireNotNull(Coil.imageLoader(c).execute(request).drawable).toBitmap()
        replacement = File.createTempFile("photo", ".jpg", folder)
        try {
            replacement.outputStream().use {
                check(image.compress(Bitmap.CompressFormat.JPEG, 92, it))
            }
        } catch (e: Exception) {
            replacement.delete()
            throw e
        }
    }
    return replacement?.absolutePath ?: photo
}

private suspend fun Model.saveProfile(name: String, photo: String?) {
    val folder = File(c.filesDir,"avatars")
    val path = copyPhoto(photo,"avatars")
    var old: String? = null
    c.settings.edit { values ->
        old = values[avatarKey]
        values[displayNameKey] = name.trim()
        if (path == null) values.remove(avatarKey) else values[avatarKey] = path
    }
    old?.takeIf { it != path }?.let { File(it) }?.takeIf { it.parentFile == folder }?.delete()
}

@Composable
fun EditProfile(vm: Model, original: String, avatar: String?, close: () -> Unit) {
    var name by rememberSaveable { mutableStateOf(original) }
    var photo by rememberSaveable { mutableStateOf(avatar) }
    var saving by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf(false) }
    val picker =
        rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
            if (uri != null) {
                photo = uri.toString()
                error = false
            }
        }
    fun pick() {
        if (!saving) picker.launch("image/*")
    }
    AlertDialog(
        onDismissRequest = { if (!saving) close() },
        containerColor = Panel,
        title = { Text("Профиль XMP") },
        text = {
            Column(
                Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                ProfileImage(photo, 108, ::pick)
                Row {
                    TextButton(::pick, enabled = !saving) { Text("Выбрать фото", color = Red) }
                    if (photo != null)
                        TextButton(
                            {
                                photo = null
                                error = false
                            },
                            enabled = !saving,
                        ) {
                            Text("Убрать", color = Ink)
                        }
                }
                OutlinedTextField(
                    name,
                    { if (it.length <= 48) name = it },
                    label = { Text("Имя") },
                    singleLine = true,
                    enabled = !saving,
                )
                if (error)
                    Text(
                        "Не удалось сохранить профиль. Выберите другое фото или повторите попытку.",
                        color = Red,
                    )
            }
        },
        confirmButton = {
            Button(
                {
                    saving = true
                    vm.task {
                        try {
                            withContext(Dispatchers.IO) { vm.saveProfile(name, photo) }
                            close()
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            error = true
                        } finally {
                            saving = false
                        }
                    }
                },
                enabled = !saving,
                colors =
                    ButtonDefaults.buttonColors(containerColor = Ruby, contentColor = Color.White),
            ) {
                Text(if (saving) "Сохранение…" else "Сохранить")
            }
        },
        dismissButton = { TextButton(close, enabled = !saving) { Text("Отмена", color = Ink) } },
    )
}

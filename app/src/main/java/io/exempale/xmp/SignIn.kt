package io.exempale.xmp

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.*
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.*
import androidx.lifecycle.compose.collectAsStateWithLifecycle

@Composable
private fun YandexLoginButton(vm: Model) {
    val context = LocalContext.current
    val auth by vm.auth.collectAsStateWithLifecycle()
    val launcher = rememberLauncherForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.StartActivityForResult()
    ) { response ->
        val token = response.data?.getStringExtra("token")
        if (response.resultCode == android.app.Activity.RESULT_OK && !token.isNullOrBlank()) {
            vm.login(token, fromSdk = true)
        } else {
            vm.auth.value = "Вход отменён или не подтверждён"
        }
    }
    val loading = auth.endsWith("…")
    Button(
        onClick = {
            vm.auth.value = "Открываем Яндекс ID…"
            runCatching { launcher.launch(android.content.Intent(context, MusicOAuthActivity::class.java)) }
                .onFailure { vm.auth.value = "Не удалось открыть Яндекс ID. Попробуйте ещё раз." }
        },
        modifier = Modifier.fillMaxWidth().height(56.dp),
        enabled = !loading,
        shape = RoundedCornerShape(18.dp),
        colors =
            ButtonDefaults.buttonColors(
                containerColor = Color.White,
                contentColor = Color(0xff171717),
                disabledContainerColor = Color(0xff292929),
                disabledContentColor = Ink,
            ),
    ) {
        if (loading) {
            CircularProgressIndicator(
                modifier = Modifier.size(20.dp),
                strokeWidth = 2.dp,
                color = Ink,
            )
        } else {
            Box(
                Modifier.size(25.dp).clip(CircleShape).background(Red),
                contentAlignment = Alignment.Center,
            ) {
                Text("Я", color = Color.White, fontWeight = FontWeight.Bold, fontSize = 17.sp)
            }
        }
        Spacer(Modifier.width(10.dp))
        Text(
            if (loading) auth else "Войти с Яндекс ID",
            fontSize = 15.sp,
            fontWeight = FontWeight.SemiBold,
        )
    }
}

@Composable
fun SignIn(vm: Model) {
    val auth by vm.auth.collectAsStateWithLifecycle()
    YandexLoginButton(vm)
    if (auth.isNotEmpty() && !auth.endsWith("…")) Text(auth, color = Ink, fontSize = 13.sp)
    OAuthSettings(vm)
}

@Composable
fun OAuthSettings(vm: Model, connected: Boolean = false) {
    val auth by vm.auth.collectAsStateWithLifecycle()
    var expanded by rememberSaveable { mutableStateOf(false) }
    var token by remember { mutableStateOf("") }
    Column(
        Modifier.fillMaxWidth().pane(15).padding(horizontal = 12.dp, vertical = 7.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(
            Modifier.fillMaxWidth().clickable { expanded = !expanded }.padding(vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(Icons.Outlined.Key, null, tint = Red, modifier = Modifier.size(21.dp))
            Column(Modifier.weight(1f).padding(start = 11.dp)) {
                Text("Подключение по OAuth", fontSize = 14.sp, fontWeight = FontWeight.Medium)
                Text("Дополнительные настройки", color = Ink, fontSize = 11.sp)
            }
            Icon(
                if (expanded) Icons.Outlined.ExpandLess else Icons.Outlined.ExpandMore,
                null,
                tint = Ink,
            )
        }
        if (expanded) {
            Text(
                "Введите собственный OAuth-токен с доступом к Яндекс Музыке.",
                fontSize = 12.sp,
                color = Ink,
            )
            OutlinedTextField(
                value = token,
                onValueChange = { token = it },
                modifier = Modifier.fillMaxWidth(),
                label = { Text("OAuth-токен") },
                singleLine = true,
                visualTransformation = PasswordVisualTransformation(),
            )
            Button(
                onClick = {
                    vm.login(token.trim())
                    token = ""
                },
                enabled = token.isNotBlank() && !auth.endsWith("…"),
                modifier = Modifier.fillMaxWidth(),
                colors =
                    ButtonDefaults.buttonColors(containerColor = Ruby, contentColor = Color.White),
            ) {
                Text(if (connected) "Обновить токен" else "Подключить аккаунт")
            }
            if (connected && auth.isNotEmpty()) Text(auth, color = Ink, fontSize = 12.sp)
        }
    }
}

@Composable
fun Onboard(vm: Model, skip: () -> Unit, profile: () -> Unit) {
    val auth by vm.auth.collectAsStateWithLifecycle()
    val seed = remember { kotlin.random.Random.nextInt(1000) }
    Box(Modifier.fillMaxSize().background(Color.Black)) {
        Field(false, seed, 0f)
        Column(
            Modifier.fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 30.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center,
        ) {
            Spacer(Modifier.height(32.dp))
            Logo()
            Spacer(Modifier.height(28.dp))
            Text("Вход в XMP", fontSize = 32.sp, fontWeight = FontWeight.Bold)
            Spacer(Modifier.height(12.dp))
            Text(
                "Подключите Яндекс Музыку, чтобы слушать свою волну и синхронизировать любимые треки.",
                color = Ink,
                fontSize = 15.sp,
                lineHeight = 22.sp,
                textAlign = TextAlign.Center,
            )
            Spacer(Modifier.height(34.dp))
            Column(
                Modifier.fillMaxWidth().pane(22).padding(15.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                YandexLoginButton(vm)
                if (auth.isNotEmpty() && !auth.endsWith("…")) {
                    Spacer(Modifier.height(12.dp))
                    Text(auth, color = Ink, fontSize = 13.sp, textAlign = TextAlign.Center)
                }
                TextButton(profile, enabled = !auth.endsWith("…")) { Text("Войти через Telegram") }
                TextButton(profile, enabled = !auth.endsWith("…")) {
                    Text("Другой способ подключения")
                }
            }
            Spacer(Modifier.height(18.dp))
            TextButton(skip, enabled = !auth.endsWith("…")) {
                Text("Позже · локальная музыка", color = Ink)
            }
            Spacer(Modifier.height(32.dp))
        }
    }
}

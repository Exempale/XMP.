package io.exempale.xmp

import androidx.core.content.edit
import androidx.core.net.toUri

import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import java.security.SecureRandom
import java.util.Base64
import kotlinx.coroutines.flow.MutableStateFlow

data class TelegramState(val name: String? = null, val pending: Boolean = false, val message: String = "")

class TelegramLogin(context: Context) {
    private val prefs = context.getSharedPreferences("telegram_login", 0)
    val state = MutableStateFlow(TelegramState(prefs.getString("name", null), prefs.contains("nonce")))

    fun begin(): Uri {
        val nonce = Base64.getUrlEncoder().withoutPadding().encodeToString(
            ByteArray(24).also { SecureRandom().nextBytes(it) }
        )
        prefs.edit { putString("nonce", nonce).putLong("issued", System.currentTimeMillis() / 1000) }
        state.value = TelegramState(pending = true)
        return "https://t.me/XMP_robot?start=login_$nonce".toUri()
    }

    fun confirm(context: Context, manual: Boolean = false) {
        if (!state.value.pending) return
        val proof = runCatching {
            context.getSystemService(ClipboardManager::class.java).primaryClip
                ?.getItemAt(0)?.text?.toString()?.trim()
        }.getOrNull()
        if (proof == null || !proof.startsWith("XMP1.")) {
            if (manual) state.value = TelegramState(pending = true, message = "Скопируй подтверждение в боте")
            return
        }
        val account = verifyTelegramProof(proof, prefs.getString("nonce", null),
            prefs.getLong("issued", 0), System.currentTimeMillis() / 1000)
        if (account == null) {
            state.value = TelegramState(pending = true, message = "Подтверждение устарело или относится к другому входу")
            return
        }
        prefs.edit { clear().putLong("id", account.id).putString("name", account.name) }
        state.value = TelegramState(account.name)
    }

    fun clear() {
        prefs.edit { clear() }
        state.value = TelegramState()
    }
}

@Composable
fun TelegramForeground(vm: Model) {
    val context = LocalContext.current
    val focused = LocalWindowInfo.current.isWindowFocused
    val state by vm.telegram.state.collectAsStateWithLifecycle()
    LaunchedEffect(focused) {
        if (focused && state.pending) vm.telegram.confirm(context)
    }
}

@Composable
fun TelegramLoginButton(vm: Model) {
    val state by vm.telegram.state.collectAsStateWithLifecycle()
    val context = LocalContext.current
    if (state.pending) {
        Text("Нажми Start в боте, скопируй подтверждение и вернись в XMP.", color = Ink)
        Button({ vm.telegram.confirm(context, true) }, Modifier.fillMaxWidth()) { Text("Вставить подтверждение") }
        TextButton({ vm.telegram.clear() }) { Text("Отменить вход") }
        if (state.message.isNotBlank()) Text(state.message, color = Red)
    } else {
        Button({
            val link = vm.telegram.begin()
            runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, link)) }.onFailure {
                vm.telegram.clear()
                vm.notice.value = "Не удалось открыть Telegram"
            }
        }, Modifier.fillMaxWidth()) { Text("Войти через Telegram") }
    }
}

@Composable
fun TelegramPanel(vm: Model) {
    val state by vm.telegram.state.collectAsStateWithLifecycle()
    Column(Modifier.fillMaxWidth().padding(vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("Telegram", style = MaterialTheme.typography.titleMedium)
        if (state.name != null) {
            Text("Подключено · ${state.name}", color = Red)
            OutlinedButton({ vm.telegram.clear() }, Modifier.fillMaxWidth()) { Text("Выйти из Telegram") }
        } else TelegramLoginButton(vm)
    }
}

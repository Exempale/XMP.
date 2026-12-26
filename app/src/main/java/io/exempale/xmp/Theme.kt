package io.exempale.xmp

import androidx.core.content.edit

import androidx.compose.material3.*
import androidx.compose.ui.graphics.Color
import dagger.hilt.android.HiltAndroidApp

@HiltAndroidApp
class Xmp : android.app.Application() {
    @javax.inject.Inject lateinit var repo: Repository

    override fun onCreate() {
        super.onCreate()
        loadLabelFont(this)
        io.exempale.provider.SpotifyBridge.audio = NativeSpotifyAudio(this, repo)
        PowerSaver.start(this)
        startSnapshots(repo)
        scheduleUpdateChecks(this)
        val legacy = getSharedPreferences("telegram_bridge", 0)
        if (!legacy.getBoolean("deliveryRemoved", false)) {
            androidx.work.WorkManager.getInstance(this).cancelUniqueWork("telegram-delivery")
            Vault(this, "telegram-session").clear()
            legacy.edit { clear().putBoolean("deliveryRemoved", true) }
        }
        // Previous releases could store a token supplied at build time. Its origin was not
        // recorded.
        // Require an explicit login once after the upgrade, preserving the account's library and
        // UID.
        val preferences = getSharedPreferences("private", 0)
        if (!preferences.getBoolean("explicitLoginV1", false)) {
            preferences.edit {
                putBoolean("loginPromptRequired", preferences.contains("auth"))
                remove("auth")
                putBoolean("explicitLoginV1", true)
            }
        }
    }
}

val accentState = androidx.compose.runtime.mutableStateOf(Color(0xFFFF3030))
val oledState = androidx.compose.runtime.mutableStateOf(false)
val Red get() = accentState.value
val AppBlack get() = if(oledState.value) Color.Black else Color(0xff0b0b0e)
val Panel get() = if(oledState.value) Color(0xff0c0c0c) else Color(0xFF171717)
val Ink = Color(0xFFAAAAAA)
val colors get() =
    darkColorScheme(
        primary = Red,
        onPrimary = Color.White,
        surface = Panel,
        background = AppBlack,
        onBackground = Color.White,
        onSurface = Color.White,
    )

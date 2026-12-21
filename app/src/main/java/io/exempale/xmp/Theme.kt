package io.exempale.xmp

import androidx.compose.material3.*
import androidx.compose.ui.graphics.Color
import dagger.hilt.android.HiltAndroidApp

@HiltAndroidApp
class Xmp : android.app.Application() {
    @javax.inject.Inject lateinit var repo: Repository

    override fun onCreate() {
        super.onCreate()
        // Previous releases could store a token supplied at build time. Its origin was not
        // recorded.
        // Require an explicit login once after the upgrade, preserving the account's library and
        // UID.
        val preferences = getSharedPreferences("private", 0)
        if (!preferences.getBoolean("explicitLoginV1", false)) {
            preferences
                .edit()
                .putBoolean("loginPromptRequired", preferences.contains("auth"))
                .remove("auth")
                .putBoolean("explicitLoginV1", true)
                .commit()
        }
    }
}

val Red = Color(0xFFFF3030)
val Panel = Color(0xFF171717)
val Ink = Color(0xFFAAAAAA)
val colors =
    darkColorScheme(
        primary = Red,
        onPrimary = Color.White,
        surface = Panel,
        background = Color.Black,
        onBackground = Color.White,
        onSurface = Color.White,
    )

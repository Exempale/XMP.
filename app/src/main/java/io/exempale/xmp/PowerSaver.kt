package io.exempale.xmp

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import androidx.core.content.ContextCompat
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.intPreferencesKey
import kotlinx.coroutines.flow.MutableStateFlow

val autoSaverKey = booleanPreferencesKey("autoPowerSaver")
val saverThresholdKey = intPreferencesKey("powerSaverThreshold")

data class BatteryState(val percent: Int?, val plugged: Boolean)

object PowerSaver {
    val battery = MutableStateFlow(BatteryState(null, false))

    fun start(context: Context) {
        val filter = IntentFilter(Intent.ACTION_BATTERY_CHANGED)
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                val level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
                val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, -1)
                battery.value = BatteryState(
                    if (level >= 0 && scale > 0) (level * 100 / scale).coerceIn(0, 100) else null,
                    intent.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) != 0
                )
            }
        }
        ContextCompat.registerReceiver(context, receiver, filter, ContextCompat.RECEIVER_EXPORTED)
    }

    fun active(config: Preferences, state: BatteryState): Boolean {
        if (state.plugged) return false
        if (config[saverKey] == true) return true
        val threshold = (config[saverThresholdKey] ?: 20).coerceIn(1, 100)
        return config[autoSaverKey] == true && state.percent?.let { it <= threshold } == true
    }
}

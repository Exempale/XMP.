package io.exempale.xmp

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.widget.RemoteViews
import androidx.core.content.ContextCompat
import androidx.media3.common.Player
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import com.google.common.util.concurrent.ListenableFuture

private val widgetButtons =
    mapOf(
        "xmp.prev" to R.id.widget_prev,
        "xmp.play" to R.id.widget_play,
        "xmp.next" to R.id.widget_next,
        "xmp.heart" to R.id.widget_heart,
        "xmp.repeat" to R.id.widget_repeat,
        "xmp.shuffle" to R.id.widget_shuffle,
    )

open class MusicWidget : AppWidgetProvider() {
    override fun onUpdate(context: Context, manager: AppWidgetManager, ids: IntArray) {
        Audio.engine?.updateWidgets(force = true) ?: restoreWidgets(context)
    }

    override fun onAppWidgetOptionsChanged(
        context: Context,
        manager: AppWidgetManager,
        appWidgetId: Int,
        newOptions: android.os.Bundle,
    ) {
        onUpdate(context, manager, intArrayOf(appWidgetId))
    }

    override fun onReceive(context: Context, intent: Intent) {
        val command = intent.action
        if (command !in widgetButtons) {
            super.onReceive(context, intent)
            return
        }
        // The player service already owns the player. Connect a controller only for a cold start.
        WidgetControls.dispatch(context.applicationContext, requireNotNull(command), goAsync())
    }
}

class CompactWidget : MusicWidget()

private object WidgetControls {
    private val handler = Handler(Looper.getMainLooper())
    private var connection: ListenableFuture<MediaController>? = null
    private val commands =
        mutableListOf<Pair<String, android.content.BroadcastReceiver.PendingResult>>()
    private val release = Runnable {
        connection?.let { runCatching { MediaController.releaseFuture(it) } }
        connection = null
    }

    fun dispatch(
        context: Context,
        command: String,
        pending: android.content.BroadcastReceiver.PendingResult,
    ) {
        val engine = Audio.engine
        if (engine != null) {
            try {
                engine.performWidgetCommand(command)
            } catch (e: Exception) {
                Log.e("XMP.Widget", "Widget command failed", e)
            } finally {
                pending.finish()
            }
            return
        }

        commands.add(command to pending)
        // A service may have been destroyed while a previously completed controller is retained.
        if (connection?.isDone == true) {
            handler.removeCallbacks(release)
            release.run()
        }
        if (connection != null) return
        val future =
            try {
                MediaController.Builder(
                        context,
                        SessionToken(context, ComponentName(context, Playback::class.java)),
                    )
                    .buildAsync()
            } catch (e: Exception) {
                Log.e("XMP.Widget", "Unable to connect", e)
                finishCommands()
                return
            }
        connection = future
        val timeout = Runnable {
            if (connection === future && !future.isDone) {
                finishCommands()
                release.run()
            }
        }
        handler.postDelayed(timeout, 7500)
        future.addListener(
            {
                handler.removeCallbacks(timeout)
                if (connection !== future) return@addListener
                try {
                    future.get()
                    val service = Audio.engine
                    commands.forEach { (action, _) -> service?.performWidgetCommand(action) }
                } catch (e: Exception) {
                    Log.e("XMP.Widget", "Unable to execute command", e)
                } finally {
                    finishCommands()
                    // Media3 may need time to resolve a stream before the foreground session is
                    // active.
                    handler.removeCallbacks(release)
                    handler.postDelayed(release, 60000)
                }
            },
            ContextCompat.getMainExecutor(context),
        )
    }

    private fun finishCommands() {
        commands.forEach { (_, pending) -> pending.finish() }
        commands.clear()
    }
}

private data class WidgetState(
    val mediaId: String?,
    val title: String,
    val artist: String,
    val cover: Bitmap?,
    val playRequested: Boolean,
    val playing: Boolean,
    val duration: Long,
    val liked: Boolean,
    val shuffled: Boolean,
    val repeat: Int,
    val radio: Boolean,
)

private var displayed: WidgetState? = null
private var lastPositionUpdate = 0L
private var previousWidgets = emptySet<Int>()

/** Последний отрендеренный вид: launcher может убить процесс, но виджет обязан жить. */
private fun persist(context: Context, state: WidgetState) {
    context.getSharedPreferences("widget_state", 0)
        .edit()
        .putString("title", state.title)
        .putString("artist", state.artist.toString())
        .putBoolean("playing", state.playing)
        .putBoolean("radio", state.radio)
        .apply()
}

/** Красная точка «прямой эфир» — как на сайте станции. */
private fun liveSubtitle(): CharSequence {
    val text = "Прямой эфир ●"
    val span = android.text.SpannableString(text)
    span.setSpan(
        android.text.style.ForegroundColorSpan(0xFFFF283B.toInt()),
        text.length - 1,
        text.length,
        android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE,
    )
    return span
}

/** The launcher animates the clock itself. Only the progress bar is updated periodically. */
fun renderWidgets(
    context: Context,
    player: Player?,
    cover: Bitmap?,
    liked: Boolean = false,
    force: Boolean = false,
    seek: Boolean = false,
    starting: Boolean = false,
) {
    try {
        val manager = AppWidgetManager.getInstance(context)
        val providers =
            listOf(
                MusicWidget::class.java to R.layout.widget_player,
                CompactWidget::class.java to R.layout.widget_compact,
            )
        val widgets =
            providers.map { (type, layout) ->
                Triple(type, layout, manager.getAppWidgetIds(ComponentName(context, type)))
            }
        val ids = widgets.flatMap { it.third.asList() }.toSet()
        if (ids.isEmpty()) {
            displayed = null
            previousWidgets = emptySet()
            return
        }
        val saved = context.getSharedPreferences("widget_state", 0)
        val position = player?.currentPosition?.coerceAtLeast(0) ?: 0L
        val radio = player?.currentMediaItem?.mediaId == LIVE_ID
        val state =
            if (player != null)
                WidgetState(
                    player.currentMediaItem?.mediaId,
                    if (radio) "Medved Radio" else player.mediaMetadata.title?.toString() ?: "Моя волна",
                    if (radio) "Прямой эфир ●"
                    else player.mediaMetadata.artist?.toString()
                        ?: if (starting) "Подготовка волны…" else "Нажмите, чтобы слушать",
                    cover,
                    player.playWhenReady == true || starting,
                    player.isPlaying == true,
                    player.displayDuration() ?: 0L,
                    liked,
                    player.shuffleModeEnabled == true,
                    player.repeatMode ?: Player.REPEAT_MODE_OFF,
                    radio,
                )
            else
            // Процесс убит: показываем последнее сохранённое состояние вместо заглушки.
            WidgetState(
                null,
                saved.getString("title", "Моя волна") ?: "Моя волна",
                saved.getString("artist", "Нажмите, чтобы слушать") ?: "Нажмите, чтобы слушать",
                cover,
                saved.getBoolean("playing", false),
                saved.getBoolean("playing", false),
                0L,
                false,
                false,
                Player.REPEAT_MODE_OFF,
                saved.getBoolean("radio", false),
            )
        val now = SystemClock.elapsedRealtime()
        val full = force || displayed != state || previousWidgets != ids
        if (!full && !seek && (!state.playing || now - lastPositionUpdate < 10000)) return
        for ((type, layout, widgetIds) in widgets) {
            if (widgetIds.isEmpty()) continue
            val view = RemoteViews(context.packageName, layout)
            view.setViewVisibility(R.id.widget_progress, if (state.radio) android.view.View.GONE else android.view.View.VISIBLE)
            view.setViewVisibility(R.id.widget_equalizer, if (state.radio) android.view.View.VISIBLE else android.view.View.GONE)
            view.setViewVisibility(R.id.widget_times, if (state.radio) android.view.View.GONE else android.view.View.VISIBLE)
            view.setViewVisibility(R.id.widget_shuffle, if (state.radio) android.view.View.GONE else android.view.View.VISIBLE)
            view.setViewVisibility(R.id.widget_radio_pill, if (state.radio) android.view.View.VISIBLE else android.view.View.GONE)
            view.setViewVisibility(R.id.widget_repeat, if (state.radio) android.view.View.GONE else android.view.View.VISIBLE)
            view.setViewVisibility(R.id.widget_broadcast, if (state.radio) android.view.View.VISIBLE else android.view.View.GONE)
            val progress =
                if (state.duration > 0)
                    (position.toDouble() / state.duration * 1000).toInt().coerceIn(0, 1000)
                else 0
            view.setProgressBar(R.id.widget_progress, 1000, progress, false)
            if (full || seek)
                view.setChronometer(R.id.widget_time, now - position, null, state.playing)
            if (full) {
                view.setTextViewText(R.id.widget_title, state.title)
                // Красная точка «прямой эфир» — как на сайте станции.
                view.setTextViewText(
                    R.id.widget_artist,
                    if (state.radio) liveSubtitle() else state.artist,
                )
                view.setTextViewText(R.id.widget_duration, if (state.duration > 0) clock(state.duration) else "—:—")
                if (state.cover != null) view.setImageViewBitmap(R.id.widget_cover, state.cover)
                else view.setImageViewResource(R.id.widget_cover, R.drawable.icon)
                view.setImageViewResource(
                    R.id.widget_play,
                    if (state.playRequested) R.drawable.w_pause else R.drawable.w_play,
                )
                view.setImageViewResource(
                    R.id.widget_heart,
                    if (state.liked) R.drawable.w_heart_active else R.drawable.w_heart,
                )
                view.setImageViewResource(
                    R.id.widget_shuffle,
                    if (state.shuffled) R.drawable.w_shuffle_active else R.drawable.w_shuffle,
                )
                view.setImageViewResource(
                    R.id.widget_repeat,
                    if (state.repeat != Player.REPEAT_MODE_OFF) R.drawable.w_repeat_active
                    else R.drawable.w_repeat,
                )
                val flags = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
                widgetButtons.forEach { (action, button) ->
                    val intent = Intent(context, type).setAction(action)
                    view.setOnClickPendingIntent(
                        button,
                        PendingIntent.getBroadcast(context, button, intent, flags),
                    )
                }
                val open =
                    PendingIntent.getActivity(
                        context,
                        0,
                        Intent(context, MainActivity::class.java)
                            .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
                        flags,
                    )
                view.setOnClickPendingIntent(R.id.widget_open, open)
                view.setOnClickPendingIntent(R.id.widget_cover, open)
                val more =
                    Intent(context, MainActivity::class.java)
                        .setAction(if (state.mediaId == null) Intent.ACTION_MAIN else "xmp.more")
                        .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                view.setOnClickPendingIntent(
                    R.id.widget_more,
                    PendingIntent.getActivity(context, 44, more, flags),
                )
                // Плашка «Радио» и значок антенны открывают вкладку радио.
                val radioTab =
                    PendingIntent.getActivity(
                        context,
                        45,
                        Intent(context, MainActivity::class.java)
                            .setAction("xmp.radio")
                            .addFlags(
                                Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
                            ),
                        flags,
                    )
                view.setOnClickPendingIntent(R.id.widget_radio_pill, radioTab)
                view.setOnClickPendingIntent(R.id.widget_broadcast, radioTab)
                manager.updateAppWidget(widgetIds, view)
            } else manager.partiallyUpdateAppWidget(widgetIds, view)
        }
        displayed = state
        previousWidgets = ids
        lastPositionUpdate = now
        if (player != null) persist(context, state)
    } catch (e: Exception) {
        // An unavailable or incompatible launcher must not terminate audio playback.
        Log.e("XMP.Widget", "Unable to render widget", e)
    }
}

/** Холодный рендер без запущенного плеера: последний сохранённый вид и обложка. */
fun restoreWidgets(context: Context) {
    val cover =
        java.io.File(context.filesDir, "widget_cover.png").takeIf { it.exists() }?.let {
            runCatching { android.graphics.BitmapFactory.decodeFile(it.path) }.getOrNull()
        }
    renderWidgets(context, null, cover, force = true)
}

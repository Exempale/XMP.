package io.exempale.xmp

import androidx.core.content.edit
import androidx.core.graphics.createBitmap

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
        connection?.let { future ->
            try {
                MediaController.releaseFuture(future)
            } catch (e: RuntimeException) {
                Log.w("XMP.Widget", "Controller release failed", e)
            }
        }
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
    context.getSharedPreferences("widget_state", 0).edit {
        putString("title", state.title)
        putString("artist", state.artist)
        putBoolean("playing", state.playing)
        putBoolean("radio", state.radio)
    }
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

// RemoteViews has no custom drawing. Send only the small waveform bitmap between full updates.
private fun radioWave(playing: Boolean, now: Long): Bitmap {
    val bitmap = createBitmap(320, 52)
    val canvas = android.graphics.Canvas(bitmap)
    val paint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG)
    val level = if (playing) Audio.meter.value.coerceIn(0f, 1f) else 0f
    for (bar in 0 until 34) {
        val x = 7f + bar * 9.2f
        val envelope = kotlin.math.sin(Math.PI * bar / 33).toFloat().coerceAtLeast(0f)
        val pulse = (kotlin.math.sin(bar * 1.8 + now / 310.0) * .5 + .5).toFloat()
        val h = 4f + 36f * envelope * level * (.3f + .7f * pulse)
        val active = playing && envelope > .25f && level > .015f
        paint.color = if (active) 0x45FF2037 else 0x00242424
        canvas.drawRoundRect(x - 4f, 26f - h / 2 - 3f, x + 4f, 26f + h / 2 + 3f, 4f, 4f, paint)
        paint.color = if (active) 0xFFFF283B.toInt() else 0xFF393638.toInt()
        canvas.drawRoundRect(x - 2.4f, 26f - h / 2, x + 2.4f, 26f + h / 2, 2.4f, 2.4f, paint)
    }
    return bitmap
}

private fun renderRadioWidget(context: Context, manager: AppWidgetManager, type: Class<*>,
    ids: IntArray, state: WidgetState, full: Boolean, wave: Bitmap) {
    val layout = if (type == CompactWidget::class.java) R.layout.widget_radio_compact else R.layout.widget_radio
    val view = RemoteViews(context.packageName, layout)
    view.setImageViewBitmap(R.id.widget_equalizer, wave)
    if (!full) {
        manager.partiallyUpdateAppWidget(ids, view)
        return
    }
    view.setTextViewText(R.id.widget_title, state.title)
    view.setTextViewText(R.id.widget_artist, liveSubtitle())
    view.describeButtons(context, state)
    view.setImageViewResource(R.id.widget_play, if (state.playRequested) R.drawable.w_pause else R.drawable.w_play)
    view.setImageViewResource(R.id.widget_heart, if (state.liked) R.drawable.w_heart_active else R.drawable.w_heart)
    val flags = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
    for ((action, button) in widgetButtons.filterKeys { it == "xmp.play" || it == "xmp.heart" }) {
        view.setOnClickPendingIntent(button, PendingIntent.getBroadcast(context, button, Intent(context, type).setAction(action), flags))
    }
    val radioTab = PendingIntent.getActivity(context, 45, Intent(context, MainActivity::class.java).setAction("xmp.radio")
        .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP), flags)
    for (button in listOf(R.id.widget_open, R.id.widget_cover, R.id.widget_broadcast, R.id.widget_more)) {
        view.setOnClickPendingIntent(button, radioTab)
    }
    manager.updateAppWidget(ids, view)
}

/** Publish one playback snapshot so reapplying RemoteViews cannot advance paused time. */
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
        val radio = player?.currentMediaItem?.mediaId.isLiveRadio()
        val state =
            if (player != null)
                WidgetState(
                    player.currentMediaItem?.mediaId,
                    if (radio) player.currentMediaItem?.mediaId.broadcast()?.title.orEmpty() else player.mediaMetadata.title?.toString() ?: "Моя волна",
                    if (radio) "Прямой эфир ●"
                    else player.mediaMetadata.artist?.toString()
                        ?: if (starting) "Подготовка волны…" else "Нажмите, чтобы слушать",
                    if (radio) null else cover,
                    player.playWhenReady == true || starting,
                    player.isPlaying == true,
                    player.displayDuration(),
                    liked,
                    player.shuffleModeEnabled == true,
                    player.repeatMode,
                    radio,
                )
            else
            // Процесс убит: показываем последнее сохранённое состояние вместо заглушки.
            WidgetState(
                null,
                saved.getString("title", "Моя волна") ?: "Моя волна",
                saved.getString("artist", "Нажмите, чтобы слушать") ?: "Нажмите, чтобы слушать",
                cover,
                false,
                false,
                0L,
                false,
                false,
                Player.REPEAT_MODE_OFF,
                saved.getBoolean("radio", false),
            )
        val now = SystemClock.elapsedRealtime()
        val full = force || displayed != state || previousWidgets != ids
        if (state.radio) {
            val interactive = context.getSystemService(android.os.PowerManager::class.java).isInteractive
            if (!full && (!state.playing || !interactive || now - lastPositionUpdate < 480)) return
            val wave = radioWave(state.playing, now)
            for ((type, _, widgetIds) in widgets) {
                if (widgetIds.isNotEmpty()) renderRadioWidget(context, manager, type, widgetIds, state, full, wave)
            }
            displayed = state
            previousWidgets = ids
            lastPositionUpdate = now
            if (player != null && full) persist(context, state)
            return
        }
        if (!full && !seek && !state.playing) return
        val snapshot = widgetProgress(position, state.duration)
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
            view.setProgressBar(R.id.widget_progress, 1000, snapshot.progress, false)
            view.setTextViewText(R.id.widget_time, clock(snapshot.elapsed))
            if (full) {
                view.describeButtons(context, state)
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
        if (player != null && full) persist(context, state)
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

private fun RemoteViews.describeButtons(context: Context, state: WidgetState) {
    setContentDescription(R.id.widget_play, context.getString(
        if (state.playRequested) R.string.widget_pause else R.string.widget_play
    ))
    setContentDescription(R.id.widget_heart, context.getString(
        if (state.liked) R.string.widget_unlike else R.string.widget_like
    ))
}

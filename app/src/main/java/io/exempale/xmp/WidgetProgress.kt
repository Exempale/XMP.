package io.exempale.xmp

internal data class WidgetProgress(val elapsed: Long, val progress: Int)

internal fun widgetProgress(position: Long, duration: Long): WidgetProgress {
    val elapsed = position.coerceIn(0L, duration.takeIf { it > 0 } ?: Long.MAX_VALUE)
    return WidgetProgress(elapsed, if (duration > 0) (elapsed.toDouble() / duration * 1000).toInt() else 0)
}

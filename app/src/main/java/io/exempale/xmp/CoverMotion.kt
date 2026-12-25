package io.exempale.xmp

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.*
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.translate
import kotlin.math.*

internal fun paletteBins(bins: FloatArray): Pair<Int, Int>? {
    val first = bins.indices.maxByOrNull { bins[it] } ?: return null
    if (bins[first] <= 0f) return null
    val second = bins.indices.filter {
        val distance = abs(first - it)
        min(distance, bins.size - distance) >= 4 && bins[it] >= bins[first] * .06f
    }.maxByOrNull { bins[it] } ?: first
    return first to second
}

@Composable
internal fun CoverMotion(art: String?, playing: Boolean) {
    val colors = rememberCoverColors(art)
    val first by animateColorAsState(colors?.first ?: Color.Transparent, tween(950), label = "halo")
    val second by animateColorAsState(colors?.second ?: Color.Transparent, tween(1100), label = "glow")
    val phase = remember { Animatable(0f) }
    LaunchedEffect(playing, colors != null) {
        if (playing && colors != null)
            phase.animateTo(phase.value + 1f, infiniteRepeatable(tween(24000, easing = LinearEasing)))
    }
    Box(Modifier.fillMaxSize().drawWithCache {
        val w = size.width
        val h = size.height
        val radius = max(w * .85f, h * .53f)
        fun halo(c: Color, strength: Float) = Brush.radialGradient(
            listOf(c.copy(alpha = c.alpha * strength), c.copy(alpha = 0f)), Offset.Zero, radius
        )
        val left = halo(first, .38f)
        val right = halo(second, .32f)
        val shade = Brush.verticalGradient(listOf(Color.Black.copy(.32f), Color.Transparent,
            Color.Black.copy(.55f), Color.Black.copy(.85f)))
        onDrawBehind {
            val angle = phase.value * 2f * PI.toFloat()
            val x = cos(angle)
            val y = sin(angle)
            translate(w * (.22f + .27f * x), h * (.28f + .16f * y)) {
                drawCircle(left, radius, Offset.Zero)
            }
            translate(w * (.78f - .28f * x), h * (.45f - .21f * y)) {
                drawCircle(right, radius, Offset.Zero)
            }
            drawRect(shade)
        }
    })
}

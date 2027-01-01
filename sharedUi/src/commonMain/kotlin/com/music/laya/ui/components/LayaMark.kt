package com.music.laya.ui.components

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.util.lerp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.music.laya.data.settings.AppSettings
import com.music.laya.sharedui.resources.Res
import com.music.laya.sharedui.resources.ic_logo
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.painterResource
import kotlin.math.PI
import kotlin.math.min
import kotlin.math.sin

private const val BOB_SECONDS = 0.9f
private const val SHINE_SECONDS = 1.4f

/**
 * LoseMusic's emblem, doubling as Home's pull-to-refresh indicator: lifts gently and
 * gleams as the feed is pulled, pulses while refreshing, and springs back to rest.
 * Still under Reduce animation.
 */
@Composable
fun LayaMark(
    refreshing: Boolean,
    pullFraction: () -> Float,
    height: Dp,
    color: Color,
    shineColor: Color,
    modifier: Modifier = Modifier,
    /** Draws the logo in a diagonal gradient (bottom-left to top-right) instead of [color]. */
    gradient: List<Color>? = null,
) {
    val reduced by AppSettings.reduceAnimation.collectAsStateWithLifecycle()
    val clock = remember { mutableFloatStateOf(0f) }
    var bouncing by remember { mutableStateOf(false) }
    var releasedScale by remember { mutableFloatStateOf(1f) }
    val settle = remember { Animatable(1f) }
    val gleam = remember { Animatable(-1f) }

    LaunchedEffect(refreshing, reduced) {
        when {
            reduced -> { bouncing = false; settle.snapTo(1f) }
            refreshing -> {
                settle.snapTo(1f)
                bouncing = true
                val start = withFrameNanos { it }
                while (true) clock.floatValue = (withFrameNanos { it } - start) / 1_000_000_000f
            }
            bouncing -> {
                releasedScale = bobScale(clock.floatValue)
                bouncing = false
                settle.snapTo(0f)
                launch {
                    gleam.snapTo(0f)
                    gleam.animateTo(1f, tween(900, easing = FastOutSlowInEasing))
                    gleam.snapTo(-1f)
                }
                settle.animateTo(1f, spring(dampingRatio = 0.48f, stiffness = 260f))
            }
        }
    }

    val pull = if (reduced || bouncing) 0f else pullFraction().coerceIn(0f, 1f)
    val scale = when {
        reduced -> 1f
        bouncing -> bobScale(clock.floatValue)
        settle.isRunning -> lerp(releasedScale, 1f, settle.value)
        else -> 1f + 0.14f * pull
    }
    val liftY = when {
        reduced -> 0f
        bouncing -> -6f * sin(2f * PI.toFloat() * clock.floatValue / BOB_SECONDS) * min(1f, clock.floatValue / 0.3f)
        settle.isRunning -> 0f
        else -> -8f * pull
    }
    val sweep = when {
        reduced -> -1f
        gleam.value >= 0f -> gleam.value
        bouncing -> (clock.floatValue / SHINE_SECONDS) % 1f
        pull > 0f -> pull
        else -> -1f
    }
    val dim = if (reduced && refreshing) 0.6f else 1f

    Box(
        modifier = modifier
            .height(height)
            .aspectRatio(1f)
            .graphicsLayer {
                scaleX = scale
                scaleY = scale
                translationY = liftY
                compositingStrategy = CompositingStrategy.Offscreen
            }
            .drawWithContent {
                drawContent()
                if (gradient != null) {
                    drawRect(
                        brush = Brush.linearGradient(
                            gradient.map { it.copy(alpha = it.alpha * dim) },
                            start = Offset(0f, size.height),
                            end = Offset(size.width, 0f),
                        ),
                        blendMode = BlendMode.SrcIn,
                    )
                }
                if (sweep in 0f..1f) {
                    val x = lerp(-0.4f, 1.4f, sweep) * size.width
                    drawRect(
                        brush = Brush.linearGradient(
                            0f to Color.Transparent,
                            0.5f to shineColor,
                            1f to Color.Transparent,
                            start = Offset(x - size.width * 0.25f, size.height),
                            end = Offset(x + size.width * 0.25f, 0f),
                        ),
                        blendMode = BlendMode.SrcAtop,
                    )
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        Image(
            painter = painterResource(Res.drawable.ic_logo),
            contentDescription = null,
            contentScale = ContentScale.Fit,
            colorFilter = if (gradient == null) ColorFilter.tint(color.copy(alpha = color.alpha * dim)) else null,
            modifier = Modifier.fillMaxSize(),
        )
    }
}

private fun bobScale(seconds: Float): Float =
    1f + 0.08f * sin(2f * PI.toFloat() * seconds / BOB_SECONDS) * min(1f, seconds / 0.3f)

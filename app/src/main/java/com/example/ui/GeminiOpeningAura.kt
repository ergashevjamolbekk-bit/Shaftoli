package com.example.ui

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.unit.dp

/**
 * Gemini-style luminous edge & radial aurora sweep animation shown whenever Sado AI
 * opens via wake-word ("Sado"), system assist gesture, quick tile, or floating orb.
 */
@Composable
fun GeminiOpeningAuraOverlay(
    triggerId: Long,
    isListening: Boolean,
    rmsLevel: Float,
    modifier: Modifier = Modifier
) {
    val revealProgress = remember { Animatable(0f) }
    val infiniteTransition = rememberInfiniteTransition(label = "geminiAuraLoop")
    val sweepAngle by infiniteTransition.animateFloat(
        initialValue = 0f,
        targetValue = 360f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 3600, easing = LinearEasing),
            repeatMode = RepeatMode.Restart
        ),
        label = "geminiSweepAngle"
    )

    LaunchedEffect(triggerId) {
        if (triggerId > 0L) {
            revealProgress.snapTo(0.01f)
            revealProgress.animateTo(
                targetValue = 1f,
                animationSpec = tween(durationMillis = 1500, easing = FastOutSlowInEasing)
            )
            revealProgress.animateTo(
                targetValue = 0f,
                animationSpec = tween(durationMillis = 650, easing = FastOutSlowInEasing)
            )
        }
    }

    val burstAlpha = when {
        revealProgress.value > 0f -> kotlin.math.sin(revealProgress.value * Math.PI).toFloat()
        isListening -> 0.55f + (rmsLevel * 0.45f)
        else -> 0f
    }

    if (burstAlpha > 0.01f) {
        Box(modifier = modifier.fillMaxSize()) {
            Canvas(modifier = Modifier.fillMaxSize()) {
                val w = size.width
                val h = size.height
                val bottomCenter = Offset(w * 0.5f, h * 0.96f)
                val waveReach = (0.35f + revealProgress.value * 0.65f + rmsLevel * 0.25f) * h.coerceAtLeast(w)

                val emerald = Color(0xFF10B981)
                val cyan = Color(0xFF06B6D4)
                val indigo = Color(0xFF6366F1)
                val violet = Color(0xFFA855F7)

                // Bottom Gemini-style rising radial aurora glow
                drawCircle(
                    brush = Brush.radialGradient(
                        colors = listOf(
                            cyan.copy(alpha = 0.44f * burstAlpha),
                            indigo.copy(alpha = 0.28f * burstAlpha),
                            violet.copy(alpha = 0.14f * burstAlpha),
                            Color.Transparent
                        ),
                        center = bottomCenter,
                        radius = waveReach.coerceAtLeast(10f)
                    ),
                    radius = waveReach.coerceAtLeast(10f),
                    center = bottomCenter
                )

                // Rotating glowing arc ring expanding from bottom center
                if (revealProgress.value > 0f) {
                    val arcRadius = (48.dp.toPx() + revealProgress.value * (w * 0.72f))
                    rotate(degrees = sweepAngle, pivot = bottomCenter) {
                        drawCircle(
                            brush = Brush.sweepGradient(
                                colors = listOf(
                                    emerald.copy(alpha = 0.7f * burstAlpha),
                                    cyan.copy(alpha = 0.85f * burstAlpha),
                                    indigo.copy(alpha = 0.75f * burstAlpha),
                                    violet.copy(alpha = 0.7f * burstAlpha),
                                    emerald.copy(alpha = 0.7f * burstAlpha)
                                ),
                                center = bottomCenter
                            ),
                            radius = arcRadius,
                            center = bottomCenter,
                            style = Stroke(width = (3.5f * burstAlpha).coerceAtLeast(1f).dp.toPx())
                        )
                    }
                }

                // Luminous bottom rim light bar like Gemini Assistant sheet
                drawRect(
                    brush = Brush.horizontalGradient(
                        colors = listOf(
                            emerald.copy(alpha = 0.85f * burstAlpha),
                            cyan.copy(alpha = 0.95f * burstAlpha),
                            indigo.copy(alpha = 0.90f * burstAlpha),
                            violet.copy(alpha = 0.85f * burstAlpha)
                        )
                    ),
                    topLeft = Offset(0f, h - 5.dp.toPx()),
                    size = androidx.compose.ui.geometry.Size(w, 5.dp.toPx())
                )
            }
        }
    }
}

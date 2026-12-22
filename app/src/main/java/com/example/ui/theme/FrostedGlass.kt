package com.example.ui.theme

import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.drawOutline
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/**
 * Lightweight, GPU-friendly subtle Frosted Glass surface modifier designed for 60/120Hz
 * rendering over OLED dark (#000000) and live WebView surfaces without per-recomposition
 * Brush or Outline allocations.
 *
 * Uses [Modifier.drawWithCache] to cache the computed [androidx.compose.ui.graphics.Outline],
 * vertical sheen [Brush], and diagonal hairline border [Brush] across frames.
 */
fun Modifier.frostedGlass(
    shape: Shape,
    baseColor: Color,
    tintColor: Color,
    borderColor: Color,
    enabled: Boolean = true,
    fillAlpha: Float = 0.78f,
    tintAlpha: Float = 0.06f,
    borderAlpha: Float = 0.55f,
    borderWidth: Dp = 0.85.dp
): Modifier {
    if (!enabled) {
        return this
            .clip(shape)
            .drawWithCache {
                val outline = shape.createOutline(size, layoutDirection, this)
                val stroke = Stroke(width = 1.dp.toPx())
                onDrawWithContent {
                    drawOutline(outline = outline, color = baseColor)
                    drawContent()
                    drawOutline(outline = outline, color = borderColor, style = stroke)
                }
            }
    }

    val isDarkBase = (baseColor.red * 0.299f + baseColor.green * 0.587f + baseColor.blue * 0.114f) < 0.5f
    val effectiveFillAlpha = if (isDarkBase) {
        fillAlpha.coerceIn(0.25f, 0.96f)
    } else {
        // Keep daylight glass crisp and legible over bright canvases and WebViews
        fillAlpha.coerceAtLeast(0.88f).coerceAtMost(0.98f)
    }

    val fillColor = baseColor.copy(alpha = effectiveFillAlpha)
    val topSheen = if (isDarkBase) Color.White.copy(alpha = 0.075f) else Color.White.copy(alpha = 0.26f)
    val midSheen = if (isDarkBase) {
        tintColor.copy(alpha = tintAlpha.coerceIn(0f, 0.22f))
    } else {
        tintColor.copy(alpha = (tintAlpha * 0.55f).coerceIn(0f, 0.07f))
    }
    val bottomSheen = if (isDarkBase) {
        Color.Black.copy(alpha = 0.12f)
    } else {
        // Delicate cool-slate bottom shade gives physical elevation instead of white-on-white glare
        Color(0xFF0F172A).copy(alpha = 0.035f)
    }
    val borderColors = if (isDarkBase) {
        listOf(
            Color.White.copy(alpha = (borderAlpha * 0.42f).coerceIn(0.08f, 0.40f)),
            tintColor.copy(alpha = (borderAlpha * 0.38f).coerceIn(0.08f, 0.42f)),
            borderColor.copy(alpha = (borderAlpha * 0.60f).coerceIn(0.12f, 0.65f))
        )
    } else {
        // Never start light-mode borders with white (which vanishes on white backgrounds)
        listOf(
            borderColor.copy(alpha = borderAlpha.coerceIn(0.52f, 0.84f)),
            tintColor.copy(alpha = (borderAlpha * 0.52f).coerceIn(0.26f, 0.62f)),
            Color(0xFF0F172A).copy(alpha = (borderAlpha * 0.26f).coerceIn(0.14f, 0.28f))
        )
    }

    return this
        .clip(shape)
        .drawWithCache {
            val outline = shape.createOutline(size, layoutDirection, this)
            val sheenBrush = Brush.verticalGradient(colors = listOf(topSheen, midSheen, bottomSheen))
            val borderBrush = Brush.linearGradient(colors = borderColors)
            val stroke = Stroke(width = borderWidth.toPx())
            onDrawWithContent {
                drawOutline(outline = outline, color = fillColor)
                drawOutline(outline = outline, brush = sheenBrush)
                drawContent()
                drawOutline(outline = outline, brush = borderBrush, style = stroke)
            }
        }
}

/**
 * Converts a Compose [Color] to an uppercase 6-digit `#RRGGBB` hex string.
 */
fun Color.toHexString(): String {
    val rgb = toArgb() and 0x00FFFFFF
    return String.format("#%06X", rgb)
}

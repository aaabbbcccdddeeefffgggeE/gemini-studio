package com.example.ui.components

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/**
 * Draws the signature two 4-pointed Gemini sparkle stars with a vibrant blue-cyan-violet gradient.
 */
@Composable
fun GeminiTwoStarsIcon(
    modifier: Modifier = Modifier,
    size: Dp = 28.dp
) {
    Canvas(modifier = modifier.size(size)) {
        val w = this.size.width
        val h = this.size.height

        val gradient = Brush.linearGradient(
            colors = listOf(
                Color(0xFF4285F4),
                Color(0xFF38BDF8),
                Color(0xFFA78BFA)
            ),
            start = Offset(0f, 0f),
            end = Offset(w, h)
        )

        fun drawFourPointStar(cx: Float, cy: Float, outerR: Float, innerRatio: Float = 0.24f) {
            val inner = outerR * innerRatio
            val path = Path().apply {
                moveTo(cx, cy - outerR)
                quadraticTo(cx + inner * 0.45f, cy - inner * 0.45f, cx + outerR, cy)
                quadraticTo(cx + inner * 0.45f, cy + inner * 0.45f, cx, cy + outerR)
                quadraticTo(cx - inner * 0.45f, cy + inner * 0.45f, cx - outerR, cy)
                quadraticTo(cx - inner * 0.45f, cy - inner * 0.45f, cx, cy - outerR)
                close()
            }
            drawPath(path = path, brush = gradient)
        }

        // Large primary star (bottom-left center)
        drawFourPointStar(
            cx = w * 0.42f,
            cy = h * 0.56f,
            outerR = w * 0.39f
        )

        // Smaller secondary star (top-right)
        drawFourPointStar(
            cx = w * 0.78f,
            cy = h * 0.24f,
            outerR = w * 0.19f
        )
    }
}

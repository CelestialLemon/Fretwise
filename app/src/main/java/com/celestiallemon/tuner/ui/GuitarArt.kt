package com.celestiallemon.tuner.ui

import androidx.compose.foundation.Canvas
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.vector.PathParser

private val Ink = Color(0xFF251B20)
private val Cream = Color(0xFFFFF2CB)
private val Body = PathParser().parsePathString(
    "M-10 -54 C-29 -51 -19 -92 -35 -89 C-51 -86 -53 -55 -48 -34 " +
        "C-39 4 -81 17 -58 60 C-42 88 29 87 52 65 C82 36 40 3 46 -20 " +
        "C52 -42 50 -63 40 -64 C30 -65 34 -38 14 -40 L-10 -54 Z",
).toPath()
private val Guard = PathParser().parsePathString(
    "M-13 -45 Q-40 -52 -35 -79 C-50 -63 -36 -35 -36 -24 " +
        "C-36 -12 -19 -8 -19 4 L-18 25 L14 25 Q24 24 42 51 " +
        "Q66 45 38 4 Q30 -10 42 -48 Q35 -31 13 -34 Z",
).toPath()
private val Pick = PathParser().parsePathString(
    "M1 9 C1 -1 31 -1 31 9 C31 17 21 31 16 31 C11 31 1 17 1 9Z",
).toPath()

@Composable
fun PickMark(modifier: Modifier) {
    Canvas(modifier) {
        scale(size.width / 32, pivot = Offset.Zero) {
            rotate(15f, Offset(16f, 16f)) {
                drawPath(Pick, Palette.Brass)
                for (i in 0..2) drawRoundRect(
                    Palette.Background, Offset(9f, 7f + 5 * i), Size(15f - i * 4, 2.5f), CornerRadius(1f),
                )
            }
        }
    }
}

/** A two-colour concert poster. Anchor the instrument to the trailing edge as the card grows. */
@Composable
fun GuitarPoster(modifier: Modifier) {
    Canvas(modifier) {
        drawRect(Brush.linearGradient(listOf(Color(0xFFFFBC79), Color(0xFFFF8E56), Color(0xFFFA6745))))
        val unit = minOf(size.width / 350f, size.height / 166f)
        translate(size.width - 96 * unit, size.height - 48 * unit) {
            scale(unit, pivot = Offset.Zero) {
                for (i in 0..8) drawCircle(Cream.copy(alpha = .38f), 80f + i * 6, Offset(32f, 0f), style = Stroke(1.25f))
                drawCircle(Cream.copy(alpha = .5f), 73f, Offset(32f, 0f))
                sparkle(-64f, -76f, 9f)
                sparkle(-45f, -90f, 4f)
                sparkle(69f, -28f, 8f)
                rotate(34f, Offset.Zero) { electricGuitar() }
            }
        }
    }
}

private fun DrawScope.sparkle(x: Float, y: Float, r: Float) {
    val star = Path().apply {
        moveTo(x, y - r)
        quadraticTo(x, y, x + r * .8f, y)
        quadraticTo(x, y, x, y + r)
        quadraticTo(x, y, x - r * .8f, y)
        quadraticTo(x, y, x, y - r)
    }
    drawPath(star, Cream)
}

private fun DrawScope.electricGuitar() {
    translate(5f, 5f) { drawPath(Body, Color(0xFF93292B)) }
    drawPath(Body, Brush.linearGradient(listOf(Color(0xFFFE523B), Color(0xFFA51329)), Offset(-48f, -30f), Offset(36f, 62f)))
    drawPath(Body, Ink, style = Stroke(2.5f))
    drawPath(Guard, Cream)
    drawPath(Guard, Ink, style = Stroke(1.5f))
    drawRoundRect(Ink, Offset(-12f, -260f), Size(24f, 233f), CornerRadius(2f))
    for (i in 0..15) {
        val y = -32f - i * 8f - i * i * .22f
        drawLine(Color(0xFFCE8A5B), Offset(-11f, y), Offset(11f, y), 1.2f)
        if (i % 2 == 0) drawCircle(Cream, 1.7f, Offset(0f, y - 4))
    }
    for (i in 0..2) {
        translate(0f, -20f + 16 * i) {
            rotate(if (i == 2) -12f else 0f, Offset.Zero) {
                drawRoundRect(Ink, Offset(-15f, -4f), Size(30f, 8f), CornerRadius(4f))
                for (j in 0..5) drawCircle(Cream, 1.15f, Offset(-10f + j * 4, 0f))
            }
        }
        drawCircle(Ink, 4.3f, Offset(24f + i * 7, 8f + i * 13))
        drawCircle(Color(0xFFF7BF72), 2.6f, Offset(24f + i * 7, 8f + i * 13))
    }
    drawRect(Ink, Offset(-15f, 23f), Size(30f, 15f))
    for (i in 0..5) {
        val x = i * 3.75f - 9.375f
        drawLine(Cream.copy(alpha = .78f), Offset(x, 32f), Offset(x * .72f, -260f), .73f)
        drawRect(Cream, Offset(x - 1.25f, 30f), Size(2.5f, 5f))
    }
    rotate(-35f, Offset(22f, 52f)) {
        drawRoundRect(Ink, Offset(16f, 39f), Size(12f, 26f), CornerRadius(6f))
        drawCircle(Cream, 3.5f, Offset(22f, 48f))
    }
}

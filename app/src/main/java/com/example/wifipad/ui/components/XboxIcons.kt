package com.example.wifipad.ui.components

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.example.wifipad.haptic.HapticController

private val GuideSphereLight = Color(0xFF7BE07B)
private val GuideSphereDark = Color(0xFF0E6E0E)

/**
 * Xbox 中央 Guide 键（西瓜键）。
 *
 * 真正的按键：按下去会走 [GamepadState.press] → 协议 flags 的 Guide 位，
 * PC 端再映射成 XUSB_GAMEPAD_GUIDE / DS4 的 PS 键，不是装饰图案。
 */
@Composable
fun GuideKey(
    pressed: Boolean,
    haptic: HapticController,
    onPress: (Boolean) -> Unit,
    diameter: Dp
) {
    val scale by animateFloatAsState(if (pressed) 0.92f else 1f, label = "guide")
    val glow by animateFloatAsState(if (pressed) 1f else 0f, label = "guideGlow")

    Box(
        modifier = Modifier
            .size(diameter)
            .graphicsLayer {
                scaleX = scale
                scaleY = scale
            }
            .clip(CircleShape)
            .background(Color.Black.copy(alpha = 0.45f), CircleShape)
            .border(
                width = (1.2f + glow * 1.6f).dp,
                color = Color.White.copy(alpha = 0.18f + 0.5f * glow),
                shape = CircleShape
            )
            .pressGesture(haptic, heavy = true, onPress),
        contentAlignment = Alignment.Center
    ) {
        Canvas(Modifier.fillMaxSize()) {
            val r = size.minDimension / 2f
            val c = Offset(size.width / 2f, size.height / 2f)

            // 球体：左上高光 → 右下深绿
            drawCircle(
                brush = Brush.radialGradient(
                    colors = listOf(GuideSphereLight, GuideSphereDark),
                    center = Offset(c.x - r * 0.32f, c.y - r * 0.36f),
                    radius = r * 1.5f
                ),
                radius = r * 0.86f,
                center = c
            )
            // 描边 + 按下时的高光
            drawCircle(
                color = Color.White.copy(alpha = 0.22f + 0.45f * glow),
                radius = r * 0.86f,
                center = c,
                style = Stroke(width = r * 0.05f)
            )
            if (glow > 0.01f) {
                drawCircle(
                    color = Color.White.copy(alpha = 0.10f * glow),
                    radius = r * 0.96f,
                    center = c
                )
            }

            // Xbox 标志：两只张开的「翅膀」组成 X
            val sw = r * 0.13f
            val half = r * 0.40f
            drawLine(
                color = Color.White.copy(alpha = 0.94f),
                start = Offset(c.x - half, c.y - half * 0.92f),
                end = Offset(c.x + half, c.y + half * 0.92f),
                strokeWidth = sw,
                cap = StrokeCap.Round
            )
            drawLine(
                color = Color.White.copy(alpha = 0.94f),
                start = Offset(c.x + half, c.y - half * 0.92f),
                end = Offset(c.x - half, c.y + half * 0.92f),
                strokeWidth = sw,
                cap = StrokeCap.Round
            )
        }
    }
}

/** VIEW 键：Xbox 风格的双重方框图标 */
@Composable
fun ViewKey(
    pressed: Boolean,
    haptic: HapticController,
    isDark: Boolean,
    onPress: (Boolean) -> Unit,
    width: Dp = 52.dp,
    height: Dp = 36.dp
) = SystemKey(pressed, haptic, isDark, onPress, width, height) { color ->
    val w = size.width
    val h = size.height
    val boxW = w * 0.42f
    val boxH = h * 0.46f
    val sw = (w * 0.075f).coerceAtLeast(1.6f)
    // 后框
    drawRoundRect(
        color = color,
        topLeft = Offset(w * 0.30f, h * 0.20f),
        size = androidx.compose.ui.geometry.Size(boxW, boxH),
        cornerRadius = androidx.compose.ui.geometry.CornerRadius(w * 0.07f),
        style = Stroke(width = sw)
    )
    // 前框
    drawRoundRect(
        color = color,
        topLeft = Offset(w * 0.20f, h * 0.34f),
        size = androidx.compose.ui.geometry.Size(boxW, boxH),
        cornerRadius = androidx.compose.ui.geometry.CornerRadius(w * 0.07f),
        style = Stroke(width = sw)
    )
}

/** MENU 键：Xbox 风格的三横线图标 */
@Composable
fun MenuKey(
    pressed: Boolean,
    haptic: HapticController,
    isDark: Boolean,
    onPress: (Boolean) -> Unit,
    width: Dp = 52.dp,
    height: Dp = 36.dp
) = SystemKey(pressed, haptic, isDark, onPress, width, height) { color ->
    val w = size.width
    val h = size.height
    val sw = (w * 0.085f).coerceAtLeast(1.8f)
    val left = w * 0.26f
    val right = w * 0.74f
    listOf(0.34f, 0.50f, 0.66f).forEach { fy ->
        drawLine(
            color = color,
            start = Offset(left, h * fy),
            end = Offset(right, h * fy),
            strokeWidth = sw,
            cap = StrokeCap.Round
        )
    }
}

/** VIEW / MENU 共用的胶囊底座 */
@Composable
private fun SystemKey(
    pressed: Boolean,
    haptic: HapticController,
    isDark: Boolean,
    onPress: (Boolean) -> Unit,
    width: Dp,
    height: Dp,
    icon: DrawScope.(Color) -> Unit
) {
    val scale by animateFloatAsState(if (pressed) 0.90f else 1f, label = "sysKey")
    val fill = if (isDark) {
        Color.White.copy(alpha = if (pressed) 0.26f else 0.09f)
    } else {
        Color.Black.copy(alpha = if (pressed) 0.20f else 0.06f)
    }
    val border = if (isDark) {
        Color.White.copy(alpha = if (pressed) 0.85f else 0.26f)
    } else {
        Color.Black.copy(alpha = if (pressed) 0.75f else 0.22f)
    }
    val shape = RoundedCornerShape(height * 0.42f)

    Box(
        modifier = Modifier
            .size(width = width, height = height)
            .graphicsLayer {
                scaleX = scale
                scaleY = scale
            }
            .clip(shape)
            .background(fill, shape)
            .border(1.1.dp, border, shape)
            .pressGesture(haptic, heavy = false, onPress),
        contentAlignment = Alignment.Center
    ) {
        Canvas(Modifier.fillMaxSize()) {
            icon(
                if (isDark) Color.White.copy(alpha = 0.86f)
                else Color.Black.copy(alpha = 0.78f)
            )
        }
    }
}

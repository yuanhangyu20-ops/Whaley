package com.example.wifipad.ui.components

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.wifipad.haptic.HapticController
import com.example.wifipad.ui.Btn
import com.example.wifipad.ui.GamepadState
import kotlin.math.min

private val XboxGreen = Color(0xFF4CAF50)
private val XboxRed = Color(0xFFF44336)
private val XboxBlue = Color(0xFF2196F3)
private val XboxYellow = Color(0xFFFFC107)
private val EditAccent = Color(0xFF1E94FD)

/**
 * Xbox 无线手柄风格的虚拟手柄。
 *
 * ```
 * [LT][LB]        (X)        [RB][RT]
 *              [▣] [≡]
 *  L-Stick                    Y
 *                          X     B
 *                              A
 *  D-Pad                      R-Stick
 * ```
 *
 * 所有按键的位置与大小来自 [layout]（归一化坐标），
 * 编辑模式下每个按键变成可拖拽的占位块，不产生任何输入。
 */
@Composable
fun XboxGamepad(
    state: GamepadState,
    haptic: HapticController,
    isDark: Boolean,
    layout: Map<PadKey, KeyBox>,
    editMode: Boolean = false,
    selected: PadKey? = null,
    onSelect: (PadKey) -> Unit = {},
    onMove: (PadKey, Float, Float) -> Unit = { _, _, _ -> },
    modifier: Modifier = Modifier
) {
    BoxWithConstraints(modifier = modifier.fillMaxSize()) {
        val density = LocalDensity.current
        val wPx = with(density) { maxWidth.toPx() }
        val hPx = with(density) { maxHeight.toPx() }

        // ── 设计坐标系：2100 × 900 的「手柄画布」──────────────
        // 位置与尺寸都写在这套坐标里，再按**统一比例**缩放到屏幕并居中。
        // 若像以前那样「宽按宽、高按高」映射，2.2:1 这类宽屏上 ABXY 菱形
        // 会被横向拉扁、摇杆环会被顶出屏幕下沿。
        val ds = min(wPx / GamepadLayout.DESIGN_W, hPx / GamepadLayout.DESIGN_H)
        val originX = (wPx - GamepadLayout.DESIGN_W * ds) / 2f
        val originY = (hPx - GamepadLayout.DESIGN_H * ds) / 2f
        val stepX = GamepadLayout.DESIGN_W * ds
        val stepY = GamepadLayout.DESIGN_H * ds
        fun du(v: Float): Dp = with(density) { (v * ds).toDp() }

        // ── 基准尺寸（设计单位 → 实际像素）──
        val faceSize = du(GamepadLayout.SZ_FACE)
        val stickSize = du(GamepadLayout.SZ_STICK)
        val dpadSize = du(GamepadLayout.SZ_DPAD)
        val trigW = du(GamepadLayout.SZ_TRIG_W)
        val trigH = du(GamepadLayout.SZ_TRIG_H)
        val shW = du(GamepadLayout.SZ_SHOULDER_W)
        val shH = du(GamepadLayout.SZ_SHOULDER_H)
        val sysW = du(GamepadLayout.SZ_SYS_W)
        val sysH = du(GamepadLayout.SZ_SYS_H)
        val guideSize = du(GamepadLayout.SZ_GUIDE)

        fun box(key: PadKey): KeyBox = layout[key] ?: GamepadLayout.default.getValue(key)

        fun slotModifier(
            key: PadKey,
            w: Dp,
            h: Dp
        ): Modifier {
            val b = box(key)
            val cx = originX + b.cx * stepX
            val cy = originY + b.cy * stepY
            return Modifier
                .offset(
                    x = with(density) { (cx - w.toPx() / 2f).toDp() },
                    y = with(density) { (cy - h.toPx() / 2f).toDp() }
                )
                .size(w, h)
                .graphicsLayer { rotationZ = b.rot }
                // 编辑模式：按下即选中，移动即拖动。
                // 原先拆成 detectDragGestures + detectTapGestures 两个 pointerInput，
                // 两者会抢同一个 down 事件（tap 先 consume），导致「点得到、拖不动」。
                // 这里用单个手势循环同时覆盖「点选」和「拖动」。
                .pointerInput(editMode, key) {
                    if (!editMode) return@pointerInput
                    awaitEachGesture {
                        val down = awaitFirstDown(requireUnconsumed = false)
                        down.consume()
                        onSelect(key)
                        while (true) {
                            val event = awaitPointerEvent()
                            val change = event.changes.firstOrNull { it.id == down.id } ?: break
                            if (!change.pressed) {
                                change.consume()
                                break
                            }
                            val dx = change.position.x - change.previousPosition.x
                            val dy = change.position.y - change.previousPosition.y
                            if (dx != 0f || dy != 0f) {
                                change.consume()
                                onMove(key, dx / stepX, dy / stepY)
                            }
                        }
                    }
                }
        }

        // ── 扳机 / 肩键 ──
        Slot(PadKey.LT, box(PadKey.LT), trigW, trigH, ::slotModifier, editMode, selected, "LT") {
            TriggerKey(
                label = "LT",
                pressed = state.isDown(Btn.LT),
                haptic = haptic,
                isDark = isDark,
                width = trigW * box(PadKey.LT).scale,
                height = trigH * box(PadKey.LT).scale,
                onPress = { down ->
                    state.updateLTrigger(if (down) 1f else 0f)
                    toggle(state, Btn.LT, down)
                }
            )
        }
        Slot(PadKey.LB, box(PadKey.LB), shW, shH, ::slotModifier, editMode, selected, "LB") {
            ShoulderKey(
                label = "LB",
                pressed = state.isDown(Btn.LB),
                haptic = haptic,
                isDark = isDark,
                width = shW * box(PadKey.LB).scale,
                height = shH * box(PadKey.LB).scale,
                onPress = { down -> toggle(state, Btn.LB, down) }
            )
        }
        Slot(PadKey.RB, box(PadKey.RB), shW, shH, ::slotModifier, editMode, selected, "RB") {
            ShoulderKey(
                label = "RB",
                pressed = state.isDown(Btn.RB),
                haptic = haptic,
                isDark = isDark,
                width = shW * box(PadKey.RB).scale,
                height = shH * box(PadKey.RB).scale,
                onPress = { down -> toggle(state, Btn.RB, down) }
            )
        }
        Slot(PadKey.RT, box(PadKey.RT), trigW, trigH, ::slotModifier, editMode, selected, "RT") {
            TriggerKey(
                label = "RT",
                pressed = state.isDown(Btn.RT),
                haptic = haptic,
                isDark = isDark,
                width = trigW * box(PadKey.RT).scale,
                height = trigH * box(PadKey.RT).scale,
                onPress = { down ->
                    state.updateRTrigger(if (down) 1f else 0f)
                    toggle(state, Btn.RT, down)
                }
            )
        }

        // ── 左摇杆 ──
        Slot(PadKey.LSTICK, box(PadKey.LSTICK), stickSize, stickSize, ::slotModifier, editMode, selected, "左摇杆") {
            Joystick(
                value = Offset(state.stickX, state.stickY),
                onChange = { v -> state.setStick(v.x, v.y) },
                onL3 = {
                    haptic.press()
                    pulseButton(state, Btn.L3)
                },
                haptic = haptic,
                isDark = isDark,
                label = "L-Stick",
                diameter = stickSize * box(PadKey.LSTICK).scale
            )
        }

        // ── 十字键 ──
        Slot(PadKey.DPAD, box(PadKey.DPAD), dpadSize, dpadSize, ::slotModifier, editMode, selected, "十字键") {
            DPad(
                pressedDir = listOf(
                    Btn.DPAD_UP, Btn.DPAD_DOWN, Btn.DPAD_LEFT, Btn.DPAD_RIGHT
                ).firstOrNull { state.isDown(it) },
                onDirDown = { dir -> state.press(dir) },
                onDirUp = {
                    state.release(Btn.DPAD_UP)
                    state.release(Btn.DPAD_DOWN)
                    state.release(Btn.DPAD_LEFT)
                    state.release(Btn.DPAD_RIGHT)
                },
                haptic = haptic,
                isDark = isDark,
                diameter = dpadSize * box(PadKey.DPAD).scale
            )
        }

        // ── ABXY ──
        FaceKeySlot(PadKey.Y, "Y", XboxYellow, Btn.Y, faceSize, state, haptic, ::box, ::slotModifier, editMode, selected)
        FaceKeySlot(PadKey.X, "X", XboxBlue, Btn.X, faceSize, state, haptic, ::box, ::slotModifier, editMode, selected)
        FaceKeySlot(PadKey.B, "B", XboxRed, Btn.B, faceSize, state, haptic, ::box, ::slotModifier, editMode, selected)
        FaceKeySlot(PadKey.A, "A", XboxGreen, Btn.A, faceSize, state, haptic, ::box, ::slotModifier, editMode, selected)

        // ── 右摇杆 ──
        Slot(PadKey.RSTICK, box(PadKey.RSTICK), stickSize, stickSize, ::slotModifier, editMode, selected, "右摇杆") {
            Joystick(
                value = Offset(state.rStickX, state.rStickY),
                onChange = { v -> state.setRightStick(v.x, v.y) },
                onL3 = {
                    haptic.press()
                    pulseButton(state, Btn.R3)
                },
                haptic = haptic,
                isDark = isDark,
                label = "R-Stick",
                diameter = stickSize * box(PadKey.RSTICK).scale
            )
        }

        // ── 中央：VIEW / Guide / MENU ──
        Slot(PadKey.VIEW, box(PadKey.VIEW), sysW, sysH, ::slotModifier, editMode, selected, "VIEW") {
            ViewKey(
                pressed = state.isDown(Btn.VIEW),
                haptic = haptic,
                isDark = isDark,
                width = sysW * box(PadKey.VIEW).scale,
                height = sysH * box(PadKey.VIEW).scale,
                onPress = { down -> toggle(state, Btn.VIEW, down) }
            )
        }
        Slot(PadKey.GUIDE, box(PadKey.GUIDE), guideSize, guideSize, ::slotModifier, editMode, selected, "Guide") {
            GuideKey(
                pressed = state.isDown(Btn.GUIDE),
                haptic = haptic,
                diameter = guideSize * box(PadKey.GUIDE).scale,
                onPress = { down ->
                    if (down) {
                        haptic.press()
                        state.press(Btn.GUIDE)
                    } else {
                        state.release(Btn.GUIDE)
                    }
                }
            )
        }
        Slot(PadKey.MENU, box(PadKey.MENU), sysW, sysH, ::slotModifier, editMode, selected, "MENU") {
            MenuKey(
                pressed = state.isDown(Btn.MENU),
                haptic = haptic,
                isDark = isDark,
                width = sysW * box(PadKey.MENU).scale,
                height = sysH * box(PadKey.MENU).scale,
                onPress = { down -> toggle(state, Btn.MENU, down) }
            )
        }
    }
}

/** 单个键位容器：编辑模式下替换成可拖拽占位块 */
@Composable
private fun Slot(
    key: PadKey,
    box: KeyBox,
    baseW: Dp,
    baseH: Dp,
    slotModifier: (PadKey, Dp, Dp) -> Modifier,
    editMode: Boolean,
    selected: PadKey?,
    label: String,
    content: @Composable () -> Unit
) {
    Box(modifier = slotModifier(key, baseW * box.scale, baseH * box.scale)) {
        if (editMode) {
            EditChip(label = label, selected = selected == key)
        } else {
            content()
        }
    }
}

@Composable
private fun FaceKeySlot(
    key: PadKey,
    label: String,
    color: Color,
    btnId: Int,
    faceSize: Dp,
    state: GamepadState,
    haptic: HapticController,
    box: (PadKey) -> KeyBox,
    slotModifier: (PadKey, Dp, Dp) -> Modifier,
    editMode: Boolean,
    selected: PadKey?
) {
    val size = faceSize * box(key).scale
    Box(modifier = slotModifier(key, size, size)) {
        if (editMode) {
            EditChip(label = label, selected = selected == key)
        } else {
            XboxKey(
                label = label,
                color = color,
                pressed = state.isDown(btnId),
                haptic = haptic,
                keySize = size,
                onPress = { down -> toggle(state, btnId, down) }
            )
        }
    }
}

/** 编辑模式下的占位块：虚线框 + 名称，按下不产生任何输入 */
@Composable
private fun EditChip(label: String, selected: Boolean) {
    Box(
        modifier = Modifier
            .fillMaxSize()
            .clip(RoundedCornerShape(12.dp))
            .background(
                if (selected) EditAccent.copy(alpha = 0.22f)
                else Color.White.copy(alpha = 0.06f)
            ),
        contentAlignment = Alignment.Center
    ) {
        Canvas(Modifier.fillMaxSize()) {
            val stroke = if (selected) 2.4.dp.toPx() else 1.4.dp.toPx()
            drawRoundRect(
                color = if (selected) EditAccent else Color.White.copy(alpha = 0.38f),
                cornerRadius = CornerRadius(12.dp.toPx()),
                style = Stroke(
                    width = stroke,
                    pathEffect = PathEffect.dashPathEffect(floatArrayOf(10f, 8f))
                )
            )
        }
        Text(
            text = label,
            color = if (selected) EditAccent else Color.White.copy(alpha = 0.62f),
            fontSize = 11.sp,
            fontWeight = FontWeight.Bold
        )
    }
}

private fun toggle(state: GamepadState, id: Int, down: Boolean) {
    if (down) state.press(id) else state.release(id)
}

/** 摇杆下压：短脉冲（约 90ms）后自动释放，模拟实体 L3/R3 点按 */
private fun pulseButton(state: GamepadState, id: Int) {
    state.press(id)
    android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
        state.release(id)
    }, 90L)
}

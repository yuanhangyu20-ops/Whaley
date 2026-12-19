package com.example.wifipad.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.setValue
import com.example.wifipad.net.Protocol
import java.util.concurrent.atomic.AtomicInteger

/**
 * 按键 ID 常量（与 UDP 协议位一一对应）。
 */
object Btn {
    const val A = 1
    const val B = 2
    const val X = 3
    const val Y = 4
    const val DPAD_UP = 5
    const val DPAD_DOWN = 6
    const val DPAD_LEFT = 7
    const val DPAD_RIGHT = 8
    const val LT = 9
    const val RT = 10
    const val LB = 11
    const val RB = 12
    const val L3 = 13
    const val R3 = 14
    const val VIEW = 15
    const val MENU = 16
    /** Guide（Xbox 西瓜键 / PS 键）：不占 16 位按键掩码，单独走 flags */
    const val GUIDE = 17

    val names: Map<Int, String> = mapOf(
        A to "A", B to "B", X to "X", Y to "Y",
        DPAD_UP to "UP", DPAD_DOWN to "DOWN",
        DPAD_LEFT to "LEFT", DPAD_RIGHT to "RIGHT",
        LT to "LT", RT to "RT", LB to "LB", RB to "RB",
        L3 to "L3", R3 to "R3", VIEW to "VIEW", MENU to "MENU",
        GUIDE to "GUIDE"
    )

    fun protocolBit(id: Int): Int = when (id) {
        A -> Protocol.B_A
        B -> Protocol.B_B
        X -> Protocol.B_X
        Y -> Protocol.B_Y
        DPAD_UP -> Protocol.B_UP
        DPAD_DOWN -> Protocol.B_DOWN
        DPAD_LEFT -> Protocol.B_LEFT
        DPAD_RIGHT -> Protocol.B_RIGHT
        LT -> Protocol.B_LT
        RT -> Protocol.B_RT
        LB -> Protocol.B_LB
        RB -> Protocol.B_RB
        L3 -> Protocol.B_L3
        R3 -> Protocol.B_R3
        VIEW -> Protocol.B_VIEW
        MENU -> Protocol.B_MENU
        else -> 0
    }
}

/**
 * 虚拟手柄运行时状态。
 *
 * Compose 状态用于 UI 渲染；
 * 另维护线程安全快照（AtomicInteger 位掩码 + @Volatile 数值）供 60Hz UDP 线程读取。
 */
class GamepadState {

    // ── 左摇杆 ──
    var stickX by mutableFloatStateOf(0f)
        private set
    var stickY by mutableFloatStateOf(0f)
        private set

    // ── 右摇杆（实体）──
    var rStickX by mutableFloatStateOf(0f)
        private set
    var rStickY by mutableFloatStateOf(0f)
        private set

    var lTrigger by mutableFloatStateOf(0f)
        private set
    var rTrigger by mutableFloatStateOf(0f)
        private set

    private val pressed = mutableStateListOf<Int>()

    // ── 网络线程安全快照 ──
    private val buttonMask = AtomicInteger(0)

    @Volatile
    var netStickX = 0f
        private set

    @Volatile
    var netStickY = 0f
        private set

    @Volatile
    var netRStickX = 0f
        private set

    @Volatile
    var netRStickY = 0f
        private set

    @Volatile
    var netLTrigger = 0f
        private set

    @Volatile
    var netRTrigger = 0f
        private set

    /** Guide 键状态（网络线程读） */
    @Volatile
    var netGuide = false
        private set

    /**
     * 布局编辑模式锁：锁住时任何按键/摇杆/扳机都不会生效，
     * 保证拖动按键时不会把输入发给游戏。
     *
     * 加锁时会主动清空所有按下状态，避免进入编辑前正按着的键卡住。
     */
    @Volatile
    var locked: Boolean = false
        set(value) {
            field = value
            if (!value) return
            pressed.clear()
            buttonMask.set(0)
            netGuide = false
            stickX = 0f
            stickY = 0f
            netStickX = 0f
            netStickY = 0f
            rStickX = 0f
            rStickY = 0f
            netRStickX = 0f
            netRStickY = 0f
            lTrigger = 0f
            rTrigger = 0f
            netLTrigger = 0f
            netRTrigger = 0f
        }

    fun setStick(x: Float, y: Float) {
        if (locked) return
        stickX = x
        stickY = y
        netStickX = x
        netStickY = y
    }

    fun setRightStick(x: Float, y: Float) {
        if (locked) return
        rStickX = x
        rStickY = y
        netRStickX = x
        netRStickY = y
    }

    fun updateLTrigger(value: Float) {
        if (locked) return
        lTrigger = value
        netLTrigger = value
    }

    fun updateRTrigger(value: Float) {
        if (locked) return
        rTrigger = value
        netRTrigger = value
    }

    fun press(id: Int) {
        if (locked) return
        if (!pressed.contains(id)) pressed.add(id)
        if (id == Btn.GUIDE) {
            netGuide = true
            return
        }
        val bit = Btn.protocolBit(id)
        buttonMask.updateAndGet { current -> current or bit }
    }

    fun release(id: Int) {
        // 注意：release 不因 locked 提前返回，避免锁定时残留按下状态
        pressed.remove(id)
        if (id == Btn.GUIDE) {
            netGuide = false
            return
        }
        val bit = Btn.protocolBit(id)
        buttonMask.updateAndGet { current -> current and bit.inv() }
    }

    fun isDown(id: Int): Boolean = pressed.contains(id)

    fun pressedIds(): List<Int> = pressed.toList()

    fun pressedLabels(): String =
        pressed.map { Btn.names[it] ?: it.toString() }.joinToString(", ")

    /** 当前按键位掩码（供网络层读取） */
    fun currentButtonMask(): Int = buttonMask.get()
}

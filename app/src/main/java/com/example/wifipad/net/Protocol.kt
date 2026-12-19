package com.example.wifipad.net

import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * WifiPad 二进制协议（v2）
 *
 * 定长 36 字节，小端序；按钮字段扩展到 LB/RB/L3/R3：
 * ```
 * offset size field
 * 0      2    magic     "WP"
 * 2      1    version   2
 * 3      1    flags     bit0: 旧版按键模式 (0=Xbox 直接映射, 1=Switch 交叉映射)
 *                       bit1: 体感数据有效 (1=开, 0=关，此时 gx..az 恒为 0)
 *                       bit2: 体感字段已是 DSU 约定值（原样透传）
 *                       bit3-4: 输出模式 1=Xbox 360 2=PS4 3=Switch
 *                       bit5: Guide 键按下（Xbox 西瓜键 / PS 键）
 * 4      4    seq       包序号（u32，自增）
 * 8      8    timestamp 手机 uptime（ms，u64）
 * 16     2    buttons   按键位掩码（u16）：
 *                        A=bit0  B=bit1  X=bit2  Y=bit3
 *                        UP=bit4 DOWN=bit5 LEFT=bit6 RIGHT=bit7
 *                        LT=bit8 RT=bit9 LB=bit10 RB=bit11 L3=bit12 R3=bit13
 *                        VIEW=bit14  MENU=bit15
 * 18     1    lt        左扳机 0..255
 * 19     1    rt        右扳机 0..255
 * 20     1    lx        左摇杆 X  -127..127
 * 21     1    ly        左摇杆 Y  -127..127
 * 22     1    rx        右摇杆 X  -127..127
 * 23     1    ry        右摇杆 Y  -127..127
 * 24     2    gx        陀螺仪 X  0.01 rad/s
 * 26     2    gy
 * 28     2    gz
 * 30     2    ax        加速度 X  0.01 m/s^2
 * 32     2    ay
 * 34     2    az
 * 36     4    qx        相对姿态四元数（float32，相对于开始发送那一刻）
 * 40     4    qy        供 PC 端做姿态锚定，抑制 DSU 客户端的积分漂移
 * 44     4    qz
 * 48     4    qw
 * ```
 */
object Protocol {
    const val DEFAULT_PORT = 12345
    const val PACKET_SIZE = 52
    const val VERSION = 3

    // 按键位掩码
    const val B_A = 1 shl 0
    const val B_B = 1 shl 1
    const val B_X = 1 shl 2
    const val B_Y = 1 shl 3
    const val B_UP = 1 shl 4
    const val B_DOWN = 1 shl 5
    const val B_LEFT = 1 shl 6
    const val B_RIGHT = 1 shl 7
    const val B_LT = 1 shl 8
    const val B_RT = 1 shl 9
    const val B_LB = 1 shl 10
    const val B_RB = 1 shl 11
    const val B_L3 = 1 shl 12
    const val B_R3 = 1 shl 13
    const val B_VIEW = 1 shl 14
    const val B_MENU = 1 shl 15

    // flags 位
    /** 1 = Switch 模式（ABXY 交叉映射）；0 = Xbox 模式（一一对应） */
    const val FLAG_MODE_SWITCH = 1 shl 0
    /** 1 = 体感数据有效；0 = 体感关闭（传感器字段恒为 0） */
    const val FLAG_MOTION = 1 shl 1
    /**
     * 1 = 传感器字段已是 **DSU 约定**的最终值，PC 端必须原样透传。
     *
     * 置位时字段语义变为：
     *   gx/gy/gz  int16，单位 0.1 °/s，顺序 (X, -Z, Y)
     *   ax/ay/az  int16，单位 0.001 g，顺序 (-X, -Z, +Y)
     * 未置位时维持旧语义：0.01 rad/s、0.01 m/s²、手机原生轴向。
     */
    const val FLAG_MT_DSU = 1 shl 2

    // ── 输出模式（flags bit3-4）──
    /** 虚拟 Xbox 360 / XInput 手柄：Steam、原生 XInput 游戏 */
    const val MODE_XBOX = 1
    /** 虚拟 PS4（DualShock 4）：Steam、支持 DS4 图标的游戏 */
    const val MODE_PS4 = 2
    /** Switch 模式：虚拟 DS4 + ABXY 交叉映射 + Yuzu/DSU 体感 */
    const val MODE_SWITCH = 3
    /** 模式字段在 flags 中的起始位 */
    const val FLAG_MODE_SHIFT = 3
    /** Guide 键（西瓜键 / PS 键） */
    const val FLAG_GUIDE = 1 shl 5
}

/** 一帧完整的输入状态 */
data class GamepadPacket(
    val seq: Int,
    val timestampMs: Long,
    val buttons: Int,
    val lTrigger: Float,
    val rTrigger: Float,
    val lx: Float,
    val ly: Float,
    val rx: Float,
    val ry: Float,
    val gx: Float,
    val gy: Float,
    val gz: Float,
    val ax: Float,
    val ay: Float,
    val az: Float,
    /** 相对姿态四元数（相对于开始发送那一刻），用于姿态锚定 */
    val qx: Float = 0f,
    val qy: Float = 0f,
    val qz: Float = 0f,
    val qw: Float = 1f,
    /** true = Switch 模式（PC 端做 ABXY 交叉映射）*/
    val switchMode: Boolean = false,
    /** true = 本帧携带有效体感数据 */
    val motionEnabled: Boolean = true,
    /** 输出模式：Protocol.MODE_XBOX / MODE_PS4 / MODE_SWITCH */
    val outMode: Int = Protocol.MODE_SWITCH,
    /** Guide 键是否按下（不占按键位，单独走 flags）*/
    val guide: Boolean = false
) {
    fun encode(): ByteArray {
        val buf = ByteBuffer.allocate(Protocol.PACKET_SIZE).order(ByteOrder.LITTLE_ENDIAN)
        buf.put('W'.code.toByte())
        buf.put('P'.code.toByte())
        buf.put(Protocol.VERSION.toByte())
        var flags = 0
        val mode = if (outMode in 1..3) outMode
        else if (switchMode) Protocol.MODE_SWITCH else Protocol.MODE_PS4
        flags = flags or ((mode and 0x03) shl Protocol.FLAG_MODE_SHIFT)
        if (mode == Protocol.MODE_SWITCH) flags = flags or Protocol.FLAG_MODE_SWITCH
        if (guide) flags = flags or Protocol.FLAG_GUIDE
        if (motionEnabled) {
            flags = flags or Protocol.FLAG_MOTION
            // 采集端已完成 DSUController 的全部换算，PC 端只需透传
            flags = flags or Protocol.FLAG_MT_DSU
        }
        buf.put(flags.toByte())
        buf.putInt(seq)
        buf.putLong(timestampMs)
        buf.putShort(buttons.toShort())
        buf.put(q01(lTrigger))
        buf.put(q01(rTrigger))
        buf.put(qAxis(lx))
        buf.put(qAxis(ly))
        buf.put(qAxis(rx))
        buf.put(qAxis(ry))
        // 体感关闭时发送 0，避免 PC 端误判
        val motion = if (motionEnabled) 1f else 0f
        buf.putShort(qGyro(gx * motion))
        buf.putShort(qGyro(gy * motion))
        buf.putShort(qGyro(gz * motion))
        buf.putShort(qAccel(if (motionEnabled) ax else 0f))
        buf.putShort(qAccel(if (motionEnabled) ay else 0f))
        buf.putShort(qAccel(if (motionEnabled) az else 0f))
        // 姿态四元数（无体感时发单位四元数）
        if (motionEnabled) {
            buf.putFloat(qx)
            buf.putFloat(qy)
            buf.putFloat(qz)
            buf.putFloat(qw)
        } else {
            buf.putFloat(0f); buf.putFloat(0f); buf.putFloat(0f); buf.putFloat(1f)
        }
        return buf.array()
    }

    private fun q01(v: Float): Byte =
        (v.coerceIn(0f, 1f) * 255f).toInt().toByte()

    private fun qAxis(v: Float): Byte =
        (v.coerceIn(-1f, 1f) * 127f).toInt().toByte()

    /** 陀螺仪：deg/s × 10 = 0.1 °/s，量程 ±3276 °/s */
    private fun qGyro(v: Float): Short =
        (v * 10f).toInt().coerceIn(-32768, 32767).toShort()

    /** 加速度：g × 1000 = 0.001 g，量程 ±32.7 g */
    private fun qAccel(v: Float): Short =
        (v * 1000f).toInt().coerceIn(-32768, 32767).toShort()
}

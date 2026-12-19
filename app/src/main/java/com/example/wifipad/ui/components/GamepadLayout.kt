package com.example.wifipad.ui.components

import android.content.Context
import org.json.JSONObject

/**
 * 可自定义布局的按键节点。
 *
 * 每个节点保存归一化中心点 (cx, cy ∈ 0..1) 与尺寸倍率 scale，
 * 因此换到任何分辨率/比例的屏幕都能等比还原。
 */
enum class PadKey(val id: String, val label: String) {
    LT("LT", "LT"),
    LB("LB", "LB"),
    RB("RB", "RB"),
    RT("RT", "RT"),
    LSTICK("LS", "左摇杆"),
    DPAD("DP", "十字键"),
    Y("Y", "Y"),
    X("X", "X"),
    B("B", "B"),
    A("A", "A"),
    RSTICK("RS", "右摇杆"),
    VIEW("VW", "VIEW"),
    MENU("MN", "MENU"),
    GUIDE("GD", "Guide");

    companion object {
        fun fromId(id: String): PadKey? = entries.firstOrNull { it.id == id }
    }
}

/** 单个按键的位置、大小与旋转角度（归一化坐标 + 角度） */
data class KeyBox(
    val cx: Float,
    val cy: Float,
    val scale: Float = 1f,
    /** 绕自身中心旋转的角度（度），默认 0，方便斜着摆扳机/肩键 */
    val rot: Float = 0f
)

/**
 * 布局的默认值、读写与校验。
 *
 * 存储用 SharedPreferences 里的一个 JSON 字符串，
 * 解析失败/字段缺失一律回退默认值，绝不因脏数据闪退。
 */
object GamepadLayout {

    private const val PREFS = "wifipad_layout"
    private const val SP_KEY = "layout_v3"
    const val MIN_SCALE = 0.6f
    const val MAX_SCALE = 1.8f
    const val MAX_ROT = 60f

    // ── 设计坐标系（手柄画布）──────────────────────────────
    // 所有默认位置与尺寸都写在这套坐标里，渲染时按**统一比例**缩放到屏幕并居中。
    const val DESIGN_W = 2100f
    const val DESIGN_H = 900f

    // 各按键在设计坐标里的基准尺寸
    const val SZ_FACE = 136f          // ABXY
    const val SZ_STICK = 320f         // 左右摇杆
    const val SZ_DPAD = 306f          // 十字键
    const val SZ_TRIG_W = 260f        // LT / RT
    const val SZ_TRIG_H = 116f
    const val SZ_SHOULDER_W = 307f    // LB / RB
    const val SZ_SHOULDER_H = 109f
    const val SZ_SYS_W = 128f         // VIEW / MENU
    const val SZ_SYS_H = 90f
    const val SZ_GUIDE = 146f         // 中央 Xbox 球标

    /**
     * 横向握持下的默认布局（左右对称，贴近 Xbox 无线手柄）。
     *
     * 数值是「设计坐标 / DESIGN_W、DESIGN_H」后的比例，因此换机器时
     * 只需按统一比例缩放，ABXY 菱形不会被拉扁，摇杆环也不会顶出屏幕。
     */
    val default: Map<PadKey, KeyBox> = mapOf(
        // 顶部：LT / LB …… RB / RT
        PadKey.LT to KeyBox(150f / DESIGN_W, 54f / DESIGN_H),
        PadKey.LB to KeyBox(452f / DESIGN_W, 54f / DESIGN_H),
        PadKey.RB to KeyBox(1648f / DESIGN_W, 54f / DESIGN_H),
        PadKey.RT to KeyBox(1950f / DESIGN_W, 54f / DESIGN_H),

        // 左下：摇杆 + 十字
        PadKey.LSTICK to KeyBox(292f / DESIGN_W, 405f / DESIGN_H),
        PadKey.DPAD to KeyBox(300f / DESIGN_W, 742f / DESIGN_H),

        // 右侧 ABXY 菱形（间距 150，正菱形）
        PadKey.Y to KeyBox(1585f / DESIGN_W, 224f / DESIGN_H),
        PadKey.X to KeyBox(1435f / DESIGN_W, 374f / DESIGN_H),
        PadKey.B to KeyBox(1738f / DESIGN_W, 374f / DESIGN_H),
        PadKey.A to KeyBox(1586f / DESIGN_W, 524f / DESIGN_H),

        // 右下：右摇杆
        PadKey.RSTICK to KeyBox(1852f / DESIGN_W, 730f / DESIGN_H),

        // 中央：View（双框）— Guide（X 球标）— Menu（三横线）
        // View / Menu 比 Guide 略低，形成经典 Xbox 中央三键
        PadKey.VIEW to KeyBox(900f / DESIGN_W, 172f / DESIGN_H),
        PadKey.GUIDE to KeyBox(1050f / DESIGN_W, 128f / DESIGN_H),
        PadKey.MENU to KeyBox(1200f / DESIGN_W, 172f / DESIGN_H),
    )

    fun clampScale(s: Float): Float =
        if (s.isNaN()) 1f else s.coerceIn(MIN_SCALE, MAX_SCALE)

    fun clampRot(r: Float): Float =
        if (r.isNaN()) 0f else r.coerceIn(-MAX_ROT, MAX_ROT)

    /** 每个按键的大致半径（**设计单位**），用于拖动时防止互相盖住。 */
    fun radiusOf(key: PadKey, box: KeyBox): Float {
        val base = when (key) {
            PadKey.LSTICK, PadKey.RSTICK -> SZ_STICK / 2f
            PadKey.DPAD -> SZ_DPAD / 2f
            PadKey.Y, PadKey.X, PadKey.B, PadKey.A -> SZ_FACE / 2f
            PadKey.GUIDE -> SZ_GUIDE / 2f
            PadKey.VIEW, PadKey.MENU -> SZ_SYS_W / 2f
            PadKey.LT, PadKey.RT -> SZ_TRIG_W / 2f
            PadKey.LB, PadKey.RB -> SZ_SHOULDER_W / 2f
        }
        return base * box.scale
    }

    /**
     * 把 [key] 移到 (cx, cy) 会不会和别的按键重叠。
     * 阈值用 0.72 倍半径和，留出一点视觉间隙又不至于太严格。
     */
    fun overlaps(
        layout: Map<PadKey, KeyBox>,
        key: PadKey,
        cx: Float,
        cy: Float
    ): Boolean {
        val self = layout[key] ?: default.getValue(key)
        val r1 = radiusOf(key, self)
        for ((other, ob) in layout) {
            if (other == key) continue
            // 换成设计单位再比距离，否则宽高比会让判定变形
            val dx = (cx - ob.cx) * DESIGN_W
            val dy = (cy - ob.cy) * DESIGN_H
            val r2 = radiusOf(other, ob)
            if (dx * dx + dy * dy < (0.72f * (r1 + r2)) * (0.72f * (r1 + r2))) {
                return true
            }
        }
        return false
    }

    fun load(context: Context): Map<PadKey, KeyBox> {
        val raw = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(SP_KEY, null) ?: return default
        return try {
            val root = JSONObject(raw)
            val items = root.optJSONObject("items") ?: return default
            val out = HashMap<PadKey, KeyBox>(default)
            for (key in PadKey.entries) {
                val o = items.optJSONObject(key.id) ?: continue
                val cx = o.optDouble("x", default.getValue(key).cx.toDouble()).toFloat()
                val cy = o.optDouble("y", default.getValue(key).cy.toDouble()).toFloat()
                val sc = o.optDouble("s", 1.0).toFloat()
                val rt = o.optDouble("r", 0.0).toFloat()
                if (cx.isNaN() || cy.isNaN()) continue
                out[key] = KeyBox(
                    cx.coerceIn(0f, 1f),
                    cy.coerceIn(0f, 1f),
                    clampScale(sc),
                    clampRot(rt)
                )
            }
            out
        } catch (_: Throwable) {
            default
        }
    }

    fun save(context: Context, layout: Map<PadKey, KeyBox>) {
        try {
            val items = JSONObject()
            for ((key, box) in layout) {
                items.put(
                    key.id,
                    JSONObject()
                        .put("x", box.cx.toDouble())
                        .put("y", box.cy.toDouble())
                        .put("s", box.scale.toDouble())
                        .put("r", box.rot.toDouble())
                )
            }
            val root = JSONObject().put("version", 1).put("items", items)
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit().putString(SP_KEY, root.toString()).apply()
        } catch (_: Throwable) {
            // 存不进去也不影响当前这局的操作用
        }
    }

    fun clear(context: Context) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().remove(SP_KEY).apply()
    }
}

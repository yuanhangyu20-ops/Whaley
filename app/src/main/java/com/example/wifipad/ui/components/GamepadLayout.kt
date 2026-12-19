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
    private const val SP_KEY = "layout_v1"
    const val MIN_SCALE = 0.6f
    const val MAX_SCALE = 1.8f
    const val MAX_ROT = 60f

    /** 横向握持下的默认布局（左右对称，贴近 Xbox 无线手柄） */
    val default: Map<PadKey, KeyBox> = mapOf(
        PadKey.LT to KeyBox(0.060f, 0.110f),
        PadKey.LB to KeyBox(0.196f, 0.078f),
        PadKey.RB to KeyBox(0.804f, 0.078f),
        PadKey.RT to KeyBox(0.940f, 0.110f),

        PadKey.LSTICK to KeyBox(0.135f, 0.415f),
        PadKey.DPAD to KeyBox(0.150f, 0.795f),

        PadKey.Y to KeyBox(0.835f, 0.335f),
        PadKey.X to KeyBox(0.745f, 0.450f),
        PadKey.B to KeyBox(0.925f, 0.450f),
        PadKey.A to KeyBox(0.835f, 0.565f),

        PadKey.RSTICK to KeyBox(0.838f, 0.820f),

        // 中央：View（双框）— Guide（X）— Menu（三横线），略微斜向布置
        PadKey.VIEW to KeyBox(0.424f, 0.152f),
        PadKey.MENU to KeyBox(0.576f, 0.152f),
        PadKey.GUIDE to KeyBox(0.500f, 0.104f),
    )

    fun clampScale(s: Float): Float =
        if (s.isNaN()) 1f else s.coerceIn(MIN_SCALE, MAX_SCALE)

    fun clampRot(r: Float): Float =
        if (r.isNaN()) 0f else r.coerceIn(-MAX_ROT, MAX_ROT)

    /**
     * 每个按键的大致半径（归一化，相对屏幕短边），用于拖动时防止互相盖住。
     * 数值取基准尺寸的一半再略放大一点，允许贴得很近但不允许重叠。
     */
    fun radiusOf(key: PadKey, box: KeyBox): Float {
        val base = when (key) {
            PadKey.LSTICK, PadKey.RSTICK, PadKey.DPAD -> 0.088f
            PadKey.Y, PadKey.X, PadKey.B, PadKey.A -> 0.058f
            PadKey.VIEW, PadKey.MENU, PadKey.GUIDE -> 0.040f
            PadKey.LT, PadKey.RT, PadKey.LB, PadKey.RB -> 0.075f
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
            val dx = cx - ob.cx
            val dy = cy - ob.cy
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

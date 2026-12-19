# 鲸小游 1.5.2 验收记录（布局坐标系重构 + 编辑手势修复）

- 版本：**Android `versionCode=8` / `versionName=1.5.2`**；PC 端本次无改动，仍是 `1.5.1`
- 真机：vivo V2352A / Android 16 / 横屏 `2800 × 1260`（比例 2.22:1）
- 结论：两个真实缺陷已修复，并在真机上逐项复现验证通过

---

## 一、本次修掉的两个真实缺陷

### 缺陷 1：超宽屏上按键被横向拉扁、摇杆被顶出屏幕

**现象**（1.5.1 真机首测）：ABXY 菱形明显变扁；右下摇杆的圆形环下半截被屏幕下沿切掉。

**根因**：旧实现把归一化坐标分别映射到宽和高——

```kotlin
x = maxWidth * cx          // 横向按屏幕宽度放大
y = maxHeight * cy         // 纵向按屏幕高度放大
val unit = min(maxWidth, maxHeight)   // 尺寸却按短边算
```

位置与尺寸用了两套比例。在 2.22:1 的屏幕上横向被放大 2.22 倍、纵向只有 1 倍，
圆形/菱形被拉扁；同时尺寸按短边算、位置按宽度算，右下角的摇杆就被推到了屏幕外。

### 缺陷 2：编辑模式「点得到、拖不动」

**现象**：点按键能选中（底部工具条出现该键名字），但按住拖动完全没反应。

**根因**：同一个 Box 上并列挂了两个 `pointerInput`——

```kotlin
.pointerInput(editMode, key) { detectDragGestures(...) }
.pointerInput(editMode, key) { detectTapGestures { onSelect(key) } }
```

`detectTapGestures` 会在 down 时立刻 `consume()`，而 `detectDragGestures` 内部
`awaitFirstDown(requireUnconsumed = true)` 拿不到未消费的 down，拖动永远不会开始。

---

## 二、修复方案

### 1. 引入设计坐标系（`GamepadLayout.kt`）

```kotlin
const val DESIGN_W = 2100f      // 手柄画布宽
const val DESIGN_H = 900f       // 手柄画布高
```

- 所有默认位置用**设计单位**书写：`PadKey.A to KeyBox(1585f / DESIGN_W, 480f / DESIGN_H)`
- 所有尺寸也是设计单位：`SZ_FACE = 136f`、`SZ_STICK = 320f`、`SZ_DPAD = 306f`、
  `SZ_TRIG_W/H = 260/116`、`SZ_SHOULDER_W/H = 307/109`、`SZ_SYS_W/H = 128/90`、`SZ_GUIDE = 146`
- 渲染时取**统一比例**并居中（`XboxGamepad.kt`）：

```kotlin
val ds = min(wPx / GamepadLayout.DESIGN_W, hPx / GamepadLayout.DESIGN_H)
val originX = (wPx - GamepadLayout.DESIGN_W * ds) / 2f
val originY = (hPx - GamepadLayout.DESIGN_H * ds) / 2f
// 位置
cx = originX + b.cx * GamepadLayout.DESIGN_W * ds
cy = originY + b.cy * GamepadLayout.DESIGN_H * ds
// 尺寸
fun du(v: Float): Dp = (v * ds).toDp()
```

位置与尺寸从此共用同一个 `ds`，圆永远是圆、菱形永远是正菱形；宽高比不同的屏幕
只会多出上下（或左右）留白，不会把键位推出屏幕。

同时把防重叠判定也换算到设计单位（`overlaps()` 里 `dx*DESIGN_W`、`dy*DESIGN_H`），
否则在 2.22:1 的屏幕上判定域会被拉成椭圆。

布局存档键从 `layout_v1` 升到 **`layout_v2`**：旧存档的坐标语义与新的设计坐标系不同，
直接忽略而不是硬套，避免升级后所有按键错位。

### 2. 编辑手势合并成一个手势循环（`XboxGamepad.kt`）

```kotlin
.pointerInput(editMode, key) {
    if (!editMode) return@pointerInput
    awaitEachGesture {
        val down = awaitFirstDown(requireUnconsumed = false)
        down.consume()
        onSelect(key)                       // 按下即选中
        while (true) {
            val event = awaitPointerEvent()
            val change = event.changes.firstOrNull { it.id == down.id } ?: break
            if (!change.pressed) { change.consume(); break }
            val dx = change.position.x - change.previousPosition.x
            val dy = change.position.y - change.previousPosition.y
            if (dx != 0f || dy != 0f) { change.consume(); onMove(key, dx / stepX, dy / stepY) }
        }
    }
}
```

一个手势里同时覆盖「点选」与「拖动」，不再互相抢事件。

---

## 三、真机实测（逐项可复现）

| # | 用例 | 操作 | 结果 | 证据 |
|---|---|---|---|---|
| 1 | 等比还原 | 冷启动 App | ABXY 是**正菱形**；右摇杆整环在屏内，不再被切 | `shot-152.png` |
| 2 | 点选 | 编辑模式点 A | A 变蓝选中，工具条副标题变成「A」，缩小/放大/◁转/转▷ 由灰变可用 | `shot-edit.png` |
| 3 | 拖动 | 按住 A 从 (2113,657) 拖到 (1900,700) | A 跟着走，工具条读数实时刷新 `0.755,0.533 → 0.680,0.569` | `shot-edit5.png` |
| 4 | 缩放 | 放大一次 | 读数 `s0.84`，A 圆与字形一起缩小 | `crop-a.png` |
| 5 | 旋转 | ◁ 转一次 | 读数 `r-10`，A 连圆形按键一起倾斜 −10° | `crop-a.png` |
| 6 | 保存 | 点「完成」 | 退出编辑模式，A 按新位置/新尺寸/新角度渲染 | `shot-saved.png` |
| 7 | 持久化 | `am force-stop` 后重启 | A 仍是 `0.680,0.569 s0.84 r-10`，其他键保持默认 | `crop-persist.png` |
| 8 | 重置 | 重置 → 弹窗「恢复默认布局？」→ 恢复默认 | A 回到菱形原位、尺寸角度归一 | `shot-resetdlg.png`、`crop-reset-a.png` |
| 9 | 输入锁 | 编辑模式下按住 A | 不产生按键事件（`GamepadState.locked` 生效），只有选中/拖动 | — |
| 10 | 版本号 | `dumpsys package` | `versionCode=8 versionName=1.5.2` | 终端输出 |

截图均在 `C:\Users\16251\Documents\deepseek-harness\default-workspace\` 下（`shot-*.png` / `crop-*.png`）。

---

## 四、已知边界

- 编辑模式的防重叠阈值是 `0.72 × (r1 + r2)` 设计单位，摇杆类按键半径取 160，
  因此两个摇杆之间仍可贴得比较近；这是刻意留的余量，不是 bug。
- App 锁横屏（`AndroidManifest` → `screenOrientation="landscape"`），
  换宽高比只做等比缩放与居中，不做重排。
- 旧的 `layout_v1` 存档已不再读取，升级后布局会回到默认值一次，重新调一次即可。

---

## 五、复现命令

```bash
# 构建
JAVA_HOME="C:\dsh-tc\jdk" ANDROID_HOME="C:\dsh-tc\sdk" /c/dsh-tc/gradle/bin/gradle.bat \
    --console=plain assembleDebug

# 安装 + 启动
adb install -r app/build/outputs/apk/debug/app-debug.apk
adb shell am force-stop com.example.wifipad
adb shell am start -n com.example.wifipad/.MainActivity
```

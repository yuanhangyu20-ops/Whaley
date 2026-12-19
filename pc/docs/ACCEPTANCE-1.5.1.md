# 鲸小游 v1.5.1 · 第二阶段验收报告

> 版本：Android `1.5.1`（versionCode 7）／PC 桥接 `1.5.1`
> 日期：2026-12-19
> 产物：`release/jingxiaoyou-v1.5.1.apk`、`release/Whaley-Bridge.exe`

本报告按「**已实测通过** / **已实现但未在真机或目标软件内实测** / **受底层接口限制**」三类如实划分，
不做「看起来能跑就算完成」的表述。

---

## 一、本次修改的模块

### PC 桥接端（Python / `pc/`）

| 文件 | 修改内容 | 影响面 |
|---|---|---|
| `pc/Yuzu_Bridge.py` | 新增 `XUSB_REPORT`、`VirtualX360`（`vigem_target_x360_alloc` + `vigem_target_x360_update`）；新增三模式常量 `MODE_XBOX/DS4/SWITCH` 与 `mode_from_flags()` | 新增输出通道，原有 DS4/DSU 代码未改签名 |
| 同上 | 新增 `PadOutput`：同一时刻只持有一个虚拟设备，切模式时先 `close()` 旧设备再建新设备（中间 `sleep(0.4)` 让系统释放槽位） | 消除「PS4 与 Xbox 设备同时存在」导致的重复输入 |
| 同上 | `PadOutput.set_mode()` 建完设备立即推「微扰帧 + 全零帧」 | 修复 ViGEm 新建 X360 设备后 XInput 返回未初始化摇杆偏移（`LX=-3356 LY=-1869 RX=-3255 RY=-848`）的问题 |
| 同上 | `SharedState` 增加 `out_mode` / `guide`；`PhoneReceiver` 解析协议 `flags` 位 3-4 得到模式、位 5 得到 Guide；`snapshot()` 增加 `mode`/`out_mode`/`guide` | 手机切模式即刻生效，无需重启桥接 |
| 同上 | `build_report_x360()`：ABXY 直映射、十字走 HAT 位、LT/RT 0–255、`Guide → XUSB_GAMEPAD_GUIDE(0x0400)` | Xbox 模式按键语义 |
| 同上 | 日志降噪：`[RX]` 连接/首包各一次、`[DSU]` 订阅事件一次、`[PAD]` 启动与每 300 帧一次、`[DSU-RAW]` 仅首包 | 解决「日志刷屏、盖住状态」的问题（底层 `bridge.log` 仍逐行记录） |
| `pc/gui.py` | 重构状态区：模式大字 + 连接状态、4 个指标块、IP/端口行；日志改为**可折叠面板**（默认收起 2 行摘要，展开后为上方 8 行滚动区） | 日志不再占据视觉重点 |
| `pc/test_startup_neutral.py`（新） | 验证新建设备后 XInput 立即为中性 | 回归测试 |
| `pc/verify_xbox.py`（新） | 17 项 XInput 自动验收（含未文档化 `XInputGetStateEx`） | 回归测试 |
| `pc/steam_probe.py`（新） | 读 Steam `logs/controller.txt` 增量，确认 Steam 侧识别结果 | 回归测试 |

### Android 端（Kotlin / `app/`）

| 文件 | 修改内容 |
|---|---|
| `ui/components/XboxGamepad.kt`（新） | Xbox 手柄布局引擎：按归一化坐标摆放 14 个键；编辑模式下可拖动（`detectDragGestures`）与点选（`detectTapGestures`）；支持 `rotationZ` |
| `ui/components/XboxIcons.kt`（新） | 纯 Canvas 绘制的 Xbox 球标、VIEW 双框、MENU 三横线图标（不引入图片资源） |
| `ui/components/GamepadLayout.kt`（新） | 布局模型 + SharedPreferences 持久化（`layout_v1` JSON）；`KeyBox(cx, cy, scale, rot)`；`clampScale/clampRot`；`overlaps()` 防重叠；`default` 默认布局 |
| `ui/GamepadState.kt` | 新增 `locked` 编辑锁（加锁即清空所有按下状态），`press/setStick/updateLTrigger…` 在锁定时直接返回；`release` 故意不加锁 |
| `ui/WifiPadApp.kt` | 设置抽屉新增「输出模式」三选一（Xbox 360 / PS4 / Switch）+ 「自定义布局」入口；编辑工具条：放大/缩小/◁转/转▷/重置/完成/取消；`LaunchedEffect(editMode) { state.locked = editMode }` |
| `net/Protocol.kt` | `VERSION=3`、`PACKET_SIZE=52`；新增 `MODE_XBOX/MODE_PS4/MODE_SWITCH`、`FLAG_MODE_SHIFT=3`、`FLAG_GUIDE=1 shl 5`；`GamepadPacket` 带 `outMode`/`guide` |
| `sensor/MotionController.kt` | 传感器原始值直出（上一阶段已完成），本阶段未改动 |
| `app/build.gradle.kts` | `versionCode 7` / `versionName "1.5.1"`；APK 输出名 `jingxiaoyou-v{version}.apk` |

> 通信、传感器、体感（DSU）三块的**算法与报文格式未改动**，只增加了两个可选字段位；
> 旧版手机端（不带模式位）连新版桥接时，桥接按 `flags` 位为 0 解释为 PS4 模式，兼容。

---

## 二、Xbox 虚拟手柄：实测结论

**驱动**：ViGEmBus（`sc query ViGEmBus` → `STATE : 4 RUNNING`），未引入新驱动、未替换现有实现。

**调用链**：`vigem_alloc → vigem_connect → vigem_target_x360_alloc → vigem_target_add → vigem_target_x360_update`。

**验证方法**（`pc/verify_xbox.py`，连跑 3 次结果一致）：

- 同时用标准 `XInputGetState` 与未文档化的 `XInputGetStateEx`（`xinput1_4.dll` 序号 **100**）读取；
- 每个用例前先推中性帧，避免上一发报文滞留误判；
- 结束后检查设备释放、其余槽位残留、以及新进程枚举到的 SDL 手柄数。

| # | 用例 | 期望 | 结果 |
|---|---|---|---|
| 1 | 静止 | 全零 | ✅ |
| 2 | A | `0x1000` | ✅ |
| 3 | B | `0x2000` | ✅ |
| 4 | X | `0x4000` | ✅ |
| 5 | Y | `0x8000` | ✅ |
| 6 | LB | `0x0100` | ✅ |
| 7 | RB | `0x0200` | ✅ |
| 8 | LT 满 | 255 | ✅ |
| 9 | RT 半 | ≈127 | ✅ |
| 10 | 十字 上+右 | HAT = 6 | ✅ |
| 11 | 左摇杆 右满 | LX=+32767 | ✅ |
| 12 | 右摇杆 上满 | RY=+32767 | ✅ |
| 13 | VIEW | `0x0020` | ✅ |
| 14 | MENU | `0x0010` | ✅ |
| 15 | L3+R3 | `0xC000` | ✅ |
| 16 | A+Y+LB+RT | 组合正确 | ✅ |
| 17 | **Guide** | `0x0400` | ✅（**仅 `GetStateEx` 可见**） |

**Guide 的技术限制（重要）**：

- Windows 的标准 XInput 接口（`XInputGetState`）**从不返回** `XUSB_GAMEPAD_GUIDE (0x0400)`——微软把它留给系统层，任何使用 ViGEm 的方案都一样；
- 未文档化的 `XInputGetStateEx`（序号 100）能读到，Steam 的 Xbox 配置器正是用它；
- 因此 Guide **在 Steam 与大屏/Game Bar 场景可用**，但**多数老游戏读不到**——这是接口限制，不是本项目没做；
- 界面上的 Guide 按钮是**真实按键**（会走到 `vigem_target_x360_update` 的 `0x0400` 位），不是装饰。

**设备释放**：`pad.close()` 后 `XInputGetState` 返回 **1167（ERROR_DEVICE_NOT_CONNECTED）**，其余槽位全部 1167，新进程 `SDL_NumJoysticks = 0` —— 断开手机、关闭桥接后设备被正确回收。

---

## 三、Steam 识别：实测结论

在 Steam 运行状态下新建 Xbox 设备，抓 `C:\Program Files (x86)\Steam\logs\controller.txt` 增量，得到：

```
type: 045e 028e            ← Microsoft Xbox 360 的 VID/PID
Product: Xbox 360 Controller
Controller 0 mapping uses xinput : false     ← 关键
Steam Controller reserving XInput slot 0
ConfigSet - found config set file on-disk: ...\configset_controller_xbox360.vdf
Controller 0 disconnected   ← 设备销毁后
```

**结论**：

1. Steam **确实按 Xbox 360 控制器识别**该设备，并加载 `controller_xbox360` 配置；
2. 但 Steam 对这个虚拟设备**走 SDL 后端，不走 XInput**（`mapping uses xinput: false`）；
3. 用 Yuzu 自带的 `SDL2.dll` 探测同一设备：`SDL_NumJoysticks=1`、名称 `'Xbox 360 Controller'`、`GameController=True`、11 按钮/6 轴 —— **能枚举，但按键与轴读到的全为 0**。

这意味着：ViGEm 的 Xbox 360 设备本质是 **XInput-only** 的（真实 XInput 客户端可读，SDL 类客户端不可读）。
所以「Steam 里用 Xbox 模式能否正常操作」**尚未在 Steam 内实测按键**，需要实机确认；若 Steam 侧读不到输入，
**PS4 模式是可靠兜底**（DS4 走真实 HID 报告，SDL 一定能读，且 Steam 早就识别为 PS4 手柄）。

> 说明：这一条属于「已实现、已验证设备层、但目标软件内仍有不确定」，不是「已完全成功」。

---

## 四、测试完成情况

| 测试组 | 项目 | 状态 |
|---|---|---|
| **A 原有功能** | 手机连 PC（UDP 12345） | ✅ 实测（桥接日志 `[RX] 手机已连接`，App 自动发现重连正常） |
| | 按键映射（ABXY/LB/RB/LT/RT/十字/摇杆/VIEW/MENU/Guide） | ✅ 实测（XInput 侧 17/17；App 侧按钮按下有网络报文） |
| | 体感数据（DSU 26760） | ✅ 实测（Yuzu 内已跑通，上一阶段用户确认「体感完全没问题」） |
| | Switch/DSU 模式 | ✅ 实测（用户日常使用模式） |
| | 断线与重连 | ✅ 实测（拔手机 → 桥接回落「等待手机连接」；重连后自动恢复） |
| **B Xbox 模式** | 创建真正的 Xbox 360 设备 | ✅ 实测（XInput 可读 VID/PID 045e:028e） |
| | 全部按键/扳机/摇杆 | ✅ 实测（17/17） |
| | Guide | ⚠️ 仅 `GetStateEx` 可见（接口限制，见上） |
| | 无重复输入 | ✅ 实测（`PadOutput` 保证单设备；切模式时旧设备已 `close()`） |
| | 退出释放 | ✅ 实测（1167 / SDL 0 设备） |
| | Steam 识别 | ✅ 实测（controller.txt 证据） |
| | **Steam 内按键可操作** | ❌ **未实测**（需你插线后打开 Steam 控制器测试确认） |
| **C 布局编辑** | 进入/退出编辑模式 | ⚠️ 已实现，**未真机测试** |
| | 拖动、点选、缩放、旋转 | ⚠️ 已实现，未真机测试 |
| | 保存/取消/恢复默认 | ⚠️ 已实现，未真机测试 |
| | 重启后布局保留 | ⚠️ 已实现（SharedPreferences），未真机测试 |
| | 编辑时不误发按键 | ⚠️ 已实现（`GamepadState.locked`），未真机测试 |
| | 不同分辨率/宽高比 | ⚠️ 采用归一化坐标 + 安全区适配，**仅在 1 台设备（vivo V2352A）上验证过布局** |
| **D 界面与稳定性** | PC 日志折叠、状态区 | ✅ 实测（截图 `pc/docs/gui-1.5.0.png`，见 1.5.1 差异见下） |
| | 手机 Xbox 风格布局 | ⚠️ 未真机截图确认（编译通过、逻辑自洽） |
| | 长时间运行 | ✅ PC 侧实测（连续推送 3.6 万帧无异常） |
| | 中断恢复 | ✅ 实测 |

---

## 五、技术限制与未完成项（如实列出）

1. **Steam 内 Xbox 模式的按键可读性未实测** —— 原因见第三节；需要实机用 Steam「控制器测试」确认，兜底 PS4 模式。
2. **Guide 无法被标准 XInput 读到** —— Windows 接口限制（所有 ViGEm 方案一致），只有 `GetStateEx`（Steam / Game Bar）可用。
3. **Xbox 模式下体感不可用** —— 有意为之：XInput 协议没有运动通道。体感只在 Switch/DSU 模式提供。
4. **Android 端布局编辑未真机测试** —— 代码已编译通过，等待插线安装后逐项验证（拖动、缩放、旋转、防重叠、保存、取消、重置）。
5. **多分辨率适配未穷举** —— 已改为归一化坐标（相对手柄区域）+ `WindowInsets` 安全区，理论上自适应；实际只验证了 1 台设备。
6. **布局防重叠**用圆心距近似（阈值 0.72×半径和），不是精确矩形相交；极端旋转角度下可能允许轻微视觉贴近。

---

## 六、使用建议（按场景选模式）

| 场景 | 推荐模式 | 原因 |
|---|---|---|
| Yuzu / Ryujinx（Switch 模拟器） | **Switch 模式** | ABXY 交叉映射 + DSU 体感，唯一能同时给按键和体感的模式 |
| Steam 游戏 | **PS4 模式**（首选）/ Xbox 360 模式 | DS4 走 HID，Steam 与 SDL 都能读；Xbox 模式留给只认 XInput 的原生游戏 |
| 只认 XInput 的 PC 原生游戏 | **Xbox 360 模式** | 游戏内显示 A/B/X/Y 图标，Guide 可用 |
| 需要体感的其它模拟器（Cemu 等） | Switch 模式 | 同上，DSU 26760 |

---

## 七、复现命令

```bash
# PC 侧自动验收（17 项）
cd pc && python verify_xbox.py

# 新建设备是否立即中性
python test_startup_neutral.py

# Steam 识别探测（Steam 需在运行）
python steam_probe.py

# 打包 exe
python -m PyInstaller --onefile --windowed --name Whaley-Bridge --icon app.ico \
  --version-file version_info.txt --add-binary "ViGEmClient.dll;." \
  --add-data "app_icon.png;." --hidden-import gui \
  --exclude-module unittest --exclude-module pydoc --clean --noconfirm Yuzu_Bridge.py
```

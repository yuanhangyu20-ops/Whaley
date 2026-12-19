"""
端到端联调：手机 App（adb 注入触摸）→ UDP → 桥接 → ViGEm 虚拟 Xbox 360 → XInput 读回。

用法： python e2e_xbox_test.py
前置：
  - 桥接在跑，App 已连接，且输出模式 = Xbox 360
  - App 在前台、抽屉已关闭
坐标取自 2800x1260 真机截图实测中心点。
"""
import ctypes
import subprocess
import sys
import time
from ctypes import wintypes

ADB = r"D:\项目\GitHub项目\toolchain\Android\Sdk\platform-tools\adb.exe"


class XINPUT_GAMEPAD(ctypes.Structure):
    _fields_ = [
        ("wButtons", wintypes.WORD),
        ("bLeftTrigger", ctypes.c_ubyte),
        ("bRightTrigger", ctypes.c_ubyte),
        ("sThumbLX", ctypes.c_short),
        ("sThumbLY", ctypes.c_short),
        ("sThumbRX", ctypes.c_short),
        ("sThumbRY", ctypes.c_short),
    ]


class XINPUT_STATE(ctypes.Structure):
    _fields_ = [("dwPacketNumber", wintypes.DWORD), ("Gamepad", XINPUT_GAMEPAD)]


BTN = {
    0x0001: "UP", 0x0002: "DOWN", 0x0004: "LEFT", 0x0008: "RIGHT",
    0x0010: "START", 0x0020: "BACK", 0x0040: "LTHUMB", 0x0080: "RTHUMB",
    0x0100: "LB", 0x0200: "RB", 0x0400: "GUIDE",
    0x1000: "A", 0x2000: "B", 0x4000: "X", 0x8000: "Y",
}

_xi = ctypes.WinDLL("xinput1_4.dll")


def xinput_get(slot=0):
    """普通接口看不到 Guide 位，用文档外的 ordinal 100 (XInputGetStateEx)。"""
    st = XINPUT_STATE()
    try:
        fn = _xi[100]
        fn.argtypes = [wintypes.DWORD, ctypes.POINTER(XINPUT_STATE)]
        fn.restype = wintypes.DWORD
        r = fn(slot, ctypes.byref(st))
    except Exception:
        r = _xi.XInputGetState(slot, ctypes.byref(st))
    if r != 0:
        return None
    return st.Gamepad


def describe(g):
    if g is None:
        return "NO PAD"
    names = [n for b, n in BTN.items() if g.wButtons & b]
    return (
        f"btn=0x{g.wButtons:04X}({','.join(names) or '-'}) "
        f"LT={g.bLeftTrigger:3d} RT={g.bRightTrigger:3d} "
        f"L=({g.sThumbLX:+6d},{g.sThumbLY:+6d}) R=({g.sThumbRX:+6d},{g.sThumbRY:+6d})"
    )


def adb(*args):
    return subprocess.run([ADB, "shell", *args], capture_output=True, text=True)


def hold_and_sample(x, y, bit, hold=0.45, samples=5):
    """按住某点，期间多次采样 XInput，取「按到」的证据。"""
    adb("input", "motionevent", "DOWN", str(x), str(y))
    best = None
    trig_max = 0
    for _ in range(samples):
        time.sleep(hold / samples)
        g = xinput_get()
        if g is None:
            continue
        trig_max = max(trig_max, g.bRightTrigger, g.bLeftTrigger)
        if bit and (g.wButtons & bit):
            best = g
    adb("input", "motionevent", "UP", str(x), str(y))
    time.sleep(0.35)
    after = xinput_get()
    if best is None:
        best = xinput_get()
    return best, after, trig_max


# 坐标 = 设计坐标 × 4/3（2800×1260 屏幕上设计画布 2100×900 等比缩放），y 再 +30（竖直居中留白）
KEYS = [
    ("A", 2115, 729, 0x1000),
    ("B", 2317, 529, 0x2000),
    ("X", 1913, 529, 0x4000),
    ("Y", 2113, 329, 0x8000),
    ("LB", 603, 102, 0x0100),
    ("RB", 2197, 102, 0x0200),
    ("VIEW/BACK", 1200, 259, 0x0020),
    ("MENU/START", 1600, 259, 0x0010),
    ("GUIDE", 1400, 201, 0x0400),
    ("D-UP", 400, 869, 0x0001),
    ("D-LEFT", 250, 1019, 0x0004),
]


def main():
    print("=" * 74)
    print(" 端到端：手机触摸 → 虚拟 Xbox 360 → XInput")
    print("=" * 74)
    g = xinput_get()
    print(f"[0] 初始: {describe(g)}")
    if g is None:
        print("!! 槽位 0 无 XInput 设备：请把输出模式切到「Xbox 360」并保持连接")
        return 1

    ok, bad = 0, []
    for name, px, py, bit in KEYS:
        pressed, after, _ = hold_and_sample(px, py, bit)
        seen = pressed is not None and (pressed.wButtons & bit)
        released = after is not None and not (after.wButtons & bit)
        if seen:
            ok += 1
        else:
            bad.append(name)
        print(f"[{'PASS' if seen else 'FAIL'}] {name:11s} {describe(pressed)}"
              + ("" if released else "   <-- 松开后未复位"))

    # 模拟扳机：按住 RT 看中间值
    adb("input", "motionevent", "DOWN", "2600", "102")
    vals = []
    for _ in range(8):
        time.sleep(0.06)
        g = xinput_get()
        if g:
            vals.append(g.bRightTrigger)
    adb("input", "motionevent", "UP", "2600", "102")
    print(f"[RT] 采样: {vals}")
    if any(0 < v < 255 for v in vals):
        ok += 1
    else:
        bad.append("RT-analog")
    time.sleep(0.3)

    adb("input", "motionevent", "DOWN", "200", "102")
    vals = []
    for _ in range(8):
        time.sleep(0.06)
        g = xinput_get()
        if g:
            vals.append(g.bLeftTrigger)
    adb("input", "motionevent", "UP", "200", "102")
    print(f"[LT] 采样: {vals}")
    if any(0 < v < 255 for v in vals):
        ok += 1
    else:
        bad.append("LT-analog")
    time.sleep(0.3)

    # 左摇杆上推
    adb("input", "motionevent", "DOWN", "389", "570")
    time.sleep(0.15)
    adb("input", "motionevent", "MOVE", "389", "430")
    time.sleep(0.35)
    g = xinput_get()
    print(f"[L-STICK] 上推: {describe(g)}")
    adb("input", "motionevent", "UP", "389", "430")
    if g and g.sThumbLY > 8000:
        ok += 1
    else:
        bad.append("L-STICK")
    time.sleep(0.3)

    # 右摇杆右推（体感已解耦，R 摇杆应只受触摸控制）
    adb("input", "motionevent", "DOWN", "2469", "1003")
    time.sleep(0.15)
    adb("input", "motionevent", "MOVE", "2649", "1003")
    time.sleep(0.35)
    g = xinput_get()
    print(f"[R-STICK] 右推: {describe(g)}")
    adb("input", "motionevent", "UP", "2649", "1003")
    if g and g.sThumbRX > 8000:
        ok += 1
    else:
        bad.append("R-STICK")

    print("-" * 74)
    print(f"通过 {ok} 项；失败: {', '.join(bad) if bad else '无'}")
    return 0 if not bad else 2


if __name__ == "__main__":
    sys.exit(main())

"""
Xbox 360 输出自检：确认 ViGEm 能建出 XInput 设备、按键位能读回。

用法：python test_x360.py
不依赖手机；测完自动摘掉虚拟手柄。
"""
import ctypes
import sys
import time
from ctypes import wintypes

import Yuzu_Bridge as yb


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
    _fields_ = [
        ("dwPacketNumber", wintypes.DWORD),
        ("Gamepad", XINPUT_GAMEPAD),
    ]


def load_xinput():
    for name in ("XInput1_4.dll", "XInput1_3.dll", "xinput9_1_0.dll"):
        try:
            dll = ctypes.WinDLL(name)
        except OSError:
            continue
        dll.XInputGetState.argtypes = (wintypes.DWORD,
                                       ctypes.POINTER(XINPUT_STATE))
        dll.XInputGetState.restype = wintypes.DWORD
        # ordinal 100 = XInputGetStateEx：多返回 Guide 位（0x0400）。
        # Steam / Discord 这些程序用的就是它，所以 Guide 能被它们看到；
        # 官方文档里那个 XInputGetState 会把 Guide 位滤掉。
        try:
            ex = dll[100]
            ex.argtypes = (wintypes.DWORD, ctypes.POINTER(XINPUT_STATE))
            ex.restype = wintypes.DWORD
            dll._get_state_ex = ex
        except Exception:
            dll._get_state_ex = None
        return name, dll
    return None, None


def find_slot(dll, timeout=3.0):
    """找到一个有响应的 XInput 槽位"""
    end = time.monotonic() + timeout
    while time.monotonic() < end:
        for slot in range(4):
            st = XINPUT_STATE()
            if dll.XInputGetState(slot, ctypes.byref(st)) == 0:
                return slot
        time.sleep(0.1)
    return None


def read(dll, slot):
    st = XINPUT_STATE()
    if dll.XInputGetState(slot, ctypes.byref(st)) != 0:
        return None
    return st.Gamepad


def check(name, ok, detail=""):
    print(f"  {'✓' if ok else '✗'} {name}" + (f"  {detail}" if detail else ""))
    return ok


def main() -> int:
    ok = True

    print("== 1. flags → 输出模式 ==")
    cases = [
        (0b000, yb.MODE_DS4, "老 App，bit0=0 → PS4"),
        (0b001, yb.MODE_SWITCH, "老 App，bit0=1 → Switch"),
        (0b01000, yb.MODE_XBOX, "新 App，bit3-4=1 → Xbox"),
        (0b10000, yb.MODE_DS4, "新 App，bit3-4=2 → PS4"),
        (0b11000, yb.MODE_SWITCH, "新 App，bit3-4=3 → Switch"),
        (0b01010, yb.MODE_XBOX, "Xbox + 体感位"),
    ]
    for flags, want, desc in cases:
        got = yb.mode_from_flags(flags)
        ok &= check(desc, got == want,
                    f"flags=0x{flags:02x} → {yb.MODE_NAMES[got]}")

    print("== 2. Xbox 360 报告构造 ==")
    s = {"buttons": yb.B_A | yb.B_B | yb.B_UP | yb.B_RIGHT,
         "lt": 0.0, "rt": 0.5, "lx": 1.0, "ly": 1.0,
         "rx": -1.0, "ry": -0.5, "guide": True}
    rep = yb.build_report_x360(s)
    ok &= check("A/B 在正确位", bool(rep.wButtons & yb.XUSB_GAMEPAD_A)
                and bool(rep.wButtons & yb.XUSB_GAMEPAD_B),
                f"wButtons=0x{rep.wButtons:04X}")
    ok &= check("十字上+右可同时按",
                bool(rep.wButtons & yb.XUSB_GAMEPAD_DPAD_UP)
                and bool(rep.wButtons & yb.XUSB_GAMEPAD_DPAD_RIGHT))
    ok &= check("Guide 位 0x0400", bool(rep.wButtons & yb.XUSB_GAMEPAD_GUIDE))
    ok &= check("RT 模拟量对折", abs(rep.bRightTrigger - 127) <= 1,
                f"RT={rep.bRightTrigger}")
    ok &= check("摇杆满量程", rep.sThumbLX == 32767 and rep.sThumbLY == 32767
                and rep.sThumbRX == -32767, 
                f"L=({rep.sThumbLX},{rep.sThumbLY}) R=({rep.sThumbRX},{rep.sThumbRY})")

    print("== 3. 虚拟 Xbox 360 设备 + XInput 读回 ==")
    name, xi = load_xinput()
    ok &= check("加载 XInput", xi is not None, name or "找不到 XInput DLL")
    if xi is None:
        return 1

    pad = None
    try:
        pad = yb.VirtualX360()
        slot = find_slot(xi)
        ok &= check("XInput 检测到虚拟手柄", slot is not None,
                    f"slot {slot}" if slot is not None else "无响应")
        if slot is None:
            return 1

        # 按键回读
        pad.update(yb.build_report_x360(
            {"buttons": yb.B_A, "lt": 0, "rt": 0,
             "lx": 0, "ly": 0, "rx": 0, "ry": 0}))
        time.sleep(0.12)
        g = read(xi, slot)
        ok &= check("A 键回读到 XInput",
                    g is not None and bool(g.wButtons & yb.XUSB_GAMEPAD_A),
                    f"wButtons=0x{g.wButtons:04X}" if g else "读不到")

        pad.update(yb.build_report_x360(
            {"buttons": 0, "lt": 0, "rt": 0,
             "lx": 0.5, "ly": -0.25, "rx": 0, "ry": 0}))
        time.sleep(0.12)
        g = read(xi, slot)
        ok &= check("左摇杆回读",
                    g is not None and abs(g.sThumbLX - 16383) < 2000,
                    f"LX={g.sThumbLX} LY={g.sThumbLY}" if g else "读不到")

        # Guide：只有 XInputGetStateEx 能读到（Steam 用的就是它）
        pad.update(yb.build_report_x360(
            {"buttons": 0, "lt": 0, "rt": 0, "lx": 0, "ly": 0,
             "rx": 0, "ry": 0, "guide": True}))
        time.sleep(0.12)
        g = read(xi, slot)
        ok &= check("XInputGetState 不暴露 Guide（符合预期）",
                    g is not None and not (g.wButtons & yb.XUSB_GAMEPAD_GUIDE),
                    f"wButtons=0x{g.wButtons:04X}" if g else "读不到")
        ex = getattr(xi, "_get_state_ex", None)
        if ex is None:
            print("  ! 没有 XInputGetStateEx，跳过 Guide 校验")
        else:
            st = XINPUT_STATE()
            got = ex(slot, ctypes.byref(st))
            ok &= check("Guide 经 XInputGetStateEx 回读",
                        got == 0 and bool(st.Gamepad.wButtons
                                          & yb.XUSB_GAMEPAD_GUIDE),
                        f"wButtons=0x{st.Gamepad.wButtons:04X}")
    except Exception as e:
        ok = False
        print(f"  ✗ 异常：{e}")
    finally:
        if pad is not None:
            pad.close()
            time.sleep(0.5)
            gone = find_slot(xi, timeout=0.6)
            check("关闭后设备已移除", gone is None, f"slot {gone}" if gone is not None else "")

    print("\n" + ("全部通过" if ok else "存在失败项"))
    return 0 if ok else 1


if __name__ == "__main__":
    sys.exit(main())

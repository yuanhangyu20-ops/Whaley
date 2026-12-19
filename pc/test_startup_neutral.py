# -*- coding: utf-8 -*-
"""验证 PadOutput 新建虚拟手柄后立刻是「中性」状态。

历史问题：ViGEm 新建 X360 设备后、收到第一帧非零报文前，
XInput 会返回未初始化的摇杆偏移（实测 LX=-3356 LY=-1869 RX=-3255 RY=-848）。
PadOutput.set_mode 里的「微扰 + 全零」两步就是修这个。

运行：python test_startup_neutral.py
"""
import ctypes
import sys
from ctypes import POINTER, Structure, c_uint, c_uint32, c_ushort, c_short

sys.path.insert(0, ".")
import Yuzu_Bridge as B


class XINPUT_GAMEPAD(Structure):
    _fields_ = [("wButtons", c_ushort), ("bLeftTrigger", ctypes.c_ubyte),
                ("bRightTrigger", ctypes.c_ubyte), ("sThumbLX", c_short),
                ("sThumbLY", c_short), ("sThumbRX", c_short), ("sThumbRY", c_short)]


class XINPUT_STATE(Structure):
    _fields_ = [("dwPacketNumber", c_uint32), ("Gamepad", XINPUT_GAMEPAD)]


def xinput():
    dll = ctypes.WinDLL("xinput1_4.dll")
    dll.XInputGetState = ctypes.WINFUNCTYPE(c_uint32, c_uint32, POINTER(XINPUT_STATE))(
        ("XInputGetState", dll))
    return dll


def read(dll, slot=0):
    st = XINPUT_STATE()
    if dll.XInputGetState(slot, ctypes.byref(st)) != 0:
        return None
    g = st.Gamepad
    return dict(btn=g.wButtons, lt=g.bLeftTrigger, rt=g.bRightTrigger,
                lx=g.sThumbLX, ly=g.sThumbLY, rx=g.sThumbRX, ry=g.sThumbRY)


def main():
    dll = xinput()
    ok = True
    for name, mode in (("Xbox360", B.MODE_XBOX), ("DS4", B.MODE_DS4)):
        out = B.PadOutput(mode=mode, eager=True)
        s = read(dll)
        print(f"[{name}] 建立后 XInput: {s}")
        if s is None:
            # DS4 是 HID 设备，不经 XInput 暴露，读不到属预期
            if mode == B.MODE_DS4:
                print("  OK DS4 为 HID 设备，本就不在 XInput 槽位（预期）")
            else:
                print(f"  !! {name} 建了设备但 XInput 读不到")
                ok = False
            out.close()
            continue
        bad = [k for k in ("lx", "ly", "rx", "ry") if abs(s[k]) > 60]
        if bad or s["lt"] or s["rt"] or s["btn"]:
            print(f"  !! 未归零: {bad} btn=0x{s['btn']:04X}")
            ok = False
        else:
            print("  OK 摇杆/扳机/按键全中性")
        out.close()
        import time
        time.sleep(0.5)

    print("\n结论:", "全部通过" if ok else "存在未归零项")
    return 0 if ok else 1


if __name__ == "__main__":
    sys.exit(main())

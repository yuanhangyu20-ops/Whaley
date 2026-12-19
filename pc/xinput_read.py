"""正确的 XInput 读取（XINPUT_STATE = dwPacketNumber + XINPUT_GAMEPAD）。"""
import ctypes
import time


class GAMEPAD(ctypes.Structure):
    _fields_ = [
        ("wButtons", ctypes.c_ushort),
        ("bLeftTrigger", ctypes.c_ubyte),
        ("bRightTrigger", ctypes.c_ubyte),
        ("sThumbLX", ctypes.c_short),
        ("sThumbLY", ctypes.c_short),
        ("sThumbRX", ctypes.c_short),
        ("sThumbRY", ctypes.c_short),
    ]


class STATE(ctypes.Structure):
    _fields_ = [("dwPacketNumber", ctypes.c_ulong), ("Gamepad", GAMEPAD)]


xi = ctypes.WinDLL("xinput1_4.dll")


def read(slot=0):
    st = STATE()
    if xi.XInputGetState(slot, ctypes.byref(st)) != 0:
        return None
    return st


if __name__ == "__main__":
    for i in range(3):
        s = read()
        g = s.Gamepad
        print(f"packet={s.dwPacketNumber:<8} btn=0x{g.wButtons:04X} "
              f"LT={g.bLeftTrigger:3} RT={g.bRightTrigger:3} "
              f"L=({g.sThumbLX:+6},{g.sThumbLY:+6}) R=({g.sThumbRX:+6},{g.sThumbRY:+6})")
        time.sleep(0.3)

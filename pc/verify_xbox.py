#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
鲸小游 · Xbox 虚拟手柄验收工具

逐项验证「Xbox 360 / XInput 模式」是否真的在设备层面成立：
  1. ViGEmBus 驱动服务状态
  2. 创建的是 Xbox 360 设备（VIGEM_TARGET_TYPE_XBOX360_WIRED）
  3. 每一个按键 / 扳机 / 摇杆 / Guide 都能被 XInput 读到
  4. SDL2（Yuzu / Steam 的控制器层）能否读到同样的输入
  5. 关闭手柄后设备是否真正释放

用法：
    python verify_xbox.py          # 全量验收
    python verify_xbox.py --quick  # 跳过 SDL 段

退出码 = 失败项数量（0 表示全通过）。
"""
from __future__ import annotations

import ctypes
import os
import sys
import time
from ctypes import POINTER, byref, c_short, c_ubyte, c_uint32, c_ushort

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import Yuzu_Bridge as YB  # noqa: E402

ERROR_SUCCESS = 0
ERROR_DEVICE_NOT_CONNECTED = 1167

# ─────────────────────────── XInput ───────────────────────────


class XINPUT_STATE(ctypes.Structure):
    _fields_ = [
        ("dwPacketNumber", c_uint32),
        ("wButtons", c_ushort),
        ("bLeftTrigger", c_ubyte),
        ("bRightTrigger", c_ubyte),
        ("sThumbLX", c_short),
        ("sThumbLY", c_short),
        ("sThumbRX", c_short),
        ("sThumbRY", c_short),
    ]


class XInput:
    """同时暴露标准 GetState 和未文档化的 GetStateEx（序号 100，能读 Guide）。"""

    def __init__(self) -> None:
        self.dll = None
        for name in ("xinput1_4.dll", "xinput1_3.dll", "xinput9_1_0.dll"):
            try:
                self.dll = ctypes.WinDLL(name)
                self.name = name
                break
            except OSError:
                continue
        if self.dll is None:
            raise RuntimeError("找不到 xinput1_4.dll")
        self.get = self.dll.XInputGetState
        self.get.argtypes = [c_uint32, POINTER(XINPUT_STATE)]
        self.get.restype = c_uint32
        # XInputGetStateEx 是序号 100 的未文档化导出，ctypes 只能通过
        # GetProcAddress 按序号取地址后再包成函数指针。
        self.get_ex = None
        try:
            proto = ctypes.WINFUNCTYPE(c_uint32, c_uint32, POINTER(XINPUT_STATE))
            k32 = ctypes.WinDLL("kernel32", use_last_error=True)
            k32.GetProcAddress.argtypes = [ctypes.c_void_p, ctypes.c_void_p]
            k32.GetProcAddress.restype = ctypes.c_void_p
            addr = k32.GetProcAddress(
                ctypes.c_void_p(self.dll._handle), ctypes.c_void_p(100))
            if addr:
                self.get_ex = proto(addr)
        except Exception:  # noqa: BLE001
            self.get_ex = None

    def state(self, idx: int = 0, ex: bool = True) -> tuple[int, XINPUT_STATE]:
        st = XINPUT_STATE()
        fn = self.get_ex if (ex and self.get_ex) else self.get
        ret = fn(idx, byref(st))
        return ret, st


# ─────────────────────────── SDL2 ───────────────────────────

SDL_INIT_JOYSTICK = 0x00000200
SDL_INIT_GAMECONTROLLER = 0x00002000


class SDL:
    def __init__(self, path: str = r"D:\Apps\YUZU(EA)\SDL2.dll") -> None:
        self.ok = False
        if not os.path.exists(path):
            self.why = f"找不到 {path}"
            return
        try:
            lib = ctypes.CDLL(path)
        except OSError as exc:  # noqa: BLE001
            self.why = str(exc)
            return
        self.lib = lib
        lib.SDL_Init.argtypes = [c_uint32]
        lib.SDL_NumJoysticks.restype = ctypes.c_int
        lib.SDL_JoystickOpen.argtypes = [ctypes.c_int]
        lib.SDL_JoystickOpen.restype = ctypes.c_void_p
        lib.SDL_JoystickNameForIndex.argtypes = [ctypes.c_int]
        lib.SDL_JoystickNameForIndex.restype = ctypes.c_char_p
        lib.SDL_IsGameController.argtypes = [ctypes.c_int]
        lib.SDL_IsGameController.restype = ctypes.c_int
        lib.SDL_JoystickGetButton.argtypes = [ctypes.c_void_p, ctypes.c_int]
        lib.SDL_JoystickGetButton.restype = c_ubyte
        lib.SDL_JoystickGetAxis.argtypes = [ctypes.c_void_p, ctypes.c_int]
        lib.SDL_JoystickGetAxis.restype = ctypes.c_short
        lib.SDL_JoystickNumButtons.argtypes = [ctypes.c_void_p]
        lib.SDL_JoystickNumButtons.restype = ctypes.c_int
        lib.SDL_JoystickNumAxes.argtypes = [ctypes.c_void_p]
        lib.SDL_JoystickNumAxes.restype = ctypes.c_int
        # 明确要求走 XInput 后端
        try:
            lib.SDL_SetHint(b"SDL_JOYSTICK_XINPUT", b"1")
        except Exception:  # noqa: BLE001
            pass
        if lib.SDL_Init(SDL_INIT_JOYSTICK | SDL_INIT_GAMECONTROLLER) != 0:
            self.why = "SDL_Init 失败"
            return
        self.lib.SDL_JoystickUpdate()
        self.ok = True

    def dump(self) -> dict:
        n = self.lib.SDL_NumJoysticks()
        out = {"count": n, "pads": []}
        for i in range(n):
            name = (self.lib.SDL_JoystickNameForIndex(i) or b"").decode("utf-8", "replace")
            pad = self.lib.SDL_JoystickOpen(i)
            info = {
                "index": i,
                "name": name,
                "is_gc": bool(self.lib.SDL_IsGameController(i)),
                "opened": bool(pad),
                "buttons": 0,
                "axes": 0,
                "pressed": [],
                "axis_values": [],
            }
            if pad:
                info["buttons"] = self.lib.SDL_JoystickNumButtons(pad)
                info["axes"] = self.lib.SDL_JoystickNumAxes(pad)
                for b in range(info["buttons"]):
                    if self.lib.SDL_JoystickGetButton(pad, b):
                        info["pressed"].append(b)
                for a in range(info["axes"]):
                    info["axis_values"].append(self.lib.SDL_JoystickGetAxis(pad, a))
            out["pads"].append(info)
        return out


# ─────────────────────────── 验收用例 ───────────────────────────

X = YB


def rep(buttons=0, lt=0, rt=0, lx=0, ly=0, rx=0, ry=0) -> "YB.XUSB_REPORT":
    r = X.XUSB_REPORT()
    r.wButtons = buttons
    r.bLeftTrigger = lt
    r.bRightTrigger = rt
    r.sThumbLX = lx
    r.sThumbLY = ly
    r.sThumbRX = rx
    r.sThumbRY = ry
    return r


def case(name: str, report, check, note: str = "") -> dict:
    return {"name": name, "report": report, "check": check, "note": note}


CASES = [
    case("静止无按键", rep(), lambda s: s.wButtons == 0 and s.bLeftTrigger == 0
         and s.bRightTrigger == 0 and s.sThumbLX == 0 and s.sThumbLY == 0),
    case("A", rep(X.XUSB_GAMEPAD_A), lambda s: s.wButtons == X.XUSB_GAMEPAD_A),
    case("B", rep(X.XUSB_GAMEPAD_B), lambda s: s.wButtons == X.XUSB_GAMEPAD_B),
    case("X", rep(X.XUSB_GAMEPAD_X), lambda s: s.wButtons == X.XUSB_GAMEPAD_X),
    case("Y", rep(X.XUSB_GAMEPAD_Y), lambda s: s.wButtons == X.XUSB_GAMEPAD_Y),
    case("LB", rep(X.XUSB_GAMEPAD_LEFT_SHOULDER),
         lambda s: s.wButtons == X.XUSB_GAMEPAD_LEFT_SHOULDER),
    case("RB", rep(X.XUSB_GAMEPAD_RIGHT_SHOULDER),
         lambda s: s.wButtons == X.XUSB_GAMEPAD_RIGHT_SHOULDER),
    case("LT 满量程", rep(lt=255), lambda s: s.bLeftTrigger == 255),
    case("RT 半量程", rep(rt=128), lambda s: 120 <= s.bRightTrigger <= 136),
    case("十字键 上+右", rep(X.XUSB_GAMEPAD_DPAD_UP | X.XUSB_GAMEPAD_DPAD_RIGHT),
         lambda s: s.wButtons == (X.XUSB_GAMEPAD_DPAD_UP | X.XUSB_GAMEPAD_DPAD_RIGHT)),
    case("左摇杆 右满", rep(lx=32767), lambda s: s.sThumbLX > 32000),
    case("右摇杆 上满", rep(ry=32767), lambda s: s.sThumbRY > 32000),
    case("VIEW (=Back)", rep(X.XUSB_GAMEPAD_BACK),
         lambda s: s.wButtons == X.XUSB_GAMEPAD_BACK),
    case("MENU (=Start)", rep(X.XUSB_GAMEPAD_START),
         lambda s: s.wButtons == X.XUSB_GAMEPAD_START),
    case("L3+R3", rep(X.XUSB_GAMEPAD_LEFT_THUMB | X.XUSB_GAMEPAD_RIGHT_THUMB),
         lambda s: s.wButtons == (X.XUSB_GAMEPAD_LEFT_THUMB | X.XUSB_GAMEPAD_RIGHT_THUMB)),
    case("组合 A+Y+LB+RT", rep(X.XUSB_GAMEPAD_A | X.XUSB_GAMEPAD_Y
                             | X.XUSB_GAMEPAD_LEFT_SHOULDER, rt=255),
         lambda s: s.wButtons == (X.XUSB_GAMEPAD_A | X.XUSB_GAMEPAD_Y
                                  | X.XUSB_GAMEPAD_LEFT_SHOULDER)
         and s.bRightTrigger == 255),
    case("Guide", rep(X.XUSB_GAMEPAD_GUIDE),
         lambda s: bool(s.wButtons & X.XUSB_GAMEPAD_GUIDE),
         "需要 GetStateEx（序号 100）"),
]


def hr(title: str) -> None:
    print()
    print("═" * 68)
    print(title)
    print("═" * 68)


def main() -> int:
    quick = "--quick" in sys.argv

    hr("1. 驱动状态")
    ok_svc = YB.check_vigem_service()
    print(f"  ViGEmBus 服务: {'运行中' if ok_svc else '未运行（请先装 ViGEmBusSetup_x64.msi）'}")
    if not ok_svc:
        return 1

    hr("2. 创建设备")
    try:
        pad = X.VirtualX360()
    except Exception as exc:  # noqa: BLE001
        print(f"  ✗ 创建失败：{exc}")
        return 1
    print("  已通过 vigem_target_x360_alloc + vigem_target_add 创建 Xbox 360 有线手柄")
    print("  （设备类型 = VIGEM_TARGET_TYPE_XBOX360_WIRED，不是改名、不是 DS4）")
    # 新设备在收到第一帧**非零**报文前，XInput 会返回驱动未初始化的摇杆偏移
    # （实测 LX=-3356 LY=-1869 RX=-3255 RY=-848）；ViGEm 会丢弃全零报文，
    # 所以必须先用一次极小扰动打破，再推全零复位。
    pad.update(rep(ly=-1))
    time.sleep(0.06)
    pad.update(rep())
    time.sleep(0.25)

    xi = XInput()
    print(f"  XInput 库: {xi.name}；GetStateEx(序号100): "
          f"{'可用' if xi.get_ex else '不可用'}")
    ret, st = xi.state(0)
    print(f"  设备可读: ret={ret}{'（已就绪）' if ret == 0 else '（未就绪）'}")
    if ret != 0:
        print("  ✗ XInput 读不到设备，后续用例无意义")
        pad.close()
        return 1

    hr("3. 逐项输入验证（标准 GetState / 序号 100 GetStateEx 同时读）")
    print(f"  {'用例':<16}{'wButtons':>10}{'LT':>5}{'RT':>5}{'LX':>8}{'LY':>8}"
          f"{'RX':>8}{'RY':>8}  {'结果'}")
    print("  " + "-" * 66)
    fails = 0
    ex_only = 0

    def settle(timeout: float = 0.8) -> bool:
        """推中性报文直到所有输入归零，避免上一个用例的报文还在队列里"""
        end = time.time() + timeout
        while time.time() < end:
            pad.update(rep())
            time.sleep(0.012)
            r, s = xi.state(0)
            if (r == 0 and s.wButtons == 0 and s.bLeftTrigger == 0
                    and s.bRightTrigger == 0 and s.sThumbLX == 0
                    and s.sThumbLY == 0 and s.sThumbRX == 0 and s.sThumbRY == 0):
                return True
        return False

    for c in CASES:
        settle()
        seen = XINPUT_STATE()
        hit = False
        std_hit = False
        deadline = time.time() + 1.2
        while time.time() < deadline:
            pad.update(c["report"])
            time.sleep(0.010)
            r1, s1 = xi.state(0, ex=True)
            if r1 == 0 and c["check"](s1):
                seen, hit = s1, True
                # 同一时刻用标准 GetState 再读一次，判断该键是否也能被
                # 未文档化接口以外的方式看到（Guide 只有 Ex 能看到）
                r0, s0 = xi.state(0, ex=False)
                std_hit = (r0 == 0 and c["check"](s0))
                break
            r2, s2 = xi.state(0, ex=True)
            if r2 == 0:
                seen = s2
        rest_ok = settle()
        mark = "✓" if hit else "✗"
        if hit and not std_hit:
            mark += " (仅Ex)"
            ex_only += 1
        if hit and not rest_ok:
            mark += " 松开未归零!"
        if not hit:
            fails += 1
        print(f"  {c['name']:<16}0x{seen.wButtons:04X}{seen.bLeftTrigger:>7}"
              f"{seen.bRightTrigger:>5}{seen.sThumbLX:>8}{seen.sThumbLY:>8}"
              f"{seen.sThumbRX:>8}{seen.sThumbRY:>8}  {mark}"
              + (f"   {c['note']}" if c["note"] else ""))

    # ── SDL ──
    sdl_state = None
    if not quick:
        hr("4. SDL2 可读性（Yuzu / Steam 控制器层）")
        sdl = SDL()
        if not sdl.ok:
            print(f"  跳过：{sdl.why}")
        else:
            pad.update(rep(X.XUSB_GAMEPAD_A | X.XUSB_GAMEPAD_B, lt=255, lx=30000))
            time.sleep(0.3)
            sdl_state = sdl.dump()
            print(f"  SDL_NumJoysticks = {sdl_state['count']}")
            for p in sdl_state["pads"]:
                print(f"    [{p['index']}] {p['name']!r}  GameController={p['is_gc']}"
                      f"  打开={p['opened']}  按钮={p['buttons']}  轴={p['axes']}")
                print(f"         按下按钮={p['pressed'] or '无'}")
                print(f"         轴值={p['axis_values']}")
            if sdl_state["pads"] and sdl_state["pads"][0]["pressed"]:
                print("  → SDL 能读到按键：Steam / Yuzu 可用")
            elif sdl_state["count"]:
                print("  → 只能枚举、读不到输入（ViGEm X360 限制）")

    # ── 释放 ──
    hr("5. 设备释放")
    pad.update(rep())
    time.sleep(0.2)
    pad.close()
    time.sleep(1.2)
    r, _ = xi.state(0)
    others = []
    for i in range(1, 4):
        ri, _ = xi.state(i)
        if ri == 0:
            others.append(i)
    print(f"  关闭后再读 0 号槽: ret={r} "
          f"{'（已断开 ✓）' if r == ERROR_DEVICE_NOT_CONNECTED else '（仍然存在 ✗）'}")
    print(f"  其它槽位残留: {others if others else '无 ✓'}")
    if not quick:
        # 同进程里 SDL 会缓存枚举结果，改为单独进程重新初始化后再数
        import subprocess
        code = (
            "import ctypes,sys\n"
            "lib=ctypes.CDLL(r'D:\\Apps\\YUZU(EA)\\SDL2.dll')\n"
            "lib.SDL_Init.argtypes=[ctypes.c_uint32]\n"
            "lib.SDL_NumJoysticks.restype=ctypes.c_int\n"
            "lib.SDL_JoystickUpdate()\n"
            "lib.SDL_Init(0x2200)\n"
            "lib.SDL_JoystickUpdate()\n"
            "print(lib.SDL_NumJoysticks())\n"
        )
        try:
            out = subprocess.run([sys.executable, "-c", code],
                                 capture_output=True, text=True, timeout=30)
            n = int((out.stdout or "?").strip().splitlines()[-1])
            print(f"  关闭后新进程 SDL_NumJoysticks = {n} {'✓' if n == 0 else '✗ 仍有设备'}")
        except Exception as exc:  # noqa: BLE001
            print(f"  关闭后 SDL 复核跳过：{exc}")

    hr("汇总")
    total = len(CASES)
    print(f"  用例 {total} 项：通过 {total - fails}，失败 {fails}"
          + (f"（其中 {ex_only} 项仅 GetStateEx 可见）" if ex_only else ""))
    if fails:
        print("  失败的用例见上表 ✗ 行")
    print("\n  说明：XInput 标准 GetState 不返回 Guide(0x0400)，")
    print("        只有未文档化的序号 100 GetStateEx 能读到；")
    print("        Steam 的 Xbox 配置器读的就是 GetStateEx，因此 Guide 在 Steam 里可用，")
    print("        但纯 XInput 老游戏读不到 Guide —— 这是接口限制，不是驱动问题。")
    return fails


if __name__ == "__main__":
    sys.exit(main())

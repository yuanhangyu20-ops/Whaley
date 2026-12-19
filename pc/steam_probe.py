#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
Steam 侧真实识别测试

做法：创建 ViGEm 的 Xbox 360 虚拟手柄，持续推送按键，同时盯着
Steam 自己的日志（logs/controller.txt）看它有没有把设备加进来。

前提：Steam 正在运行（托盘里也行）。
用法：python steam_probe.py [持续时间秒，默认 12]
"""
from __future__ import annotations

import os
import re
import sys
import time

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import Yuzu_Bridge as YB  # noqa: E402
from verify_xbox import XInput, rep, X  # noqa: E402

STEAM = r"C:\Program Files (x86)\Steam"
LOG = os.path.join(STEAM, "logs", "controller.txt")
LOG_UI = os.path.join(STEAM, "logs", "controller_ui.txt")

PAT = re.compile(
    r"(?i)(xbox|045[eE]|028[eE]|0x045e|OnController|controller added|"
    r"Adding controller|Joystick|SDL|controller_ui|XInput)")


def steam_running() -> bool:
    out = os.popen('powershell -NoProfile -Command '
                   '"(Get-Process steam -ErrorAction SilentlyContinue | '
                   'Measure-Object).Count"').read().strip()
    return out not in ("", "0")


def tail_since(path: str, offset: int) -> list[str]:
    if not os.path.exists(path):
        return []
    with open(path, "rb") as fh:
        fh.seek(offset)
        raw = fh.read()
    return raw.decode("utf-8", "replace").splitlines()


def main() -> int:
    dur = float(sys.argv[1]) if len(sys.argv) > 1 else 12.0
    if not steam_running():
        print("Steam 没在运行 —— 先打开 Steam，再跑这个脚本")
        return 2

    off = os.path.getsize(LOG) if os.path.exists(LOG) else 0
    off_ui = os.path.getsize(LOG_UI) if os.path.exists(LOG_UI) else 0
    print(f"Steam 正在运行；controller.txt 起点 {off} 字节")
    print("创建 Xbox 360 虚拟手柄并循环推键 ……")

    pad = X.VirtualX360()
    xi = XInput()
    pad.update(rep(ly=-1))
    time.sleep(0.05)
    pad.update(rep())

    seq = [
        ("A", rep(X.XUSB_GAMEPAD_A)),
        ("中性", rep()),
        ("B", rep(X.XUSB_GAMEPAD_B)),
        ("中性", rep()),
        ("X", rep(X.XUSB_GAMEPAD_X)),
        ("中性", rep()),
        ("Y", rep(X.XUSB_GAMEPAD_Y)),
        ("中性", rep()),
        ("左摇杆右", rep(lx=32767)),
        ("中性", rep()),
        ("RT 满", rep(rt=255)),
        ("中性", rep()),
    ]
    t0 = time.time()
    i = 0
    while time.time() - t0 < dur:
        name, report = seq[i % len(seq)]
        pad.update(report)
        ret, st = xi.state(0)
        if i < len(seq):
            print(f"  推 {name:<8} → XInput btn=0x{st.wButtons:04X} LX={st.sThumbLX}")
        time.sleep(0.15)
        i += 1

    pad.close()
    print("手柄已销毁，等待 Steam 写日志 ……")
    time.sleep(2.0)

    new = tail_since(LOG, off)
    new_ui = tail_since(LOG_UI, off_ui)
    hits = [ln for ln in new if PAT.search(ln)]
    print(f"\ncontroller.txt 新增 {len(new)} 行，命中关键词 {len(hits)} 行：")
    for ln in hits[-25:]:
        print("  " + ln.strip()[:200])
    if new_ui:
        print(f"\ncontroller_ui.txt 新增 {len(new_ui)} 行（末 10 行）：")
        for ln in new_ui[-10:]:
            print("  " + ln.strip()[:200])
    if not hits and not new_ui:
        print("  没有任何新增日志。Steam 可能没在看手柄，或者日志缓冲未刷盘。")
    return 0


if __name__ == "__main__":
    sys.exit(main())

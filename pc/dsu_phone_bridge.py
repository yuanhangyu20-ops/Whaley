# -*- coding: utf-8 -*-
"""
DSUController（手机）→ 虚拟 DualShock 4 + Cemuhook 体感服务
==========================================================

为什么不直接用 DSU Manager：
    DSU Manager 生成的是虚拟 **Xbox 360 (XInput)** 手柄，yuzu 内置的 SDL2 把
    它误判成 "3DRUDDER"（报 Unexpected controller element crc），读到的按键
    恒为 0。实测 ViGEm 的 **DS4** 目标能被 yuzu 的 SDL 正常识别，所以这里自己
    连手机、自己解码、自己生成 DS4。

手机 App 的 80 字节 payload 布局（全部经真机按压实测验证）：
    0      slot
    1      slot_state
    2      model
    3      battery
    4..9   mac
    10     battery level
    11     is_active
    12..15 packet_number (u32)
    16     mask1: bit0 share / bit1 L3 / bit2 R3 / bit3 options(Plus)
                  bit4 Up / bit5 Right / bit6 Down / bit7 Left
    17     mask2: bit7 Square(手机X) / bit6 Cross(手机A) / bit5 Circle(手机B)
                  bit4 Triangle(手机Y) / bit3 R1(RB) / bit2 L1(LB)
                  bit1 R2(RT) / bit0 L2(LT)
    18     home (按下为 0xFF)
    20     right stick Y
    21     right stick X
    22     left  stick Y
    23     left  stick X        (0..255，中心 0x80)
    48..55 motion timestamp (u64, 微秒)
    56..67 accelerometer  3 × float32 (g)
    68..79 gyroscope      3 × float32 (deg/s)

用法：
    python dsu_phone_bridge.py --phone 10.74.122.132
    python dsu_phone_bridge.py --no-swap        # 关掉 ABXY 交叉映射
"""

from __future__ import annotations

import argparse
import os
import socket
import struct
import sys
import threading
import time
import zlib

HERE = os.path.dirname(os.path.abspath(__file__))
if HERE not in sys.path:
    sys.path.insert(0, HERE)

import Yuzu_Bridge as YB  # noqa: E402

DSU_HDR = struct.Struct("<4sHHIII")
DSU_MAGIC = b"DSUC"
DSU_VERSION = 1001
MSG_VERSION = 0x100000
MSG_DATA = 0x100002
PAD_ID = 0x0BADF00D

SUB_KEEPALIVE = 0.25      # 手机端 remoteTimeout = 5s，这里 4 倍冗余
PRINT_EVERY = 2.0


def dsu_client_packet(msg_type: int, payload: bytes = b"") -> bytes:
    """按 DSUController 反编译出的格式构造请求包。"""
    header = DSU_HDR.pack(DSU_MAGIC, DSU_VERSION, len(payload) + 4,
                          0, PAD_ID, msg_type)
    raw = header + payload
    return header[:8] + struct.pack("<I", zlib.crc32(raw) & 0xFFFFFFFF) + raw[12:]


def decode_payload(p: bytes) -> dict:
    """80 字节 payload → SharedState.update_from_app 需要的字典。"""
    m1, m2, home = p[16], p[17], p[18]

    b = 0
    if m1 & 0x01:
        b |= YB.B_VIEW          # share  → Switch Minus
    if m1 & 0x02:
        b |= YB.B_L3
    if m1 & 0x04:
        b |= YB.B_R3
    if m1 & 0x08:
        b |= YB.B_MENU          # options → Switch Plus
    if m1 & 0x10:
        b |= YB.B_UP
    if m1 & 0x20:
        b |= YB.B_RIGHT
    if m1 & 0x40:
        b |= YB.B_DOWN
    if m1 & 0x80:
        b |= YB.B_LEFT
    if m2 & 0x80:
        b |= YB.B_X             # square   ← 手机 X（左）
    if m2 & 0x40:
        b |= YB.B_A             # cross    ← 手机 A（下）
    if m2 & 0x20:
        b |= YB.B_B             # circle   ← 手机 B（右）
    if m2 & 0x10:
        b |= YB.B_Y             # triangle ← 手机 Y（上）
    if m2 & 0x08:
        b |= YB.B_RB            # r1
    if m2 & 0x04:
        b |= YB.B_LB            # l1
    if m2 & 0x02:
        b |= YB.B_RT            # r2
    if m2 & 0x01:
        b |= YB.B_LT            # l2

    ax, ay, az = struct.unpack_from("<fff", p, 56)
    gx, gy, gz = struct.unpack_from("<fff", p, 68)

    return {
        "buttons": b,
        # 扳机在 mask 里只有 0/1，直接给满量程
        "lt": 1.0 if (b & YB.B_LT) else 0.0,
        "rt": 1.0 if (b & YB.B_RT) else 0.0,
        "lx": (p[23] - 128) / 128.0,
        "ly": (p[22] - 128) / 128.0,
        "rx": (p[21] - 128) / 128.0,
        "ry": (p[20] - 128) / 128.0,
        "gx": gx, "gy": gy, "gz": gz,
        "ax": ax, "ay": ay, "az": az,
        "seq": struct.unpack_from("<I", p, 12)[0],
        "switch_mode": True,
        "motion_enabled": True,
        "has_quat": False,
        "home": home > 128,
    }


class PhoneDSUClient(threading.Thread):
    """以 DSU 客户端身份连手机，把每一帧解码进 SharedState。"""

    daemon = True

    def __init__(self, state: YB.SharedState, host: str, port: int = 26760):
        super().__init__(name="phone-dsu")
        self.state = state
        self.addr = (host, port)
        self.stop_event = threading.Event()
        self.packets = 0
        self.last_rx = 0.0
        self.last_err = ""

    def run(self) -> None:
        sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        sock.settimeout(0.2)
        sub = dsu_client_packet(MSG_DATA, bytes([1, 1]) + b"DSU001")
        try:
            sock.sendto(dsu_client_packet(MSG_VERSION), self.addr)
            try:
                sock.recvfrom(1024)
            except socket.timeout:
                pass
            print(f"[DSU] 已连接手机 {self.addr[0]}:{self.addr[1]}，开始订阅")
            last_sub = 0.0
            while not self.stop_event.is_set():
                now = time.monotonic()
                if now - last_sub > SUB_KEEPALIVE:
                    sock.sendto(sub, self.addr)
                    last_sub = now
                try:
                    data, _ = sock.recvfrom(2048)
                except socket.timeout:
                    continue
                except OSError as exc:
                    self.last_err = str(exc)
                    time.sleep(0.05)
                    continue
                # 手机回包用 "DSUS"，本机请求用 "DSUC" —— 两种都接受
                if len(data) < 100 or data[:4] not in (b"DSUC", b"DSUS"):
                    continue
                if DSU_HDR.unpack_from(data, 0)[5] != MSG_DATA:
                    continue
                self.state.update_from_app(decode_payload(data[20:100]))
                self.packets += 1
                self.last_rx = time.monotonic()
                time.sleep(0.002)
        finally:
            sock.close()

    def stop(self) -> None:
        self.stop_event.set()


def main() -> int:
    ap = argparse.ArgumentParser(description="DSUController → 虚拟 DS4 + 体感")
    ap.add_argument("--phone", default="10.74.122.132", help="手机 IP")
    ap.add_argument("--phone-port", type=int, default=26760)
    ap.add_argument("--dsu-port", type=int, default=26760,
                    help="本机给 yuzu 用的 Cemuhook 端口")
    ap.add_argument("--no-swap", action="store_true",
                    help="关闭 ABXY 交叉映射（手机 A 直接落到 DS4 Cross）")
    args = ap.parse_args()

    if not YB.check_vigem_service():
        print("[错误] ViGEmBus 驱动服务未运行，请先安装/启动它")
        return 1

    state = YB.SharedState()
    gamepad = YB.VirtualDS4()
    print("[手柄] 虚拟 DualShock 4 已创建，yuzu 里应显示 PS4 Controller")

    stop = threading.Event()
    dsu = YB.DSUServer(state, port=args.dsu_port)
    dsu.start()
    print(f"[体感] Cemuhook 服务已在 0.0.0.0:{args.dsu_port} 监听")

    client = PhoneDSUClient(state, args.phone, args.phone_port)
    client.start()

    pad = threading.Thread(target=YB.pad_loop, name="pad",
                           args=(gamepad, state, stop), kwargs={"swap_abxy": not args.no_swap},
                           daemon=True)
    pad.start()

    try:
        last = 0.0
        while True:
            time.sleep(0.5)
            now = time.monotonic()
            if now - last >= PRINT_EVERY:
                last = now
                s = state.snapshot()
                age = now - s["last_rx_time"] if s["last_rx_time"] else -1
                print(f"[状态] 收包={client.packets} DSU客户端={dsu.client_count} "
                      f"按键=0x{s['buttons']:04X} L=({s['lx']:+.2f},{s['ly']:+.2f}) "
                      f"R=({s['rx']:+.2f},{s['ry']:+.2f}) "
                      f"GYRO=({s['gx']:+.1f},{s['gy']:+.1f},{s['gz']:+.1f}) "
                      f"ACC=({s['ax']:+.2f},{s['ay']:+.2f},{s['az']:+.2f}) "
                      f"静默={age:.1f}s")
                if age > 3.0 and client.packets:
                    print("[警告] 手机 3 秒没有数据 —— 请确认 App 在前台、屏幕常亮")
    except KeyboardInterrupt:
        print("\n[退出] 正在关闭…")
    finally:
        stop.set()
        client.stop()
        dsu.stop()
        gamepad.close()
    return 0


if __name__ == "__main__":
    sys.exit(main())

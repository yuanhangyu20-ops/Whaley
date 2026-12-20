# -*- coding: utf-8 -*-
"""
鲸小游桥接 · 图形界面

用 tkinter（Python 标准库，无需额外依赖）做控制面板。

设计原则
────────
· 深色科技风，蓝色主强调；绿=正常、黄=等待、红=异常
· 一眼看出「手机连没连上」「Steam/Yuzu 认到的模式」「体感开没开」
· 日志收进「事件」区：默认只留最近一条，需要时再展开全部
· 出错时给明确中文提示，而不是抛英文堆栈
"""
from __future__ import annotations

import os
import queue
import sys
import threading
import time
import tkinter as tk
from tkinter import messagebox

try:
    from tray import TrayIcon          # 纯 ctypes 托盘，无第三方依赖
except Exception:                      # 非 Windows 或打包缺文件时退化
    TrayIcon = None                    # type: ignore

# 背景 / 前景配色（鲸鱼蓝）
BG        = "#0F1720"
CARD_BG   = "#16202B"
CARD_EDGE = "#22303F"
FG        = "#E8F1FA"
FG_DIM    = "#7E93AA"
FG_MUTE   = "#5A6B7D"
ACCENT    = "#1E94FD"
ACCENT_DK = "#0B6FD0"
OK_COLOR  = "#3DDC84"
WARN      = "#FFB020"
ERR       = "#FF5C5C"

# 紧凑模式下不显示的日志前缀（纯技术噪音）
_NOISE_PREFIX = ("[DBG]", "[DSU-RAW]", "[发现]", "[检查]")
_NOISE_SUBSTR = ("等待手机数据", "已发送启动抖动", "服务端已启动",
                 "线程结束")


class _QueueWriter:
    """把 write() 的内容塞进队列，由 GUI 线程消费（线程安全）"""

    def __init__(self, q: queue.Queue, mirror=None):
        self.q = q
        self.mirror = mirror

    def write(self, s):
        if not s:
            return 0
        try:
            self.q.put(s)
        except Exception:
            pass
        if self.mirror is not None:
            try:
                self.mirror.write(s)
            except Exception:
                pass
        return len(s)

    def flush(self):
        if self.mirror is not None:
            try:
                self.mirror.flush()
            except Exception:
                pass

    def isatty(self):
        return False


class BridgeGUI:
    REFRESH_MS = 200
    LOG_MAX_LINES = 800

    def __init__(self, service, title: str | None = None):
        self.svc = service
        self.log_queue: queue.Queue = queue.Queue()
        self._expanded = False
        self._last_event = "等待启动桥接服务"
        self._last_event_kind = "dim"

        self.root = tk.Tk()
        self.root.title(title or "鲸小游 · 手柄桥接")
        self.root.configure(bg=BG)
        self.root.geometry("640x516")
        self.root.minsize(560, 486)
        try:
            self.root.tk.call("tk", "scaling", 1.15)
        except Exception:
            pass

        try:
            from Yuzu_Bridge import __version__
        except Exception:
            __version__ = "?"
        self._version = __version__

        self._build()
        self._tray = None
        self._tray_ok = False
        self._setup_tray()
        self.root.protocol("WM_DELETE_WINDOW", self._on_close)
        self.root.after(self.REFRESH_MS, self._tick)
        self.root.after(120, self._pump_log)

    # ─────────────────────────── 构建界面 ───────────────────────────
    def _build(self):
        outer = tk.Frame(self.root, bg=BG)
        outer.pack(fill="both", expand=True, padx=16, pady=14)

        # ── 头部 ──
        head = tk.Frame(outer, bg=BG)
        head.pack(fill="x")

        left = tk.Frame(head, bg=BG)
        left.pack(side="left", anchor="w")
        tk.Label(left, text="鲸小游", font=("Microsoft YaHei UI", 17, "bold"),
                 bg=BG, fg=FG).pack(side="left")
        tk.Label(left, text=" · 手柄桥接 ", font=("Microsoft YaHei UI", 12),
                 bg=BG, fg=FG_DIM).pack(side="left")
        tk.Label(left, text=f"v{self._version}", font=("Consolas", 10),
                 bg=BG, fg=FG_MUTE).pack(side="left")

        self.lamp = tk.Canvas(head, width=12, height=12, bg=BG,
                              highlightthickness=0)
        self.lamp.pack(side="right", padx=(8, 0))
        self.lamp_id = self.lamp.create_oval(2, 2, 11, 11, fill=WARN, outline="")
        self.status_lbl = tk.Label(head, text="正在启动…",
                                   font=("Microsoft YaHei UI", 10, "bold"),
                                   bg=BG, fg=FG_DIM)
        self.status_lbl.pack(side="right")

        tk.Label(outer, text="手机虚拟手柄 → PC 虚拟 Xbox / PS4 手柄 + DSU 体感",
                 font=("Microsoft YaHei UI", 9), bg=BG, fg=FG_MUTE,
                 anchor="w").pack(fill="x", pady=(2, 10))

        # ── 连接卡片 ──
        card = tk.Frame(outer, bg=CARD_BG, highlightbackground=CARD_EDGE,
                        highlightthickness=1)
        card.pack(fill="x")
        inner = tk.Frame(card, bg=CARD_BG)
        inner.pack(fill="x", padx=16, pady=14)

        row1 = tk.Frame(inner, bg=CARD_BG)
        row1.pack(fill="x")
        self.phone_lbl = tk.Label(row1, text="手机 离线",
                                  font=("Microsoft YaHei UI", 14, "bold"),
                                  bg=CARD_BG, fg=FG_MUTE)
        self.phone_lbl.pack(side="left")
        self.ip_lbl = tk.Label(row1, text="—", font=("Consolas", 11),
                               bg=CARD_BG, fg=ACCENT)
        self.ip_lbl.pack(side="right")

        row2 = tk.Frame(inner, bg=CARD_BG)
        row2.pack(fill="x", pady=(6, 0))
        self.hint_lbl = tk.Label(
            row2, text="在手机上填上面的地址，或点「自动搜索电脑」",
            font=("Microsoft YaHei UI", 9), bg=CARD_BG, fg=FG_MUTE)
        self.hint_lbl.pack(side="left")

        tk.Frame(inner, bg=CARD_EDGE, height=1).pack(fill="x", pady=12)

        # ── 指标网格 3 列 × 2 行 ──
        grid = tk.Frame(inner, bg=CARD_BG)
        grid.pack(fill="x")
        for c in range(3):
            grid.columnconfigure(c, weight=1, uniform="kpi")

        self.m_mode = self._kpi(grid, 0, 0, "输出模式")
        self.m_clients = self._kpi(grid, 0, 1, "DSU 客户端")
        self.m_push = self._kpi(grid, 0, 2, "已推送")
        self.m_motion = self._kpi(grid, 1, 0, "体感")
        self.m_abxy = self._kpi(grid, 1, 1, "ABXY")
        self.m_anchor = self._kpi(grid, 1, 2, "姿态误差")
        self.m_adv = self._kpi(grid, 2, 0, "告知手机的地址")
        self.m_peer = self._kpi(grid, 2, 1, "手机 IP")

        # ── 事件区（默认一行，可展开） ──
        ev_head = tk.Frame(outer, bg=BG)
        ev_head.pack(fill="x", pady=(14, 4))
        tk.Label(ev_head, text="最近事件", font=("Microsoft YaHei UI", 10),
                 bg=BG, fg=FG_DIM).pack(side="left")
        self.expand_btn = tk.Button(
            ev_head, text="展开日志", command=self._toggle_log,
            font=("Microsoft YaHei UI", 9), bg=CARD_BG, fg=FG_DIM,
            activebackground=CARD_EDGE, activeforeground=FG,
            relief="flat", bd=0, padx=10, pady=3, cursor="hand2",
            highlightthickness=0)
        self.expand_btn.pack(side="right")
        self.open_btn = tk.Button(
            ev_head, text="日志文件", command=self._open_log,
            font=("Microsoft YaHei UI", 9), bg=CARD_BG, fg=FG_DIM,
            activebackground=CARD_EDGE, activeforeground=FG,
            relief="flat", bd=0, padx=10, pady=3, cursor="hand2",
            highlightthickness=0)
        self.open_btn.pack(side="right", padx=(0, 6))

        self.evt = tk.Label(outer, text=self._last_event, anchor="w",
                            font=("Microsoft YaHei UI", 9), bg=BG, fg=FG_DIM,
                            justify="left")
        self.evt.pack(fill="x")

        # 展开后的详细日志（默认不占空间）
        self.log_box = tk.Frame(outer, bg=CARD_BG, highlightbackground=CARD_EDGE,
                                highlightthickness=1)
        self.log_text = tk.Text(
            self.log_box, height=11, bg="#0C141C", fg="#B9CBDD",
            insertbackground=FG, font=("Consolas", 9), relief="flat",
            wrap="word", padx=10, pady=8, state="disabled")
        sb = tk.Scrollbar(self.log_box, command=self.log_text.yview,
                          bg=CARD_BG, troughcolor=CARD_BG, width=10,
                          bd=0, highlightthickness=0, relief="flat")
        self.log_text.configure(yscrollcommand=sb.set)
        sb.pack(side="right", fill="y")
        self.log_text.pack(side="left", fill="both", expand=True)

        # ── 底部按钮 ──
        foot = tk.Frame(outer, bg=BG)
        foot.pack(fill="x", side="bottom", pady=(12, 0))
        self._footer = foot

        self.toggle_btn = tk.Button(
            foot, text="启动桥接", command=self._toggle,
            font=("Microsoft YaHei UI", 11, "bold"), bg=ACCENT, fg="#FFFFFF",
            activebackground=ACCENT_DK, activeforeground="#FFFFFF",
            relief="flat", bd=0, padx=22, pady=8, cursor="hand2",
            highlightthickness=0)
        self.toggle_btn.pack(side="left")

        tk.Button(foot, text="隐藏到托盘", command=self._hide_to_tray,
                  font=("Microsoft YaHei UI", 9), bg=CARD_BG, fg=FG_DIM,
                  activebackground=CARD_EDGE, activeforeground=FG,
                  relief="flat", bd=0, padx=14, pady=8, cursor="hand2",
                  highlightthickness=0).pack(side="right")

    def _kpi(self, parent, row: int, col: int, label: str) -> tk.Label:
        cell = tk.Frame(parent, bg=CARD_BG)
        cell.grid(row=row, column=col, sticky="w", pady=5,
                  padx=(0 if col == 0 else 10, 0))
        tk.Label(cell, text=label, font=("Microsoft YaHei UI", 8),
                 bg=CARD_BG, fg=FG_MUTE, anchor="w").pack(fill="x")
        value = tk.Label(cell, text="—", font=("Microsoft YaHei UI", 12, "bold"),
                         bg=CARD_BG, fg=FG, anchor="w")
        value.pack(fill="x")
        return value

    # ─────────────────────────── 交互 ───────────────────────────
    def _toggle_log(self):
        self._expanded = not self._expanded
        if self._expanded:
            self.log_box.pack(fill="both", expand=True, pady=(6, 0),
                              before=self._footer)
            self.expand_btn.configure(text="收起日志")
            self.root.geometry("640x806")
            self.log_text.see("end")
        else:
            self.log_box.pack_forget()
            self.expand_btn.configure(text="展开日志")
            self.root.geometry("640x516")

    def _open_log(self):
        try:
            from Yuzu_Bridge import LOG_PATH
            if os.path.isfile(LOG_PATH):
                os.startfile(LOG_PATH)
            else:
                messagebox.showinfo("提示", "日志文件尚未生成")
        except Exception as e:
            messagebox.showerror("无法打开", str(e))

    def _toggle(self):
        if self.svc.running:
            self.svc.stop()
            self.log_queue.put("桥接已停止。\n")
            self.toggle_btn.configure(text="启动桥接")
            self.status_lbl.configure(text="已停止", fg=FG_DIM)
            self.lamp.itemconfigure(self.lamp_id, fill=WARN)
        else:
            self.toggle_btn.configure(text="停止桥接")
            self.status_lbl.configure(text="正在启动…", fg=FG_DIM)
            self._start_service_async()

    def _start_service_async(self):
        def work():
            ok = self.svc.start()
            if not ok:
                self.log_queue.put(f"[错误] 启动失败: {self.svc.error}\n")
            else:
                self.log_queue.put("[信息] 桥接服务已启动\n")
        threading.Thread(target=work, daemon=True).start()

    # ─────────────────────────── 日志 ───────────────────────────
    def log_write(self, text: str):
        self.log_text.configure(state="normal")
        self.log_text.insert("end", text)
        lines = int(self.log_text.index("end-1c").split(".")[0])
        if lines > self.LOG_MAX_LINES:
            self.log_text.delete("1.0", f"{lines - self.LOG_MAX_LINES}.0")
        self.log_text.see("end")
        self.log_text.configure(state="disabled")
        self._maybe_event(text)

    def _maybe_event(self, text: str):
        """挑出一条能代表当前状态的事件，显示在紧凑行"""
        for raw in text.splitlines():
            line = raw.strip()
            if not line:
                continue
            if any(b in line for b in ("错误", "失败", "异常", "[警告]")):
                self._set_event(line, "err")
                continue
            if line.startswith("[RX] 手机已连接"):
                self._set_event("手机已连接 —— 可以在 PC 上按手机手柄了", "ok")
            elif line.startswith("[PAD] 虚拟手柄就绪") or \
                    line.startswith("[PAD] 输出模式"):
                self._set_event(line.split("] ", 1)[-1], "ok")
            elif line.startswith("[DSU] Yuzu 已订阅"):
                self._set_event("Yuzu 已订阅体感通道", "ok")
            elif line.startswith("[信息]"):
                self._set_event(line.split("] ", 1)[-1], "ok")
            elif line.startswith(_NOISE_PREFIX) or any(
                    s in line for s in _NOISE_SUBSTR):
                continue
            else:
                self._set_event(line, "dim")

    def _set_event(self, text: str, kind: str):
        color = {"err": ERR, "ok": OK_COLOR, "dim": FG_DIM}.get(kind, FG_DIM)
        self._last_event, self._last_event_kind = text, kind
        try:
            self.evt.configure(text=text, fg=color)
        except Exception:
            pass

    def _pump_log(self):
        try:
            while True:
                self.log_write(self.log_queue.get_nowait())
        except queue.Empty:
            pass
        except Exception:
            pass
        self.root.after(120, self._pump_log)

    # ─────────────────────────── 刷新 ───────────────────────────
    def _tick(self):
        try:
            self._refresh()
        except Exception:
            pass
        self._poll_tray()
        self.root.after(self.REFRESH_MS, self._tick)

    def _refresh(self):
        st = self.svc.snapshot()

        if not st.get("running"):
            self.lamp.itemconfigure(self.lamp_id, fill=WARN)
            self.status_lbl.configure(text="已停止", fg=FG_DIM)
            self.toggle_btn.configure(text="启动桥接")
            self.phone_lbl.configure(text="手机 离线", fg=FG_MUTE)
            return

        if self.toggle_btn.cget("text") != "停止桥接":
            self.toggle_btn.configure(text="停止桥接")

        online = st.get("online", False)
        clients = st.get("dsu_clients", 0)

        if online and clients > 0:
            self.lamp.itemconfigure(self.lamp_id, fill=OK_COLOR)
            self.status_lbl.configure(text="一切就绪", fg=OK_COLOR)
        elif online:
            self.lamp.itemconfigure(self.lamp_id, fill=OK_COLOR)
            self.status_lbl.configure(text="手机已连接", fg=OK_COLOR)
        else:
            self.lamp.itemconfigure(self.lamp_id, fill=WARN)
            self.status_lbl.configure(text="等待手机连接", fg=WARN)

        self.phone_lbl.configure(
            text="手机 在线" if online else "手机 离线",
            fg=OK_COLOR if online else FG_MUTE)

        # IP:端口（用服务启动时缓存的列表；以前每次刷新都现算，
        # get_all_lan_ips 里带 1 秒 join，界面会周期性卡顿）
        ips = st.get("local_ips") or []
        adv = st.get("advertised_ip") or ""
        self.ip_lbl.configure(
            text=f"{ips[0]} : {st['port']}" if ips else "(未检测到局域网 IP)")

        # 指标
        self.m_mode.configure(text=st.get("mode", "—"))
        self.m_clients.configure(
            text=str(clients),
            fg=OK_COLOR if clients else FG_DIM)
        self.m_push.configure(text=f"{st.get('pps', 0):,}")
        self.m_motion.configure(
            text="开启" if st.get("motion") else "关闭",
            fg=OK_COLOR if st.get("motion") else FG_DIM)
        abxy = "Switch 交叉" if st.get("out_mode") == 3 else "直通"
        self.m_abxy.configure(text=abxy, fg=FG)
        if st.get("has_quat"):
            self.m_anchor.configure(text=f"{st.get('err_deg', 0):.1f}°", fg=FG)
        else:
            self.m_anchor.configure(text="—", fg=FG_MUTE)
        self.m_adv.configure(
            text=adv or "—",
            fg=OK_COLOR if (adv and adv in ips) else (WARN if adv else FG_MUTE))
        peer = st.get("peer_ip") or "—"
        self.m_peer.configure(text=peer, fg=FG if peer != "—" else FG_MUTE)

    # ─────────────────────────── 托盘 ───────────────────────────
    def _setup_tray(self):
        """建托盘图标；建不起来就不启用「隐藏到托盘」，避免窗口找不回来。"""
        if TrayIcon is None:
            return
        try:
            tray = TrayIcon(f"鲸小游桥接 r{self._version} · 双击显示面板")
            self._tray_ok = bool(tray.start())
            self._tray = tray if self._tray_ok else None
        except Exception:
            self._tray = None
            self._tray_ok = False

    def _poll_tray(self):
        if self._tray is None:
            return
        for _ in range(8):                      # 每次最多处理 8 个事件
            ev = self._tray.poll()
            if ev is None:
                return
            if ev == "show":
                self._show_window()
            elif ev == "exit":
                self._on_close()
                return

    def _hide_to_tray(self):
        if not self._tray_ok:
            self.root.iconify()                 # 没托盘：退化成最小化，绝不隐身
            return
        self.root.withdraw()
        try:
            self._tray.notify("鲸小游桥接", "已隐藏到托盘：双击图标恢复，右键可退出。")
        except Exception:
            pass

    def _show_window(self):
        self.root.deiconify()
        self.root.lift()
        try:
            self.root.attributes("-topmost", True)
            self.root.after(300, lambda: self.root.attributes("-topmost", False))
        except Exception:
            pass
        try:
            self.root.focus_force()
        except Exception:
            pass

    # ─────────────────────────── 关闭 ───────────────────────────
    def _on_close(self):
        try:
            self.svc.stop()
        except Exception:
            pass
        if self._tray is not None:
            try:
                self._tray.destroy()
            except Exception:
                pass
            self._tray = None
        self.root.destroy()

    def run(self):
        self.root.mainloop()


def main() -> int:
    from Yuzu_Bridge import BridgeService
    svc = BridgeService()
    app = BridgeGUI(svc)
    app.run()
    return 0


if __name__ == "__main__":
    sys.exit(main())

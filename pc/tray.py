"""系统托盘图标（纯 ctypes 实现，无需第三方依赖）。

之所以自己写而不是用 pystray：exe 用 PyInstaller 单文件打包，
多一个依赖就多一个打包坑，而这里只需要 Shell_NotifyIconW 一个 API。

用法::

    tray = TrayIcon("鲸小游桥接")
    if tray.start():
        ...
    while True:
        ev = tray.poll()          # "show" / "exit" / None
        ...

托盘窗口跑在独立线程里，通过 queue 把点击事件交给调用方，
调用方负责在 UI 线程里处理（Tk 不是线程安全的）。
"""

from __future__ import annotations

import os
import queue
import sys
import threading
from typing import Optional

import ctypes
from ctypes import wintypes as w

# ─────────────────────────── Win32 常量 ───────────────────────────
WM_DESTROY = 0x0002
WM_COMMAND = 0x0111
WM_NULL = 0x0000
WM_LBUTTONUP = 0x0202
WM_LBUTTONDBLCLK = 0x0203
WM_RBUTTONUP = 0x0205
WM_CONTEXTMENU = 0x007B
WM_APP = 0x8000
WM_TRAY = WM_APP + 1          # 托盘回调消息

NIF_MESSAGE = 0x01
NIF_ICON = 0x02
NIF_TIP = 0x04
NIF_INFO = 0x10
NIM_ADD = 0
NIM_MODIFY = 1
NIM_DELETE = 2

MF_STRING = 0x0000
MF_SEPARATOR = 0x0800
TPM_RIGHTBUTTON = 0x0002
TPM_RETURNCMD = 0x0100
TPM_NONOTIFY = 0x0080

LR_LOADFROMFILE = 0x0010
LR_DEFAULTSIZE = 0x0040
IMAGE_ICON = 1
IDI_APPLICATION = 32512
HWND_MESSAGE = w.HWND(-3)

MENU_SHOW = 1001
MENU_EXIT = 1002


# ─────────────────────────── 结构体 ───────────────────────────
class GUID(ctypes.Structure):
    _fields_ = [
        ("Data1", w.DWORD),
        ("Data2", w.WORD),
        ("Data3", w.WORD),
        ("Data4", ctypes.c_ubyte * 8),
    ]


class NOTIFYICONDATAW(ctypes.Structure):
    """Vista+ 布局。cbSize 用 sizeof 自身，系统按此长度解析。"""

    _fields_ = [
        ("cbSize", w.DWORD),
        ("hWnd", w.HWND),
        ("uID", w.UINT),
        ("uFlags", w.UINT),
        ("uCallbackMessage", w.UINT),
        ("hIcon", w.HICON),
        ("szTip", w.WCHAR * 128),
        ("dwState", w.DWORD),
        ("dwStateMask", w.DWORD),
        ("szInfo", w.WCHAR * 256),
        ("uTimeoutOrVersion", w.UINT),
        ("szInfoTitle", w.WCHAR * 64),
        ("dwInfoFlags", w.DWORD),
        ("guidItem", GUID),
        ("hBalloonIcon", w.HICON),
    ]


class WNDCLASSW(ctypes.Structure):
    _fields_ = [
        ("style", w.UINT),
        ("lpfnWndProc", ctypes.c_void_p),
        ("cbClsExtra", ctypes.c_int),
        ("cbWndExtra", ctypes.c_int),
        ("hInstance", w.HINSTANCE),
        ("hIcon", w.HICON),
        ("hCursor", w.HANDLE),
        ("hbrBackground", w.HBRUSH),
        ("lpszMenuName", w.LPCWSTR),
        ("lpszClassName", w.LPCWSTR),
    ]


class MSG(ctypes.Structure):
    _fields_ = [
        ("hwnd", w.HWND),
        ("message", w.UINT),
        ("wParam", w.WPARAM),
        ("lParam", w.LPARAM),
        ("time", w.DWORD),
        ("pt", w.POINT),
    ]


WNDPROC = ctypes.WINFUNCTYPE(ctypes.c_ssize_t, w.HWND, w.UINT, w.WPARAM, w.LPARAM)

# ─────────────────────── 函数原型（必须声明） ───────────────────────
# 不声明 argtypes 时 ctypes 会把 Python int 当 C int（32 位）传，
# HWND / LPARAM 在 x64 上会被截断——DefWindowProcW 直接抛 OverflowError。
_u32 = ctypes.WinDLL("user32", use_last_error=True)
_shell = ctypes.WinDLL("shell32", use_last_error=True)
_k32 = ctypes.WinDLL("kernel32", use_last_error=True)

_u32.RegisterWindowMessageW.argtypes = [w.LPCWSTR]
_u32.RegisterWindowMessageW.restype = w.UINT
_u32.RegisterClassW.argtypes = [ctypes.POINTER(WNDCLASSW)]
_u32.RegisterClassW.restype = w.UINT
_u32.CreateWindowExW.argtypes = [
    w.DWORD, w.LPCWSTR, w.LPCWSTR, w.DWORD,
    ctypes.c_int, ctypes.c_int, ctypes.c_int, ctypes.c_int,
    w.HWND, w.HMENU, w.HINSTANCE, ctypes.c_void_p,
]
_u32.CreateWindowExW.restype = w.HWND
_u32.DefWindowProcW.argtypes = [w.HWND, w.UINT, w.WPARAM, w.LPARAM]
_u32.DefWindowProcW.restype = ctypes.c_ssize_t
_u32.LoadImageW.argtypes = [w.HINSTANCE, w.LPCWSTR, w.UINT,
                            ctypes.c_int, ctypes.c_int, w.UINT]
_u32.LoadImageW.restype = w.HANDLE
_u32.LoadIconW.argtypes = [w.HINSTANCE, w.LPCWSTR]
_u32.LoadIconW.restype = w.HICON
_u32.GetMessageW.argtypes = [ctypes.POINTER(MSG), w.HWND, w.UINT, w.UINT]
_u32.GetMessageW.restype = ctypes.c_int
_u32.TranslateMessage.argtypes = [ctypes.POINTER(MSG)]
_u32.TranslateMessage.restype = w.BOOL
_u32.DispatchMessageW.argtypes = [ctypes.POINTER(MSG)]
_u32.DispatchMessageW.restype = ctypes.c_ssize_t
_u32.PostMessageW.argtypes = [w.HWND, w.UINT, w.WPARAM, w.LPARAM]
_u32.PostMessageW.restype = w.BOOL
_u32.PostQuitMessage.argtypes = [ctypes.c_int]
_u32.PostQuitMessage.restype = None
_u32.CreatePopupMenu.argtypes = []
_u32.CreatePopupMenu.restype = w.HMENU
_u32.AppendMenuW.argtypes = [w.HMENU, w.UINT, ctypes.c_size_t, w.LPCWSTR]
_u32.AppendMenuW.restype = w.BOOL
_u32.SetForegroundWindow.argtypes = [w.HWND]
_u32.SetForegroundWindow.restype = w.BOOL
_u32.GetCursorPos.argtypes = [ctypes.POINTER(w.POINT)]
_u32.GetCursorPos.restype = w.BOOL
_u32.TrackPopupMenu.argtypes = [w.HMENU, w.UINT, ctypes.c_int, ctypes.c_int,
                                ctypes.c_int, w.HWND, ctypes.c_void_p]
_u32.TrackPopupMenu.restype = w.UINT
_u32.DestroyMenu.argtypes = [w.HMENU]
_u32.DestroyMenu.restype = w.BOOL

_shell.Shell_NotifyIconW.argtypes = [w.DWORD, ctypes.POINTER(NOTIFYICONDATAW)]
_shell.Shell_NotifyIconW.restype = w.BOOL

_k32.GetModuleHandleW.argtypes = [w.LPCWSTR]
_k32.GetModuleHandleW.restype = w.HINSTANCE


def _res(name: str) -> str:
    """PyInstaller 单文件运行时资源在 sys._MEIPASS 下。"""
    base = getattr(sys, "_MEIPASS", os.path.dirname(os.path.abspath(__file__)))
    return os.path.join(base, name)


class TrayIcon:
    """托盘图标。start() 后调用 poll() 取事件。"""

    def __init__(self, tooltip: str = "鲸小游桥接",
                 icon_path: Optional[str] = None, on_error=None):
        self._tooltip = tooltip[:127]
        self._icon_path = icon_path
        self._on_error = on_error
        self._events: "queue.Queue[str]" = queue.Queue()
        self._hwnd: Optional[int] = None
        self._nid: Optional[NOTIFYICONDATAW] = None
        self._ready = threading.Event()
        self._stop = threading.Event()
        self._thread: Optional[threading.Thread] = None
        self._added = False
        self._ok = False
        self._taskbar_created = 0
        self._proc = None

    # ─────────────────────── 对外接口 ───────────────────────
    @property
    def ok(self) -> bool:
        return self._ok

    def start(self, timeout: float = 3.0) -> bool:
        self._thread = threading.Thread(
            target=self._run, name="tray", daemon=True)
        self._thread.start()
        self._ready.wait(timeout)
        return self._ok

    def poll(self) -> Optional[str]:
        try:
            return self._events.get_nowait()
        except queue.Empty:
            return None

    def notify(self, title: str, text: str) -> None:
        """气泡通知（尽力而为，失败不影响主流程）。"""
        if not self._added or self._nid is None:
            return
        try:
            nid = NOTIFYICONDATAW()
            nid.cbSize = ctypes.sizeof(NOTIFYICONDATAW)
            nid.hWnd = self._hwnd
            nid.uID = 1
            nid.uFlags = NIF_INFO
            nid.szInfo = text[:255]
            nid.szInfoTitle = title[:63]
            nid.dwInfoFlags = 0x01          # NIIF_INFO
            nid.uTimeoutOrVersion = 4000
            _shell.Shell_NotifyIconW(NIM_MODIFY, ctypes.byref(nid))
        except Exception:
            pass

    def destroy(self) -> None:
        self._stop.set()
        if self._hwnd:
            try:
                _u32.PostMessageW(self._hwnd, WM_DESTROY, 0, 0)
            except Exception:
                pass
            self._added = False

    # ─────────────────────── 内部实现 ───────────────────────
    def _run(self) -> None:
        try:
            self._create()
        except Exception as exc:        # pragma: no cover - 平台相关
            self._ok = False
            self._ready.set()
            if self._on_error:
                self._on_error(exc)
            return

        self._ok = True
        self._ready.set()
        self._loop()

    def _load_icon(self):
        path = self._icon_path or _res("app.ico")
        if os.path.exists(path):
            h = _u32.LoadImageW(None, path, IMAGE_ICON, 0, 0,
                                LR_LOADFROMFILE | LR_DEFAULTSIZE)
            if h:
                return h
        try:                            # 退路 1：exe 自身图标资源
            hinst = _k32.GetModuleHandleW(None)
            h = _u32.LoadIconW(hinst, ctypes.cast(1, w.LPCWSTR))
            if h:
                return h
        except Exception:
            pass
        return _u32.LoadIconW(None, ctypes.cast(IDI_APPLICATION, w.LPCWSTR))

    def _create(self) -> None:
        self._taskbar_created = _u32.RegisterWindowMessageW("TaskbarCreated")

        self._proc = WNDPROC(self._wndproc)   # 必须持有引用，否则被 GC
        hinst = _k32.GetModuleHandleW(None)
        cls = WNDCLASSW()
        cls.style = 0
        cls.lpfnWndProc = ctypes.cast(self._proc, ctypes.c_void_p)
        cls.cbClsExtra = 0
        cls.cbWndExtra = 0
        cls.hInstance = hinst
        cls.lpszClassName = "WhaleyTrayWindow"
        _u32.RegisterClassW(ctypes.byref(cls))

        hwnd = _u32.CreateWindowExW(
            0, "WhaleyTrayWindow", "WhaleyTray", 0,
            0, 0, 0, 0, HWND_MESSAGE, None, hinst, None)
        if not hwnd:
            raise OSError("CreateWindowExW 失败")
        self._hwnd = hwnd

        nid = NOTIFYICONDATAW()
        nid.cbSize = ctypes.sizeof(NOTIFYICONDATAW)
        nid.hWnd = hwnd
        nid.uID = 1
        nid.uFlags = NIF_MESSAGE | NIF_ICON | NIF_TIP
        nid.uCallbackMessage = WM_TRAY
        nid.hIcon = self._load_icon()
        nid.szTip = self._tooltip
        if not _shell.Shell_NotifyIconW(NIM_ADD, ctypes.byref(nid)):
            raise OSError("Shell_NotifyIconW(NIM_ADD) 失败")
        self._nid = nid
        self._added = True

    def _loop(self) -> None:
        msg = MSG()
        while not self._stop.is_set():
            r = _u32.GetMessageW(ctypes.byref(msg), None, 0, 0)
            if r in (0, -1):
                break
            _u32.TranslateMessage(ctypes.byref(msg))
            _u32.DispatchMessageW(ctypes.byref(msg))

    def _wndproc(self, hwnd, msg, wparam, lparam):
        if msg == WM_TRAY:
            ev = int(lparam) & 0xFFFF
            if ev in (WM_LBUTTONDBLCLK, WM_LBUTTONUP):
                self._events.put("show")
            elif ev in (WM_RBUTTONUP, WM_CONTEXTMENU):
                self._popup(hwnd)
            return 0

        if self._taskbar_created and msg == self._taskbar_created:
            if self._nid is not None:       # 资源管理器重启后重新注册图标
                self._nid.hIcon = self._load_icon()
                _shell.Shell_NotifyIconW(NIM_ADD, ctypes.byref(self._nid))
            return 0

        if msg == WM_COMMAND:
            cmd = int(wparam) & 0xFFFF
            if cmd == MENU_SHOW:
                self._events.put("show")
            elif cmd == MENU_EXIT:
                self._events.put("exit")
            return 0

        if msg == WM_DESTROY:
            self._remove()
            _u32.PostQuitMessage(0)
            return 0

        return _u32.DefWindowProcW(hwnd, msg, wparam, lparam)

    def _popup(self, hwnd) -> None:
        menu = _u32.CreatePopupMenu()
        _u32.AppendMenuW(menu, MF_STRING, MENU_SHOW, "显示控制面板")
        _u32.AppendMenuW(menu, MF_SEPARATOR, 0, None)
        _u32.AppendMenuW(menu, MF_STRING, MENU_EXIT, "退出程序")
        pt = w.POINT()
        _u32.GetCursorPos(ctypes.byref(pt))
        _u32.SetForegroundWindow(hwnd)      # 否则点菜单外面不消失
        cmd = _u32.TrackPopupMenu(
            menu, TPM_RIGHTBUTTON | TPM_RETURNCMD | TPM_NONOTIFY,
            pt.x, pt.y, 0, hwnd, None)
        _u32.PostMessageW(hwnd, WM_NULL, 0, 0)
        _u32.DestroyMenu(menu)
        if cmd == MENU_SHOW:
            self._events.put("show")
        elif cmd == MENU_EXIT:
            self._events.put("exit")

    def _remove(self) -> None:
        if self._added and self._nid is not None:
            try:
                _shell.Shell_NotifyIconW(NIM_DELETE, ctypes.byref(self._nid))
            except Exception:
                pass
        self._added = False

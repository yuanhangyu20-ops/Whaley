"""把 App 切到「开始发送」状态（给自动化测试用）。

流程：点齿轮 → 等抽屉出现 → 反复上滑直到出现「开始连接」→ 点它 → 校验「状态：已连接」。
adb 的点击偶尔会被吞，所以每一步都带重试。
"""
import re
import subprocess
import sys
import time

ADB = r"D:\项目\GitHub项目\toolchain\Android\Sdk\platform-tools\adb.exe"
GEAR = (1423, 1195)          # 齿轮图标（2800x1260 屏幕实测中心）
PKG = "com.example.wifipad"


def adb(*args, timeout=30):
    return subprocess.run([ADB, *args], capture_output=True, text=True,
                          encoding="utf-8", errors="replace", timeout=timeout)


def dump() -> str:
    for _ in range(3):
        adb("shell", "uiautomator", "dump", "/sdcard/ui.xml")
        out = adb("shell", "cat", "/sdcard/ui.xml")
        if out.stdout and "<hierarchy" in out.stdout:
            return out.stdout
        time.sleep(0.4)
    return ""


def find_bounds(xml: str, text: str):
    for node in re.findall(r"<node [^>]*>", xml):
        if f'text="{text}"' in node:
            m = re.search(r'bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"', node)
            if m:
                x1, y1, x2, y2 = map(int, m.groups())
                return (x1 + x2) // 2, (y1 + y2) // 2
    return None


def open_drawer() -> bool:
    for i in range(5):
        adb("shell", "input", "tap", str(GEAR[0]), str(GEAR[1]))
        time.sleep(1.3)
        if "按键布局" in dump():
            return True
        print(f"  齿轮点击未生效，重试 {i + 1}/5")
    return False


def connect() -> bool:
    adb("shell", "am", "start", "-n", f"{PKG}/.MainActivity")
    time.sleep(3.5)
    if not open_drawer():
        print("❌ 打不开抽屉")
        return False

    for _ in range(6):
        pos = find_bounds(dump(), "开始连接")
        if pos:
            print(f"  按下「开始连接」{pos}")
            adb("shell", "input", "tap", str(pos[0]), str(pos[1]))
            time.sleep(2.2)
            if "发送中" in dump():
                adb("shell", "input", "keyevent", "4")   # 收起抽屉
                time.sleep(0.6)
                return True
        adb("shell", "input", "swipe", "2450", "1000", "2450", "400", "260")
        time.sleep(0.9)
    return False


if __name__ == "__main__":
    ok = connect()
    print("✅ 已连接" if ok else "❌ 连接失败")
    sys.exit(0 if ok else 1)

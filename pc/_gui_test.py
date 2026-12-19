import sys, traceback
import gui
from Yuzu_Bridge import BridgeService
class FakeSvc:
    running = True
    error = ""
    def snapshot(self):
        return {"running": True, "online": True, "dsu_clients": 1, "dsu_sent": 12345,
                "pps": 98765, "mode": "Xbox 360", "out_mode": 1, "motion": True,
                "has_quat": True, "err_deg": 1.4, "port": 12345, "guide": False}
    def start(self): return True
    def stop(self): pass
app = gui.BridgeGUI(FakeSvc())
app.root.update()
ok = True
try:
    app.log_queue.put("[信息] 桥接服务已启动\n")
    app.log_queue.put("[RX] 手机已连接 ← 10.74.122.132\n")
    app.log_queue.put("[PAD] 已推送 300 帧\n")
    app._pump_log.__self__  # noqa
    for _ in range(20):
        app.root.update()
        import time; time.sleep(0.02)
    app._toggle_log(); app.root.update()
    app._toggle_log(); app.root.update()
    app._refresh()
    print("EVENT =", app.evt.cget("text"))
    print("KPI  =", app.m_mode.cget("text"), "|", app.m_clients.cget("text"),
          "|", app.m_push.cget("text"), "|", app.m_motion.cget("text"),
          "|", app.m_abxy.cget("text"), "|", app.m_anchor.cget("text"))
    print("LOG LINES =", app.log_text.index("end-1c"))
except Exception:
    ok = False
    traceback.print_exc()
app.root.destroy()
print("GUI SELFTEST", "OK" if ok else "FAIL")

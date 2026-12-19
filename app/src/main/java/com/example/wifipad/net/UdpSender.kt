package com.example.wifipad.net

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress

/**
 * 高频 UDP 发送器（默认 120Hz）。
 *
 * 为什么不是 60Hz
 * ──────────────
 * 传感器以 100~200Hz 采样，若发循环只有 60Hz，每个采样值平均要等
 * 8.3ms（最差 16.7ms）才被发出；PC 端的 DSU 推送又是另一级 60Hz 等待，
 * 两级叠加就是用户能明显感觉到的输入迟滞。提到 120Hz 后每级等待减半。
 *
 * 等待策略
 * ───────
 * Android 的 delay() 只有毫秒级精度，剩下的细粒度误差会让节拍漂移。
 * 这里先用 delay 睡到"还差 2ms"，最后这一段用自旋把误差压到亚毫秒，
 * 让发送节拍稳定贴着目标频率走。
 */
class UdpSender {

    var onError: ((String) -> Unit)? = null
    var onSent: (() -> Unit)? = null

    private var job: Job? = null
    private var socket: DatagramSocket? = null

    /** 发送频率（Hz）。120 足以覆盖手机传感器带宽。 */
    var rateHz: Int = 120

    fun start(
        scope: CoroutineScope,
        host: String,
        port: Int,
        provider: () -> GamepadPacket
    ) {
        stop()
        job = scope.launch(Dispatchers.IO) {
            var sock: DatagramSocket? = null
            try {
                val target = InetAddress.getByName(host)
                sock = DatagramSocket().also {
                    it.trafficClass = 0x10   // IPTOS_LOWDELAY：让系统优先排队
                    socket = it
                }

                // 发送缓冲区尽量小，避免内核攒包增加延迟
                try {
                    sock.sendBufferSize = 4096
                } catch (_: Exception) {
                }

                val frameNs = 1_000_000_000L / rateHz.toLong()
                var next = System.nanoTime()

                while (isActive) {
                    val data = provider().encode()
                    // 单次发送失败不能拖死整个发送循环。
                    // 最常见的是 PortUnreachableException：PC 端桥重启的那一两秒里
                    // 没人监听 12345，系统收到 ICMP port unreachable 后会把它
                    // 变成下一次 send 的异常。旧实现直接抛到外层 catch，
                    // 整个协程结束 → App 静默停发，用户看到的就是「体感没反应了」。
                    try {
                        sock.send(DatagramPacket(data, data.size, target, port))
                    } catch (e: java.net.PortUnreachableException) {
                        // 桥还没起来，丢掉这一帧继续
                    } catch (e: java.io.IOException) {
                        // 其他瞬时错误同样跳过
                    }
                    onSent?.invoke()

                    next += frameNs
                    val remain = next - System.nanoTime()
                    if (remain <= 0) {
                        // 已经落后：不追帧，直接从当前时刻重新对齐，避免雪崩
                        next = System.nanoTime()
                        continue
                    }
                    // 先睡到还差 0.7ms，再用自旋收尾。
                    // 自旋窗口从 2ms 收窄到 0.7ms：120Hz 下自旋占比从约 24% 降到约 8%，
                    // 而 0.7ms 的余量足以吸收 delay() 的毫秒级抖动，节拍精度没有本质变化。
                    val sleepMs = (remain - 700_000L) / 1_000_000L
                    if (sleepMs > 0) {
                        delay(sleepMs)
                    }
                    var guard = 0
                    while (System.nanoTime() < next && isActive && guard++ < 4000) {
                        Thread.yield()
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                onError?.invoke(e.message ?: e.toString())
            } finally {
                sock?.close()
                socket = null
            }
        }
    }

    fun stop() {
        job?.cancel()
        job = null
        socket?.close()
        socket = null
    }
}

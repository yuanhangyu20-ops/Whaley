package com.example.wifipad.sensor

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.view.Surface
import android.view.WindowManager
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.setValue
import kotlin.math.abs

/**
 * 陀螺仪 / 加速度计读取。
 *
 * 关键设计：**同时暴露原始值与滤波值**
 * ─────────────────────────────────
 * - 原始值（raw*）用于 DSU 体感上传：Yuzu 内部有自己的融合滤波
 *   （互补/卡尔曼），再喂给它平滑过的数据会造成双重滤波 ——
 *   表现为"倾斜幅度变浅、反应延迟、动一下就停"。
 * - 滤波值（ax/ay/az/gx/gy/gz）只用于界面调试显示。
 *
 * 采样率用 SENSOR_DELAY_FASTEST，让传感器以硬件最高频率回调，
 * 避免低于 60Hz 的 DSU 推送节奏导致数据重复。
 */
class MotionController(private val context: Context) : SensorEventListener {

    private val sensorManager =
        context.getSystemService(Context.SENSOR_SERVICE) as SensorManager

    private val accelerometer = sensorManager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
    private val gyroscope = sensorManager.getDefaultSensor(Sensor.TYPE_GYROSCOPE)

    /**
     * 传感器回调放在独立线程。
     * 直接在主线程收 100~200Hz 的回调，会让主线程几乎一直醒着（实测约 25% CPU），
     * 手机发烫后反而掉帧。放到 HandlerThread 后主线程只在需要重绘时才忙。
     */
    private var sensorThread: HandlerThread? = null
    private var sensorHandler: Handler? = null

    /**
     * 姿态传感器。用 GAME_ROTATION_VECTOR（不含磁力计）：
     * 磁力计会被周围电器干扰导致航向乱跳，而姿态锚定只需要短时间稳定的参考。
     */
    private val rotationSensor =
        sensorManager.getDefaultSensor(Sensor.TYPE_GAME_ROTATION_VECTOR)

    /**
     * 相对姿态四元数：相对于「开始采集那一刻」的旋转。
     *
     * 为什么用相对值而不是绝对值：
     * 手机姿态的绝对朝向取决于设备摆放，每次连接都不一样；而 DSU 客户端
     * 是从连接瞬间开始积分角速度的。用相对四元数可以让两边的零点天然对齐，
     * 姿态锚定才能算出有意义的误差。
     */
    @Volatile var qx = 0f; private set
    @Volatile var qy = 0f; private set
    @Volatile var qz = 0f; private set
    @Volatile var qw = 1f; private set

    /** 基准姿态（开始采集时的方向） */
    private var q0: FloatArray? = null

    /** 四元数是否可用（设备是否有旋转矢量传感器） */
    val hasOrientation: Boolean get() = rotationSensor != null

    // ── 原始值（m/s² 与 rad/s），供 DSU 使用 ──
    @Volatile var rawAx = 0f; private set
    @Volatile var rawAy = 0f; private set
    @Volatile var rawAz = 0f; private set
    @Volatile var rawGx = 0f; private set
    @Volatile var rawGy = 0f; private set
    @Volatile var rawGz = 0f; private set

    /** 滤波后的加速度（m/s²），仅用于界面显示 */
    @Volatile var ax = 0f; private set
    @Volatile var ay = 0f; private set
    @Volatile var az = 0f; private set

    /** 滤波后的角速度（rad/s），仅用于界面显示 */
    @Volatile var gx = 0f; private set
    @Volatile var gy = 0f; private set
    @Volatile var gz = 0f; private set

    // ── DSU 就绪值：直接把 DSUController 的换算公式搬到采集端 ──
    //
    // 迁移自 DSUController（com.dsucontroller v3.2.5）反编译得到的管线：
    //   Android 预处理   x / -9.80665          （m/s² → g，并整体取反）
    //   adjustAccelerometerData  (x, z, -y)
    //   adjustGyroscopeData      (x, -z, y) * 180/π
    // 合成后：
    //   accel = (-ax, -az, +ay) / 9.80665     单位 g
    //   gyro  = ( gx, -gz, +gy) * 57.29578    单位 deg/s
    // 平放自检：Android 平放 (0,0,9.81) → (0, -1, 0)，与实测 DSU 包一致。
    //
    // 输入的是**屏幕坐标系**的值（已做横屏补偿），所以横屏握持时方向正确。
    /** DSU 约定的加速度，单位 g，顺序已转为 Switch Pro / Cemuhook */
    @Volatile var dsuAx = 0f; private set
    @Volatile var dsuAy = 0f; private set
    @Volatile var dsuAz = 0f; private set

    /** DSU 约定的角速度，单位 deg/s，顺序已转为 Switch Pro / Cemuhook */
    @Volatile var dsuGx = 0f; private set
    @Volatile var dsuGy = 0f; private set
    @Volatile var dsuGz = 0f; private set

    /** 体感映射出的右摇杆，范围 [-1, 1]（当前不叠加到 R-Stick） */
    @Volatile var rStickX = 0f; private set
    @Volatile var rStickY = 0f; private set

    /** 显示用轻滤波系数（提高后抖动略多但跟手） */
    private val alpha = 0.45f

    /** 死区：小于该值的输出归零，消除静止漂移 */
    private val deadZone = 0.045f

    /** 灵敏度：rad/s 到摇杆轴的放大倍数 */
    private val sensitivity = 2.6f

    val available: Boolean get() = gyroscope != null

    fun start() {
        if (sensorHandler == null) {
            sensorThread = HandlerThread("wifipad-sensors").also { it.start() }
            sensorHandler = Handler(sensorThread!!.looper)
        }
        // 逐个安全注册：设备可能根本没有该传感器，
        // 也可能因为厂商限制或缺少 HIGH_SAMPLING_RATE_SENSORS 权限
        // 而拒绝 FASTEST 采样率。任何情况下都不允许崩溃。
        safeRegister(accelerometer)
        safeRegister(gyroscope)
        safeRegister(rotationSensor)
        q0 = null
    }

    /**
     * 注册传感器，带三级降级：
     *   FASTEST → GAME → 放弃
     * 全程吞掉异常，保证老旧设备 / 权限受限设备不会因为体感闪退。
     */
    private fun safeRegister(sensor: Sensor?) {
        val s = sensor ?: return
        // 首选 60Hz（16667µs）：与 PC 端 DSU 推送节奏一致，不丢帧也不重复。
        // 其次 30Hz（30000µs，与 DSUController 原生设置相同），最后 GAME。
        for (rate in intArrayOf(16667, 30000, SensorManager.SENSOR_DELAY_GAME)) {
            try {
                val handler = sensorHandler
                val ok = if (handler != null) {
                    sensorManager.registerListener(this, s, rate, handler)
                } else {
                    sensorManager.registerListener(this, s, rate)
                }
                if (ok) return
            } catch (e: SecurityException) {
                // 缺少高采样率权限，继续尝试下一档
            } catch (e: Exception) {
                // 其它厂商实现异常，同样降级
            }
        }
    }

    fun stop() {
        sensorManager.unregisterListener(this)
        sensorHandler?.removeCallbacksAndMessages(null)
        sensorHandler = null
        sensorThread?.quitSafely()
        sensorThread = null
    }

    /**
     * 重新居中：把「当前手机的朝向」当作新的零点。
     *
     * 用途：yaw（水平朝向）没有绝对参考 —— 重力只能判断是否水平，不能
     * 判断朝哪边。快速转动后把手机放回桌面，若摆放角度与之前不同，
     * 游戏里就会保持那个偏角。调用本方法后相对四元数归零，PC 端的
     * 姿态锚定会把画面重新拉回正前方。
     */
    fun recenter() {
        q0 = null
        qx = 0f; qy = 0f; qz = 0f; qw = 1f
    }

    override fun onSensorChanged(event: SensorEvent) {
        when (event.sensor.type) {
            Sensor.TYPE_ACCELEROMETER -> {
                val (x, y, z) = toScreenSpace(
                    event.values[0], event.values[1], event.values[2]
                )
                rawAx = x
                rawAy = y
                rawAz = z
                // DSU 换算（accel）：(-x, -z, +y) / g
                dsuAx = -x / STANDARD_GRAVITY
                dsuAy = -z / STANDARD_GRAVITY
                dsuAz = y / STANDARD_GRAVITY
                ax = lowPass(ax, rawAx)
                ay = lowPass(ay, rawAy)
                az = lowPass(az, rawAz)
            }

            Sensor.TYPE_GYROSCOPE -> {
                val (x, y, z) = toScreenSpace(
                    event.values[0], event.values[1], event.values[2]
                )
                rawGx = x
                rawGy = y
                rawGz = z
                // DSU 换算（gyro）：(+x, -z, +y) rad/s → deg/s
                dsuGx = x * RAD_TO_DEG
                dsuGy = -z * RAD_TO_DEG
                dsuGz = y * RAD_TO_DEG
                gx = lowPass(gx, rawGx)
                gy = lowPass(gy, rawGy)
                gz = lowPass(gz, rawGz)

                // 左右转（绕 Y）→ 右摇杆 X；前后倾（绕 X）→ 右摇杆 Y
                rStickX = deadZone(-gy * sensitivity)
                rStickY = deadZone(gx * sensitivity)
            }

            Sensor.TYPE_GAME_ROTATION_VECTOR -> {
                // values[0..2] = x·sin(θ/2), y·sin(θ/2), z·sin(θ/2)
                // values[3]     = cos(θ/2)（部分设备不提供，需要自己算）
                val v = event.values
                var x = v[0]
                var y = v[1]
                var z = v[2]
                var w = if (v.size > 3) v[3] else 0f
                if (w == 0f) {
                    val t = 1f - (x * x + y * y + z * z)
                    w = if (t > 0f) kotlin.math.sqrt(t) else 0f
                }
                // 归一化，防止数值误差累积
                val norm = kotlin.math.sqrt(x * x + y * y + z * z + w * w)
                if (norm < 1e-6f) return
                x /= norm; y /= norm; z /= norm; w /= norm

                val cur = floatArrayOf(x, y, z, w)
                val base = q0
                if (base == null) {
                    q0 = cur
                    qx = 0f; qy = 0f; qz = 0f; qw = 1f
                } else {
                    // 相对姿态 = conj(base) ⊗ cur（手机自然方向坐标系）
                    val rel = quatMul(quatConj(base), cur)
                    // 必须再转到屏幕坐标系，否则与 rawGx/rawAx 的坐标系不一致：
                    // 姿态锚定会用错的参考算出恒定偏差，表现成"视角匀速转圈"。
                    val screenRel = quatMul(screenRotationQuat(), rel)
                    qx = screenRel[0]; qy = screenRel[1]
                    qz = screenRel[2]; qw = screenRel[3]
                }
            }
        }
    }

    /** 四元数乘法 a ⊗ b */
    private fun quatMul(a: FloatArray, b: FloatArray): FloatArray {
        val ax = a[0]; val ay = a[1]; val az = a[2]; val aw = a[3]
        val bx = b[0]; val by = b[1]; val bz = b[2]; val bw = b[3]
        return floatArrayOf(
            aw * bx + ax * bw + ay * bz - az * by,
            aw * by - ax * bz + ay * bw + az * bx,
            aw * bz + ax * by - ay * bx + az * bw,
            aw * bw - ax * bx - ay * by - az * bz
        )
    }

    /** 四元数共轭（单位四元数的逆） */
    private fun quatConj(q: FloatArray): FloatArray =
        floatArrayOf(-q[0], -q[1], -q[2], q[3])

    /**
     * 屏幕旋转对应的四元数（绕 Z 轴），用于把姿态从自然方向转到屏幕坐标系。
     *
     * 与 [toScreenSpace] 的向量变换必须保持一致：
     *   ROTATION_90  → (x,y,z) 变 (-y,x,z)，即绕 Z 轴 +90°
     *   ROTATION_270 → (x,y,z) 变 ( y,-x,z)，即绕 Z 轴 -90°
     *   ROTATION_180 → (x,y,z) 变 (-x,-y,z)，即绕 Z 轴 180°
     */
    private fun screenRotationQuat(): FloatArray =
        when (currentRotation()) {
            Surface.ROTATION_90 ->
                floatArrayOf(0f, 0f, HALF_SQRT2, HALF_SQRT2)
            Surface.ROTATION_180 ->
                floatArrayOf(0f, 0f, 1f, 0f)
            Surface.ROTATION_270 ->
                floatArrayOf(0f, 0f, -HALF_SQRT2, HALF_SQRT2)
            else ->
                floatArrayOf(0f, 0f, 0f, 1f)
        }

    private companion object {
        /** sin(45°) = cos(45°) = √2/2 */
        const val HALF_SQRT2 = 0.70710677f

        /** 标准重力加速度，用于 m/s² → g */
        const val STANDARD_GRAVITY = 9.80665f

        /** 弧度转角度 180/π */
        const val RAD_TO_DEG = 57.29578f
    }

    /**
     * Android 的传感器坐标系锚定在设备的**自然方向**（竖屏）。
     * 本 App 强制横屏，若不补偿，横屏下的 X/Y 轴与实际"左右/前后"对不上，
     * 表现为倾斜方向错乱、幅度被拆到两个轴上显得不够。
     *
     * 这里按当前屏幕旋转把传感器向量转到屏幕坐标系。
     */
    private fun toScreenSpace(x: Float, y: Float, z: Float): Triple<Float, Float, Float> =
        when (currentRotation()) {
            Surface.ROTATION_90 -> Triple(-y, x, z)
            Surface.ROTATION_180 -> Triple(-x, -y, z)
            Surface.ROTATION_270 -> Triple(y, -x, z)
            else -> Triple(x, y, z)   // ROTATION_0
        }

    private fun currentRotation(): Int = try {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            context.display?.rotation ?: Surface.ROTATION_0
        } else {
            @Suppress("DEPRECATION")
            (context.getSystemService(Context.WINDOW_SERVICE) as WindowManager)
                .defaultDisplay.rotation
        }
    } catch (e: Exception) {
        Surface.ROTATION_0
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {
        // 无需处理
    }

    private fun lowPass(previous: Float, raw: Float): Float =
        previous + alpha * (raw - previous)

    private fun deadZone(value: Float): Float {
        val magnitude = abs(value)
        if (magnitude <= deadZone) return 0f
        val scaled = (magnitude - deadZone) / (1f - deadZone)
        return scaled.coerceAtMost(1f) * if (value < 0f) -1f else 1f
    }
}

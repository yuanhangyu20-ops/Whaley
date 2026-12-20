package com.example.wifipad.ui

import android.app.Activity
import android.content.Intent
import android.os.SystemClock
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.Button
import androidx.compose.material3.DrawerValue
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalDrawerSheet
import androidx.compose.material3.ModalNavigationDrawer
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberDrawerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.example.wifipad.haptic.HapticController
import com.example.wifipad.net.Discovery
import com.example.wifipad.net.GamepadPacket
import com.example.wifipad.net.Protocol
import com.example.wifipad.net.UdpSender
import com.example.wifipad.sensor.MotionController
import com.example.wifipad.ui.components.GamepadLayout
import com.example.wifipad.ui.components.KeyBox
import com.example.wifipad.ui.components.PadKey
import com.example.wifipad.ui.components.XboxGamepad
import com.example.wifipad.ui.theme.WifiPadTheme
import android.widget.Toast
import androidx.compose.runtime.mutableLongStateOf
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicInteger

/** 横屏防误触：两次返回手势的间隔上限（毫秒）。 */
private const val BACK_EXIT_WINDOW_MS = 2000L

@Composable
fun WifiPadApp() {
    val context = LocalContext.current
    val state = remember { GamepadState() }
    val motion = remember { MotionController(context) }
    val haptic = remember { HapticController(context) }
    val sender = remember { UdpSender() }
    val sentCounter = remember { AtomicInteger(0) }
    val seqCounter = remember { AtomicInteger(0) }
    val scope = rememberCoroutineScope()

    // ── 主题 ──
    var isDark by rememberSaveable { mutableStateOf(true) }

    // ── 抽屉 ──
    val drawerState = rememberDrawerState(DrawerValue.Closed)

    // ── 网络 ──
    // ── 网络参数持久化（SharedPreferences，重启 App 不丢失）──
    val prefs = remember {
        context.getSharedPreferences("wifipad", android.content.Context.MODE_PRIVATE)
    }
    var ipText by rememberSaveable {
        mutableStateOf(prefs.getString("ip", "") ?: "")
    }
    var portText by rememberSaveable {
        mutableStateOf(prefs.getString("port", Protocol.DEFAULT_PORT.toString())
            ?: Protocol.DEFAULT_PORT.toString())
    }
    // 自动保存
    LaunchedEffect(ipText, portText) {
        prefs.edit().putString("ip", ipText).putString("port", portText).apply()
    }
    // 记住上次是否在发送：重开 App / 重装后自动恢复，省得每次手动点「开始连接」
    var sending by remember { mutableStateOf(prefs.getBoolean("sending", false)) }
    var statusText by remember { mutableStateOf("待连接") }
    var pps by remember { mutableIntStateOf(0) }

    // ── 体感开关（持久化）──
    var motionEnabled by rememberSaveable {
        mutableStateOf(prefs.getBoolean("motion", true))
    }
    LaunchedEffect(motionEnabled) {
        prefs.edit().putBoolean("motion", motionEnabled).apply()
    }

    LaunchedEffect(sending) {
        prefs.edit().putBoolean("sending", sending).apply()
    }

    // ── 输出模式：Xbox 360 / PS4 / Switch（持久化）──
    var outMode by rememberSaveable {
        mutableStateOf(
            prefs.getInt("outMode", Protocol.MODE_SWITCH).let {
                if (it in 1..3) it else Protocol.MODE_SWITCH
            }
        )
    }
    val switchMode = outMode == Protocol.MODE_SWITCH
    LaunchedEffect(outMode) {
        prefs.edit().putInt("outMode", outMode).apply()
    }

    // ── 按键布局（可拖动/缩放，持久化）──
    var layout by remember { mutableStateOf(GamepadLayout.load(context)) }
    var editMode by remember { mutableStateOf(false) }
    var selectedKey by remember { mutableStateOf<PadKey?>(null) }
    var showResetConfirm by remember { mutableStateOf(false) }
    // 进入编辑前的快照：点「取消」原样退回
    var editSnapshot by remember { mutableStateOf<Map<PadKey, KeyBox>>(emptyMap()) }

    fun adjustScale(delta: Float) {
        val key = selectedKey ?: return
        val b = layout[key] ?: GamepadLayout.default.getValue(key)
        layout = layout + (key to b.copy(scale = GamepadLayout.clampScale(b.scale + delta)))
    }

    fun adjustRot(delta: Float) {
        val key = selectedKey ?: return
        val b = layout[key] ?: GamepadLayout.default.getValue(key)
        layout = layout + (key to b.copy(rot = GamepadLayout.clampRot(b.rot + delta)))
    }

    // 编辑模式下锁住输入：拖动按键时不会把按键发给游戏
    LaunchedEffect(editMode) { state.locked = editMode }

    // 设备没有陀螺仪时强制关闭体感，避免开关处于「开」却永远无数据
    LaunchedEffect(motion.available) {
        if (!motion.available) motionEnabled = false
    }

    WifiPadTheme(darkTheme = isDark) {
        HideSystemBars()

        // ── 返回键处理：抽屉打开时关闭抽屉；否则最小化而非退出 ──
        // 横屏防误触：和 vivo 原生一样，第一次返回只给提示，第二次才真的退出。
        // 退出走 CATEGORY_HOME 而不是 moveTaskToBack，任务卡片才会留在最近任务里。
        var lastBackAt by remember { mutableLongStateOf(0L) }
        androidx.activity.compose.BackHandler(enabled = true) {
            if (drawerState.isOpen) {
                lastBackAt = 0L
                scope.launch { drawerState.close() }
            } else {
                val now = SystemClock.uptimeMillis()
                val withinWindow = lastBackAt != 0L && now - lastBackAt in 1..BACK_EXIT_WINDOW_MS
                if (withinWindow) {
                    lastBackAt = 0L
                    val home = Intent(Intent.ACTION_MAIN)
                        .addCategory(Intent.CATEGORY_HOME)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    runCatching { context.startActivity(home) }
                        .onFailure { (context as? Activity)?.moveTaskToBack(true) }
                } else {
                    lastBackAt = now
                    Toast.makeText(context, "再滑动一次退出", Toast.LENGTH_SHORT).show()
                }
            }
        }

        DisposableEffect(motionEnabled) {
            if (motionEnabled) motion.start() else motion.stop()
            onDispose { motion.stop() }
        }

        // 60Hz UDP 发送（后台协程，不阻塞 UI）
        LaunchedEffect(sending, ipText, portText) {
            if (!sending) return@LaunchedEffect
            val host = ipText.trim()
            val port = portText.trim().toIntOrNull() ?: Protocol.DEFAULT_PORT
            statusText = "发送中 60Hz → $host:$port"

            sender.onError = { msg ->
                statusText = "错误: $msg"
                sending = false
            }
            sender.onSent = { sentCounter.incrementAndGet() }

            sender.start(this, host, port) {
                GamepadPacket(
                    seq = seqCounter.getAndIncrement(),
                    timestampMs = SystemClock.uptimeMillis(),
                    buttons = state.currentButtonMask(),
                    lTrigger = state.netLTrigger,
                    rTrigger = state.netRTrigger,
                    lx = state.netStickX,
                    ly = state.netStickY,
                    // 右摇杆：只由屏幕触摸拖拽控制。
                    // 体感数据绝不叠加进来 —— 否则手一动摇杆就跟着动。
                    // 体感只通过 gx/gy/gz + ax/ay/az 字段发送，由 PC 端走 DSU。
                    rx = state.netRStickX,
                    ry = state.netRStickY,
                    // 体感：发送**已完成 DSU 换算**的值（单位 deg/s 与 g，
                    // 轴向已转成 Switch Pro / Cemuhook 约定）。
                    // 公式迁移自 DSUController v3.2.5 反编译结果，
                    // PC 端看到 FLAG_MT_DSU 就原样透传，不再二次换算/转向。
                    gx = motion.dsuGx,
                    gy = motion.dsuGy,
                    gz = motion.dsuGz,
                    ax = motion.dsuAx,
                    ay = motion.dsuAy,
                    az = motion.dsuAz,
                    // 相对姿态四元数：PC 端用它做姿态锚定，抑制积分漂移
                    qx = motion.qx,
                    qy = motion.qy,
                    qz = motion.qz,
                    qw = motion.qw,
                    switchMode = switchMode,
                    motionEnabled = motionEnabled,
                    outMode = outMode,
                    guide = state.netGuide
                )
            }
            try {
                awaitCancellation()
            } finally {
                sender.stop()
            }
        }

        // 每秒统计发送频率
        LaunchedEffect(sending) {
            if (!sending) {
                pps = 0
                return@LaunchedEffect
            }
            while (true) {
                val before = sentCounter.get()
                delay(1000)
                pps = sentCounter.get() - before
            }
        }

        // 右侧抽屉：通过 RTL 让 ModalNavigationDrawer 从右边滑出
        CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Rtl) {
            ModalNavigationDrawer(
                drawerState = drawerState,
                gesturesEnabled = true,
                drawerContent = {
                    CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                        SettingsDrawer(
                            isDark = isDark,
                            onDarkChange = { isDark = it },
                            motionEnabled = motionEnabled,
                            onMotionChange = { motionEnabled = it },
                            motionSupported = motion.available,
                            onRecenter = { motion.recenter() },
                            outMode = outMode,
                            onOutModeChange = { outMode = it },
                            onEditLayout = {
                                editSnapshot = layout
                                selectedKey = null
                                editMode = true
                                scope.launch { drawerState.close() }
                            },
                            ip = ipText,
                            onIpChange = { ipText = it },
                            port = portText,
                            onPortChange = { portText = it },
                            sending = sending,
                            status = statusText,
                            pps = pps,
                            onToggle = { sending = !sending },
                            state = state,
                            motion = motion,
                            onClose = { scope.launch { drawerState.close() } }
                        )
                    }
                }
            ) {
                CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .background(MaterialTheme.colorScheme.background)
                    ) {
                        XboxGamepad(
                            state = state,
                            haptic = haptic,
                            isDark = isDark,
                            layout = layout,
                            editMode = editMode,
                            selected = selectedKey,
                            onSelect = { selectedKey = it },
                            onMove = { key, dx, dy ->
                                val b = layout[key] ?: GamepadLayout.default.getValue(key)
                                val nx = (b.cx + dx).coerceIn(0.02f, 0.98f)
                                val ny = (b.cy + dy).coerceIn(0.02f, 0.98f)
                                // 与别的按键重叠就不落地，相当于「推不动」，避免互相遮挡
                                if (!GamepadLayout.overlaps(layout, key, nx, ny)) {
                                    layout = layout + (key to b.copy(cx = nx, cy = ny))
                                }
                            }
                        )

                        if (editMode) {
                            // ── 布局编辑工具条 ──
                            Row(
                                modifier = Modifier
                                    .align(Alignment.BottomCenter)
                                    .padding(bottom = 6.dp)
                                    .clip(RoundedCornerShape(16.dp))
                                    .background(MaterialTheme.colorScheme.surface.copy(alpha = 0.94f))
                                    .padding(start = 12.dp, end = 6.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Column {
                                    Text(
                                        text = "编辑布局",
                                        style = MaterialTheme.typography.labelLarge,
                                        fontWeight = FontWeight.Bold
                                    )
                                    Text(
                                        text = selectedKey?.label ?: "点一下按键再拖动",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                                Spacer(Modifier.width(6.dp))
                                TextButton(
                                    onClick = { adjustScale(-0.08f) },
                                    enabled = selectedKey != null
                                ) { Text("缩小") }
                                TextButton(
                                    onClick = { adjustScale(+0.08f) },
                                    enabled = selectedKey != null
                                ) { Text("放大") }
                                TextButton(onClick = { showResetConfirm = true }) { Text("重置") }
                                TextButton(
                                    onClick = { adjustRot(-10f) },
                                    enabled = selectedKey != null
                                ) { Text("◁ 转") }
                                TextButton(
                                    onClick = { adjustRot(+10f) },
                                    enabled = selectedKey != null
                                ) { Text("转 ▷") }
                                TextButton(onClick = {
                                    GamepadLayout.save(context, layout)
                                    selectedKey = null
                                    editMode = false
                                }) { Text("完成") }
                                TextButton(onClick = {
                                    if (editSnapshot.isNotEmpty()) layout = editSnapshot
                                    selectedKey = null
                                    editMode = false
                                }) { Text("取消") }
                            }
                        } else {
                            // 唤出抽屉的小齿轮（挪到底部中央，让开 Guide 键）
                            IconButton(
                                onClick = { scope.launch { drawerState.open() } },
                                modifier = Modifier
                                    .align(Alignment.BottomCenter)
                                    .padding(bottom = 2.dp)
                                    .size(34.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.Default.Settings,
                                    contentDescription = "设置",
                                    tint = MaterialTheme.colorScheme.onBackground.copy(alpha = 0.35f),
                                    modifier = Modifier.size(18.dp)
                                )
                            }
                        }

                        if (showResetConfirm) {
                            AlertDialog(
                                onDismissRequest = { showResetConfirm = false },
                                title = { Text("恢复默认布局？") },
                                text = {
                                    Text("只会把按键的位置与大小恢复默认，不会改动按键映射、体感与网络设置。")
                                },
                                confirmButton = {
                                    TextButton(onClick = {
                                        layout = GamepadLayout.default
                                        selectedKey = null
                                        GamepadLayout.clear(context)
                                        showResetConfirm = false
                                    }) { Text("恢复默认") }
                                },
                                dismissButton = {
                                    TextButton(onClick = { showResetConfirm = false }) { Text("取消") }
                                }
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun HideSystemBars() {
    val view = LocalView.current
    androidx.compose.runtime.SideEffect {
        val activity = view.context as? Activity ?: return@SideEffect
        val window = activity.window
        WindowCompat.setDecorFitsSystemWindows(window, false)
        WindowInsetsControllerCompat(window, view).apply {
            hide(WindowInsetsCompat.Type.systemBars())
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
    }
}

@Composable
private fun SettingsDrawer(
    isDark: Boolean,
    onDarkChange: (Boolean) -> Unit,
    motionEnabled: Boolean,
    onMotionChange: (Boolean) -> Unit,
    motionSupported: Boolean,
    onRecenter: () -> Unit,
    outMode: Int,
    onOutModeChange: (Int) -> Unit,
    onEditLayout: () -> Unit,
    ip: String,
    onIpChange: (String) -> Unit,
    port: String,
    onPortChange: (String) -> Unit,
    sending: Boolean,
    status: String,
    pps: Int,
    onToggle: () -> Unit,
    state: GamepadState,
    motion: MotionController,
    onClose: () -> Unit
) {
    ModalDrawerSheet(modifier = Modifier.width(320.dp)) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 12.dp)
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = "设置",
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.Bold
                )
                Spacer(Modifier.weight(1f))
                IconButton(onClick = onClose) {
                    Icon(Icons.Default.Close, contentDescription = "关闭")
                }
            }

            HorizontalDivider(Modifier.padding(vertical = 8.dp))

            // ── 主题切换 ──
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(Modifier.weight(1f)) {
                    Text("深色主题", style = MaterialTheme.typography.bodyLarge)
                    Text(
                        "黑白双主题",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Switch(checked = isDark, onCheckedChange = onDarkChange)
            }

            HorizontalDivider(Modifier.padding(vertical = 8.dp))

            // ── 输出模式：Xbox 360 / PS4 / Switch ──
            Text(
                "输出模式",
                style = MaterialTheme.typography.bodyLarge,
                fontWeight = FontWeight.Bold
            )
            Text(
                when (outMode) {
                    Protocol.MODE_XBOX -> "电脑上是 Xbox 360 / XInput 手柄，Steam 显示 A/B/X/Y"
                    Protocol.MODE_PS4 -> "电脑上是 PS4 手柄，游戏显示 △○✕☐"
                    else -> "Switch 模式：ABXY 交叉 + Yuzu 体感"
                },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Spacer(Modifier.height(6.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                ModeChip(
                    text = "Xbox 360",
                    selected = outMode == Protocol.MODE_XBOX,
                    modifier = Modifier.weight(1f),
                    onClick = { onOutModeChange(Protocol.MODE_XBOX) }
                )
                ModeChip(
                    text = "PS4",
                    selected = outMode == Protocol.MODE_PS4,
                    modifier = Modifier.weight(1f),
                    onClick = { onOutModeChange(Protocol.MODE_PS4) }
                )
                ModeChip(
                    text = "Switch",
                    selected = outMode == Protocol.MODE_SWITCH,
                    modifier = Modifier.weight(1f),
                    onClick = { onOutModeChange(Protocol.MODE_SWITCH) }
                )
            }

            HorizontalDivider(Modifier.padding(vertical = 8.dp))

            // ── 按键布局 ──
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(Modifier.weight(1f)) {
                    Text(
                        "按键布局",
                        style = MaterialTheme.typography.bodyLarge,
                        fontWeight = FontWeight.Bold
                    )
                    Text(
                        "拖动调整位置，可单独缩放",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                OutlinedButton(onClick = onEditLayout) { Text("编辑") }
            }

            HorizontalDivider(Modifier.padding(vertical = 8.dp))

            // ── 体感开关 ──
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(Modifier.weight(1f)) {
                    Text("体感", style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.Bold)
                    Text(
                        when {
                            !motionSupported -> "当前设备不支持体感"
                            motionEnabled -> "陀螺仪 + 加速度计 → DSU"
                            else -> "已关闭（省电）"
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = if (!motionSupported) MaterialTheme.colorScheme.error
                                else MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Switch(
                    checked = motionEnabled && motionSupported,
                    onCheckedChange = { if (motionSupported) onMotionChange(it) },
                    enabled = motionSupported
                )
            }

            Spacer(Modifier.height(6.dp))
            OutlinedButton(
                onClick = onRecenter,
                enabled = motionSupported,
                modifier = Modifier.fillMaxWidth()
            ) {
                Text("把当前姿态设为正面", style = MaterialTheme.typography.labelLarge)
            }
            Text(
                "手机摆正后点一下，游戏里的视角会重新回到正前方",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )

            HorizontalDivider(Modifier.padding(vertical = 8.dp))

            // ── 网络 ──
            Text(
                "网络",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold
            )
            Spacer(Modifier.height(8.dp))
            OutlinedTextField(
                value = ip,
                onValueChange = onIpChange,
                label = { Text("电脑 IP") },
                placeholder = { Text("点下方「自动搜索电脑」自动填入") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
            )
            Spacer(Modifier.height(8.dp))
            OutlinedTextField(
                value = port,
                onValueChange = onPortChange,
                label = { Text("端口") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
            )
            Spacer(Modifier.height(8.dp))

            // ── 自动搜索电脑（无需手输 IP）──
            var discovering by remember { mutableStateOf(false) }
            var discoverMsg by remember { mutableStateOf<String?>(null) }
            val scope = rememberCoroutineScope()

            OutlinedButton(
                onClick = {
                    if (discovering) return@OutlinedButton
                    scope.launch {
                        discovering = true
                        discoverMsg = "正在搜索同一 Wi-Fi 下的电脑…"
                        val found = withContext(Dispatchers.IO) { Discovery.discover() }
                        discovering = false
                        if (found != null) {
                            onIpChange(found.ip)
                            onPortChange(found.port.toString())
                            discoverMsg = "✓ 已找到电脑 ${found.ip}，点「开始连接」"
                        } else {
                            discoverMsg = "未找到。请确认电脑端桥接已运行、手机与电脑在同一 Wi-Fi"
                        }
                    }
                },
                enabled = !sending,
                modifier = Modifier.fillMaxWidth()
            ) {
                Text(if (discovering) "正在搜索…" else "自动搜索电脑")
            }
            discoverMsg?.let {
                Text(
                    it,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            Spacer(Modifier.height(10.dp))
            Button(
                onClick = onToggle,
                modifier = Modifier.fillMaxWidth()
            ) {
                Text(if (sending) "停止发送" else "开始连接")
            }
            Spacer(Modifier.height(6.dp))
            Text(
                "状态：$status",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )

            HorizontalDivider(Modifier.padding(vertical = 10.dp))

            // ── 调试数据 ──
            Text(
                "调试数据",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold
            )
            Spacer(Modifier.height(6.dp))
            DebugLine("KEYS", state.pressedLabels().ifEmpty { "-" })
            DebugLine("L-STICK", "x=%+.2f  y=%+.2f".format(state.stickX, state.stickY))
            DebugLine("R-STICK", "x=%+.2f  y=%+.2f".format(state.rStickX, state.rStickY))
            MotionReadout(motion)
            DebugLine("TX", "$pps Hz")

            Spacer(Modifier.height(16.dp))
        }
    }
}

@Composable
private fun DebugLine(label: String, value: String) {
    Row(modifier = Modifier.fillMaxWidth()) {
        Text(
            text = label,
            fontFamily = FontFamily.Monospace,
            fontSize = 11.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.width(64.dp)
        )
        Text(
            text = value,
            fontFamily = FontFamily.Monospace,
            fontSize = 11.sp,
            color = MaterialTheme.colorScheme.onSurface
        )
    }
}

/** 输出模式三选一的小胶囊按钮。 */
@Composable
private fun ModeChip(
    text: String,
    selected: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit
) {
    val bg = if (selected) {
        MaterialTheme.colorScheme.primary
    } else {
        MaterialTheme.colorScheme.surfaceVariant
    }
    val fg = if (selected) {
        MaterialTheme.colorScheme.onPrimary
    } else {
        MaterialTheme.colorScheme.onSurfaceVariant
    }
    Box(
        modifier = modifier
            .height(38.dp)
            .clip(RoundedCornerShape(10.dp))
            .background(bg)
            .clickable { onClick() },
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.labelLarge,
            fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal,
            color = fg
        )
    }
}

/**
 * 体感调试读数。
 *
 * 传感器每秒回 100~200 次，如果把这些值做成 Compose state，
 * 抽屉（即使收起来也一直在组合树里）会跟着以 200Hz 重组，
 * 主线程和渲染线程会白白烧掉 40% 以上的 CPU。
 * 这里改成普通字段 + 200ms 轮询：肉眼看起来一样，CPU 立刻降下来。
 */
@Composable
private fun MotionReadout(motion: MotionController) {
    var tick by remember { mutableIntStateOf(0) }
    LaunchedEffect(Unit) {
        while (true) {
            delay(200)
            tick++
        }
    }
    // 读一下 tick 才会随它重组；下面的体感数值是普通字段，不参与快照系统
    if (tick % 2 == -1) return
    DebugLine("GYRO", "x=%+.2f  y=%+.2f  z=%+.2f".format(motion.gx, motion.gy, motion.gz))
    DebugLine("ACC", "x=%+.2f  y=%+.2f  z=%+.2f".format(motion.ax, motion.ay, motion.az))
    DebugLine("DSU", "g=(%+.1f,%+.1f,%+.1f) a=(%+.2f,%+.2f,%+.2f)".format(
        motion.dsuGx, motion.dsuGy, motion.dsuGz, motion.dsuAx, motion.dsuAy, motion.dsuAz))
}

package com.androidmcp.bridge.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.androidmcp.bridge.ui.theme.MonoStyle
import com.androidmcp.bridge.ui.theme.spacing

internal data class PermissionLine(val id: String, val label: String, val granted: Boolean)

internal data class MainUi(
    val gateOpen: Boolean,
    val serviceRunning: Boolean,
    val address: String,
    val port: Int,
    val a11yConnected: Boolean,
    val notificationAccess: Boolean,
    val secureSettings: Boolean,
    val screenshotAvailable: Boolean,
    val missingRequired: Int,
    val token: String,
    val muted: Boolean,
    val keepAwake: Boolean,
    val permissions: List<PermissionLine>,
    val selfTest: String?,
    /** 无障碍在系统设置里已勾选，但服务还没连上（重装后短暂出现）。 */
    val a11yReconnecting: Boolean = false,
)

internal class MainActions(
    val openAccessibility: () -> Unit,
    val recheck: () -> Unit,
    val copyToken: () -> Unit,
    val rotateToken: () -> Unit,
    val toggleMute: () -> Unit,
    val openNotificationAccess: () -> Unit,
    val openOverlay: () -> Unit,
    val openDeveloperOptions: () -> Unit,
    val openBattery: () -> Unit,
    val toggleKeepAwake: () -> Unit,
    val selfTest: () -> Unit,
    val stopBridge: () -> Unit,
)

@Composable
internal fun MainScreen(ui: MainUi, actions: MainActions) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .windowInsetsPadding(WindowInsets.safeDrawing)
            .verticalScroll(rememberScrollState())
            .padding(horizontal = MaterialTheme.spacing.lg, vertical = MaterialTheme.spacing.md),
        verticalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.md),
    ) {
        Header(ui)
        if (ui.gateOpen) {
            StatusSection(ui)
            TokenSection(ui, actions)
            ActionsSection(ui, actions)
            PermissionsSection(ui)
            ui.selfTest?.let { SelfTestSection(it) }
        } else {
            GateSection(ui, actions)
        }
        Spacer(Modifier.height(MaterialTheme.spacing.lg))
    }
}

@Composable
private fun Header(ui: MainUi) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Column {
            Text("AndroidMcpBridge", style = MaterialTheme.typography.headlineSmall)
            Text(
                "本机 MCP 桥 · 端口 ${ui.port}",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Pill(
            text = if (ui.serviceRunning) "运行中" else "已停止",
            container = if (ui.serviceRunning) {
                MaterialTheme.colorScheme.primaryContainer
            } else {
                MaterialTheme.colorScheme.surfaceContainerHighest
            },
            content = if (ui.serviceRunning) {
                MaterialTheme.colorScheme.onPrimaryContainer
            } else {
                MaterialTheme.colorScheme.onSurfaceVariant
            },
        )
    }
}

@Composable
private fun GateSection(ui: MainUi, actions: MainActions) {
    val reconnecting = ui.a11yReconnecting
    SectionCard(
        title = if (reconnecting) "无障碍正在重连" else "功能已锁定",
        subtitle = if (reconnecting) {
            "系统里已开启，服务还没连上：升级或重装后要重新绑定，通常几秒后自动恢复。"
        } else {
            "桥的一切操作都依赖无障碍服务：点击、滑动、读界面、截屏都需要它。"
        },
    ) {
        Text(
            if (reconnecting) {
                "如果一直停在这里，去 设置 → 无障碍 → 已安装的应用 → AndroidMcpBridge 里关一次再打开。"
            } else {
                "请在 设置 → 无障碍 → 已安装的应用 → AndroidMcpBridge 中开启，然后回到这里。"
            },
            style = MaterialTheme.typography.bodyMedium,
        )
        Spacer(Modifier.height(MaterialTheme.spacing.md))
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
        KeyValueRow("桥服务", if (ui.serviceRunning) "运行中" else "已停止")
        KeyValueRow("局域网", ui.address)
        KeyValueRow(
            "缺少权限",
            "${ui.missingRequired} 项必要权限",
            MaterialTheme.colorScheme.error,
        )
        Spacer(Modifier.height(MaterialTheme.spacing.md))
        Button(onClick = if (reconnecting) actions.recheck else actions.openAccessibility, modifier = Modifier.fillMaxWidth()) {
            Text(if (reconnecting) "重新检测" else "去开启无障碍")
        }
        if (!reconnecting) {
            TextButton(onClick = actions.recheck, modifier = Modifier.fillMaxWidth()) {
                Text("重新检测")
            }
        }
    }
}

@Composable
private fun StatusSection(ui: MainUi) {
    SectionCard(title = "服务状态") {
        KeyValueRow("地址", "${ui.address}:${ui.port}")
        KeyValueRow(
            "无障碍",
            if (ui.a11yConnected) "已连接" else "未开启",
            if (ui.a11yConnected) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.error,
        )
        KeyValueRow("通知使用权", if (ui.notificationAccess) "已授予" else "未授予")
        KeyValueRow("安全设置写入", if (ui.secureSettings) "已授予" else "未授予")
        KeyValueRow(
            "截屏接口",
            if (ui.screenshotAvailable) "可用" else "需 Android 11 及以上",
        )
    }
}

@Composable
private fun TokenSection(ui: MainUi, actions: MainActions) {
    SectionCard(
        title = "访问令牌",
        subtitle = "PC 侧填入 ANDROID_BRIDGE_TOKEN；轮换后要同步更新。",
    ) {
        Surface(
            color = MaterialTheme.colorScheme.surfaceContainerHighest,
            shape = MaterialTheme.shapes.small,
            modifier = Modifier.fillMaxWidth(),
        ) {
            SelectionContainer {
                Text(
                    ui.token,
                    style = MonoStyle,
                    color = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.padding(MaterialTheme.spacing.md),
                )
            }
        }
        Spacer(Modifier.height(MaterialTheme.spacing.md))
        Row(horizontalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.sm)) {
            OutlinedButton(onClick = actions.copyToken, modifier = Modifier.weight(1f)) {
                Text("复制令牌")
            }
            TextButton(onClick = actions.rotateToken, modifier = Modifier.weight(1f)) {
                Text("轮换令牌")
            }
        }
    }
}

@Composable
private fun ActionsSection(ui: MainUi, actions: MainActions) {
    SectionCard(title = "常用操作") {
        Row(horizontalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.sm)) {
            FilledTonalButton(onClick = actions.toggleMute, modifier = Modifier.weight(1f)) {
                Text(if (ui.muted) "取消静音" else "静音媒体", maxLines = 1)
            }
            FilledTonalButton(onClick = actions.toggleKeepAwake, modifier = Modifier.weight(1f)) {
                Text(if (ui.keepAwake) "关闭常亮" else "开启常亮", maxLines = 1)
            }
        }
        Spacer(Modifier.height(MaterialTheme.spacing.sm))
        Row(horizontalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.sm)) {
            OutlinedButton(onClick = actions.openNotificationAccess, modifier = Modifier.weight(1f)) {
                Text("通知使用权", maxLines = 1)
            }
            OutlinedButton(onClick = actions.openOverlay, modifier = Modifier.weight(1f)) {
                Text("悬浮窗", maxLines = 1)
            }
        }
        Spacer(Modifier.height(MaterialTheme.spacing.sm))
        Row(horizontalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.sm)) {
            OutlinedButton(onClick = actions.openDeveloperOptions, modifier = Modifier.weight(1f)) {
                Text("开发者选项", maxLines = 1)
            }
            OutlinedButton(onClick = actions.openBattery, modifier = Modifier.weight(1f)) {
                Text("电池优化", maxLines = 1)
            }
        }
        Spacer(Modifier.height(MaterialTheme.spacing.lg))
        Button(onClick = actions.selfTest, modifier = Modifier.fillMaxWidth()) {
            Text("运行自检")
        }
        TextButton(
            onClick = actions.stopBridge,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text("停止桥服务", color = MaterialTheme.colorScheme.error, fontWeight = FontWeight.Medium)
        }
    }
}

@Composable
private fun PermissionsSection(ui: MainUi) {
    SectionCard(
        title = "权限状态",
        subtitle = "PC 可经 /v1/permission/request 申请，手机侧确认后才生效。",
    ) {
        ui.permissions.forEachIndexed { index, line ->
            if (index > 0) {
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            }
            PermissionRow(line.id, line.granted)
        }
    }
}

@Composable
private fun SelfTestSection(text: String) {
    SectionCard(title = "自检结果") {
        Box {
            SelectionContainer {
                Text(text, style = MonoStyle)
            }
        }
    }
}

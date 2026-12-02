package com.androidmcp.bridge.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Build
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.Button
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import com.androidmcp.bridge.Permissions
import com.androidmcp.bridge.ui.theme.MonoStyle
import com.androidmcp.bridge.ui.theme.spacing

/**
 * 一行权限，两个方向分开：[scope] 为 [Permissions.SCOPE_LOCAL] 时用户能自己授，
 * 为 [Permissions.SCOPE_PC] 时只能由 PC 发起申请。
 */
internal data class PermissionLine(
    val id: String,
    val label: String,
    val granted: Boolean,
    val scope: String,
)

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
    val smsEnabled: Boolean,
    val permissions: List<PermissionLine>,
    val selfTest: String?,
    /** 无障碍在系统设置里已勾选，但服务还没连上（重装后短暂出现）。 */
    val a11yReconnecting: Boolean = false,
)

internal class MainActions(
    val openAccessibility: () -> Unit,
    val recheck: () -> Unit,
    val requestPermission: (String) -> Unit,
    val copyToken: () -> Unit,
    val rotateToken: () -> Unit,
    val toggleMute: () -> Unit,
    val toggleKeepAwake: () -> Unit,
    val toggleSms: (Boolean) -> Unit,
    val selfTest: () -> Unit,
    val stopBridge: () -> Unit,
)

private data class BridgeTab(val label: String, val icon: ImageVector)

private val BridgeTabs = listOf(
    BridgeTab("概览", Icons.Filled.Home),
    BridgeTab("能力", Icons.Filled.Build),
    BridgeTab("设置", Icons.Filled.Settings),
)

@Composable
internal fun MainScreen(ui: MainUi, actions: MainActions) {
    var selected by rememberSaveable { mutableIntStateOf(0) }
    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        bottomBar = {
            NavigationBar(containerColor = MaterialTheme.colorScheme.surfaceContainer) {
                BridgeTabs.forEachIndexed { index, tab ->
                    NavigationBarItem(
                        selected = selected == index,
                        onClick = { selected = index },
                        icon = { Icon(tab.icon, contentDescription = null) },
                        label = { Text(tab.label) },
                    )
                }
            }
        },
    ) { inner ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(inner),
        ) {
            Header(
                ui = ui,
                modifier = Modifier.padding(
                    start = MaterialTheme.spacing.lg,
                    end = MaterialTheme.spacing.lg,
                    top = MaterialTheme.spacing.md,
                    bottom = MaterialTheme.spacing.sm,
                ),
            )
            Column(
                modifier = Modifier
                    .weight(1f)
                    .verticalScroll(rememberScrollState())
                    .padding(
                        start = MaterialTheme.spacing.lg,
                        end = MaterialTheme.spacing.lg,
                        top = MaterialTheme.spacing.sm,
                        bottom = MaterialTheme.spacing.lg,
                    ),
                verticalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.md),
            ) {
                when (selected) {
                    0 -> OverviewTab(ui, actions)
                    1 -> CapabilitiesTab(ui, actions)
                    else -> SettingsTab(ui, actions)
                }
            }
        }
    }
}

@Composable
private fun Header(ui: MainUi, modifier: Modifier = Modifier) {
    Row(
        modifier = modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Column(modifier = Modifier.weight(1f)) {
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

// ------------------------------------------------------------------ 概览
@Composable
private fun OverviewTab(ui: MainUi, actions: MainActions) {
    if (!ui.gateOpen) {
        GateSection(ui, actions)
        return
    }
    SectionCard(
        title = "连接",
        subtitle = "PC 侧填进 ANDROID_BRIDGE_HOST / PORT / TOKEN 就能连上这台设备。",
    ) {
        KeyValueRow("局域网地址", ui.address)
        KeyValueRow("端口", ui.port.toString())
        KeyValueRow(
            "无障碍服务",
            if (ui.a11yConnected) "已连接" else "未连接",
            if (ui.a11yConnected) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.error,
        )
        KeyValueRow(
            "必要权限",
            if (ui.missingRequired == 0) "齐全" else "缺 ${ui.missingRequired} 项",
            if (ui.missingRequired == 0) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.error,
        )
    }

    SectionCard(
        title = "能力状态",
        subtitle = "这里只读；开关在「能力」页，权限在「能力 → 本机权限」授予。",
    ) {
        CapabilityRow("读界面（a11y）", ui.a11yConnected)
        CapabilityRow("截屏", ui.screenshotAvailable)
        CapabilityRow("通知使用权", ui.notificationAccess)
        CapabilityRow("写入安全设置", ui.secureSettings)
        CapabilityRow("短信读取", ui.smsEnabled, note = "默认关闭")
    }

    SectionCard(title = "自检", subtitle = "在本机跑一次读树与截屏，不改设备状态。") {
        SettingRow(title = "运行自检", description = "读一次界面树与截图，结果附在本卡片下方") {
            RowAction("运行", actions.selfTest, tonal = true)
        }
        ui.selfTest?.let { report ->
            Spacer(Modifier.height(MaterialTheme.spacing.sm))
            Surface(
                color = MaterialTheme.colorScheme.surfaceContainerHighest,
                shape = MaterialTheme.shapes.small,
                modifier = Modifier.fillMaxWidth(),
            ) {
                SelectionContainer {
                    Text(
                        report,
                        style = MonoStyle,
                        modifier = Modifier.padding(MaterialTheme.spacing.md),
                    )
                }
            }
        }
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
        KeyValueRow("桥服务", if (ui.serviceRunning) "运行中" else "已停止")
        KeyValueRow("局域网", ui.address)
        KeyValueRow(
            "缺少权限",
            "${ui.missingRequired} 项必要权限",
            MaterialTheme.colorScheme.error,
        )
        Spacer(Modifier.height(MaterialTheme.spacing.sm))
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
        SettingRow(
            title = "无障碍服务",
            description = if (reconnecting) {
                "系统里已勾选，但服务没连上；先关一次再打开通常能恢复"
            } else {
                "去系统设置里勾选 AndroidMcpBridge，回来这里会自动检测"
            },
        ) {
            RowAction(
                label = if (reconnecting) "重新检测" else "去开启",
                onClick = if (reconnecting) actions.recheck else actions.openAccessibility,
                tonal = true,
            )
        }
        if (!reconnecting) {
            SettingRow(title = "已开启但状态没变", description = "回到本页后状态每 2 秒刷新一次，也可以手动重测") {
                TextButton(onClick = actions.recheck, contentPadding = rowButtonPadding()) {
                    Text("重新检测")
                }
            }
        }
    }
}

// ------------------------------------------------------------------ 能力
@Composable
private fun CapabilitiesTab(ui: MainUi, actions: MainActions) {
    SectionCard(
        title = "设备开关",
        subtitle = "改的是这台手机的状态，PC 侧下次调用立即生效。",
    ) {
        SwitchRow(
            title = "静音媒体",
            description = "只静音媒体流，来电铃声和闹钟不受影响。",
            checked = ui.muted,
            onCheckedChange = { actions.toggleMute() },
        )
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
        SwitchRow(
            title = "屏幕常亮",
            description = "跑任务时不让屏幕熄灭，耗电会增加。",
            checked = ui.keepAwake,
            onCheckedChange = { actions.toggleKeepAwake() },
        )
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
        SwitchRow(
            title = "短信读取",
            description = "只读收件箱，不能发短信；关掉后任何调用都会被拒绝。",
            checked = ui.smsEnabled,
            onCheckedChange = actions.toggleSms,
        )
    }

    val local = ui.permissions.filter { it.scope == Permissions.SCOPE_LOCAL }
    val pc = ui.permissions.filter { it.scope == Permissions.SCOPE_PC }

    SectionCard(
        title = "本机权限",
        subtitle = "给这台手机上的 App 的权限。未授予的项目右侧给出「申请」或「去设置」，点了直接进对应的系统入口。",
    ) {
        local.forEachIndexed { index, line ->
            if (index > 0) {
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            }
            PermissionRow(line, actions.requestPermission)
        }
    }

    SectionCard(
        title = "PC 可用能力",
        subtitle = "桥替电脑干活需要的能力。只能由 PC 发 /v1/permission/request 申请，你在手机上确认后才生效——这里不提供主动开启。",
    ) {
        pc.forEachIndexed { index, line ->
            if (index > 0) {
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            }
            PcCapabilityRow(line)
        }
    }
}

// ------------------------------------------------------------------ 设置
@Composable
private fun SettingsTab(ui: MainUi, actions: MainActions) {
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
        Spacer(Modifier.height(MaterialTheme.spacing.sm))
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
        SettingRow(title = "复制令牌", description = "放到 PC 侧的 ANDROID_BRIDGE_TOKEN") {
            OutlinedButton(onClick = actions.copyToken, contentPadding = rowButtonPadding()) {
                Text("复制")
            }
        }
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
        SettingRow(title = "轮换令牌", description = "旧令牌立即失效，PC 侧要同步改") {
            OutlinedButton(onClick = actions.rotateToken, contentPadding = rowButtonPadding()) {
                Text("轮换")
            }
        }
    }

    SectionCard(
        title = "服务",
        subtitle = "停止后 PC 侧所有调用会失败，无障碍勾选保持不动。",
    ) {
        KeyValueRow("监听地址", "${ui.address}:${ui.port}")
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
        SettingRow(title = "重新检测状态", description = "手动刷新一次权限与连接状态") {
            FilledTonalButton(onClick = actions.recheck, contentPadding = rowButtonPadding()) {
                Text("检测")
            }
        }
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
        SettingRow(title = "停止桥服务", description = "停止后要重新打开 App 才会恢复") {
            TextButton(
                onClick = actions.stopBridge,
                contentPadding = rowButtonPadding(),
            ) {
                Text(
                    "停止",
                    color = MaterialTheme.colorScheme.error,
                    fontWeight = FontWeight.Medium,
                )
            }
        }
    }
}

// ------------------------------------------------------------------ 行内组件
@Composable
private fun CapabilityRow(label: String, available: Boolean, note: String? = null) {
    SettingRow(
        title = label,
        description = note,
    ) {
        GrantedPill(available, yes = "可用", no = "不可用")
    }
}

@Composable
private fun PermissionRow(line: PermissionLine, onRequest: (String) -> Unit) {
    val how = Permissions.how(line.id)
    SettingRow(
        title = line.label,
        description = "${categoryLabel(line.id)} · ${howLabel(line.id)}",
    ) {
        when {
            line.granted -> GrantedPill(true)
            how == "system_dialog" -> RowAction("申请", { onRequest(line.id) }, tonal = true)
            how == "manual" -> RowAction("去设置", { onRequest(line.id) })
            else -> Text(
                howLabel(line.id),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun PcCapabilityRow(line: PermissionLine) {
    SettingRow(
        title = line.label,
        description = Permissions.risk(line.id),
    ) {
        GrantedPill(line.granted, yes = "已开放", no = "未开放")
    }
}

@Composable
private fun SwitchRow(
    title: String,
    description: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    SettingRow(title = title, description = description) {
        Switch(checked = checked, onCheckedChange = onCheckedChange)
    }
}

@Composable
private fun RowAction(label: String, onClick: () -> Unit, tonal: Boolean = false) {
    if (tonal) {
        FilledTonalButton(onClick = onClick, contentPadding = rowButtonPadding()) {
            Text(label)
        }
    } else {
        OutlinedButton(onClick = onClick, contentPadding = rowButtonPadding()) {
            Text(label)
        }
    }
}

@Composable
private fun rowButtonPadding(): PaddingValues = PaddingValues(
    horizontal = MaterialTheme.spacing.md,
    // 竖直内边距同时负责触控高度：md×2 + 文字 ≈ 52dp，满足 48dp 下限，
    // 免得行内按钮被内容高度压扁成 20dp 的细条。
    vertical = MaterialTheme.spacing.md,
)

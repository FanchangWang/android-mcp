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
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Build
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Phone
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.ButtonDefaults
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
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import com.androidmcp.bridge.Permissions
import com.androidmcp.bridge.ui.theme.MonoStyle
import com.androidmcp.bridge.ui.theme.spacing

/**
 * 一行权限。[scope] 决定用户能不能自己给：local 可以（未授予时给动作），
 * pc 只能由 PC 发起申请，界面只显示状态。
 */
internal data class PermissionLine(
    val id: String,
    val label: String,
    val granted: Boolean,
    val scope: String,
)

/** 一条已配对的电脑：标题是电脑名，副标题是身份与最近来源。 */
internal data class PairedDeviceRow(
    val entryId: String,
    val title: String,
    val detail: String,
)

/**
 * 三个页面各管一件事：
 * 连接 = 怎么连上这台手机（服务、地址、令牌、自检）
 * 能力 = 桥能为 PC 做什么（一张能力矩阵，按用途分组）
 * 设备 = 这台手机现在的行为与硬件状态
 */
internal data class MainUi(
    val gateOpen: Boolean,
    val serviceRunning: Boolean,
    val address: String,
    val port: Int,
    val a11yConnected: Boolean,
    /** 无障碍在系统设置里已勾选，但服务还没连上（重装后短暂出现）。 */
    val a11yReconnecting: Boolean,
    val token: String,
    val muted: Boolean,
    val keepAwake: Boolean,
    val smsEnabled: Boolean,
    val permissions: List<PermissionLine>,
    val selfTest: String?,
    val deviceLine: String,
    val appVersion: String,
    val screenLine: String,
    val screenState: String,
    val paired: List<PairedDeviceRow>,
)

internal class MainActions(
    val openAccessibility: () -> Unit,
    val requestPermission: (String) -> Unit,
    val copyToken: () -> Unit,
    val rotateToken: () -> Unit,
    val startBridge: () -> Unit,
    val stopBridge: () -> Unit,
    val selfTest: () -> Unit,
    val toggleMute: () -> Unit,
    val toggleKeepAwake: () -> Unit,
    val toggleSms: (Boolean) -> Unit,
    val revokePaired: (String) -> Unit,
    val revokeAllPaired: () -> Unit,
)

private data class BridgeTab(val label: String, val icon: ImageVector)

private val BridgeTabs = listOf(
    BridgeTab("连接", Icons.Filled.Home),
    BridgeTab("本机能力", Icons.Filled.Build),
    BridgeTab("PC 授权", Icons.Filled.Share),
    BridgeTab("设备", Icons.Filled.Phone),
)

/** 能力矩阵的分组：按「拿它能干什么」排，而不是按权限清单顺序。 */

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
            if (!ui.gateOpen) GateBanner(ui, actions)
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
                    0 -> ConnectTab(ui, actions)
                    1 -> LocalCapabilitiesTab(ui, actions)
                    2 -> PcCapabilitiesTab(ui)
                    else -> DeviceTab(ui, actions)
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
                "v${ui.appVersion} · MCP 桥",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        GrantedPill(ui.serviceRunning, yes = "运行中", no = "已停止")
    }
}

/** 全局提示条：无障碍没开时，三个页面顶部都会出现，而不是只在某一页。 */
@Composable
private fun GateBanner(ui: MainUi, actions: MainActions) {
    val reconnecting = ui.a11yReconnecting
    Surface(
        color = MaterialTheme.colorScheme.errorContainer,
        shape = MaterialTheme.shapes.medium,
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = MaterialTheme.spacing.lg),
    ) {
        Row(
            modifier = Modifier.padding(MaterialTheme.spacing.md),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.md),
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    if (reconnecting) "无障碍正在重连" else "无障碍未开启，桥不可用",
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onErrorContainer,
                )
                Text(
                    if (reconnecting) {
                        "系统里已勾选，服务还没连上；升级或重装后要重新绑定，通常几秒恢复"
                    } else {
                        "点击、读界面、截屏都依赖它。去系统设置里勾选 AndroidMcpBridge"
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onErrorContainer,
                )
            }
            RowAction("去开启", actions.openAccessibility, tonal = true)
        }
    }
}

// ------------------------------------------------------------------ 连接
@Composable
private fun ConnectTab(ui: MainUi, actions: MainActions) {
    SectionCard(
        title = "桥服务",
        subtitle = "PC 侧把地址、端口、令牌填进 .env 就能连上；服务停了 PC 的调用会全部失败。",
    ) {
        SettingRow(
            title = "运行状态",
            description = "监听 ${ui.address}:${ui.port}",
        ) {
            Row(
                horizontalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.sm),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                GrantedPill(ui.serviceRunning, yes = "运行中", no = "已停止")
                if (ui.serviceRunning) {
                    RowAction("停止", actions.stopBridge, danger = true)
                } else {
                    RowAction("启动", actions.startBridge, tonal = true)
                }
            }
        }
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
        SettingRow(
            title = "无障碍服务",
            description = if (ui.a11yConnected) {
                "已连接，桥可以读界面与点击"
            } else if (ui.a11yReconnecting) {
                "系统里已勾选，服务正在重连"
            } else {
                "未开启：没有它就没有读屏和点击"
            },
        ) {
            Row(
                horizontalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.sm),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                GrantedPill(ui.a11yConnected, yes = "已连接", no = "未连接")
                if (!ui.a11yConnected) {
                    RowAction("去开启", actions.openAccessibility, tonal = true)
                }
            }
        }
    }

    SectionCard(
        title = "PC 接入令牌",
        subtitle = "只显示在这台手机上。换机器或怀疑泄露时轮换一次，旧令牌立刻失效。",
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
        SettingRow(title = "复制", description = "粘贴到 PC 侧 ANDROID_BRIDGE_TOKEN") {
            RowAction("复制", actions.copyToken)
        }
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
        SettingRow(title = "轮换", description = "旧令牌立即失效，PC 侧要同步改") {
            RowAction("轮换", actions.rotateToken)
        }
    }

    SectionCard(
        title = "已配对的电脑",
        subtitle = "PC 主动申请、你在这台手机上点过「同意」的电脑。撤销后那台电脑立刻失去访问权。",
    ) {
        if (ui.paired.isEmpty()) {
            Text(
                "还没有电脑配对。PC 发起配对后这里会出现确认项，同意即写入。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        } else {
            ui.paired.forEachIndexed { index, row ->
                if (index > 0) HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                SettingRow(title = row.title, description = row.detail) {
                    RowAction("撤销", { actions.revokePaired(row.entryId) }, danger = true)
                }
            }
            if (ui.paired.size > 1) {
                Spacer(Modifier.height(MaterialTheme.spacing.sm))
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                SettingRow(title = "全部撤销", description = "清空整张白名单，所有电脑都要重新配对") {
                    RowAction("全部撤销", actions.revokeAllPaired, danger = true)
                }
            }
        }
    }

    SectionCard(
        title = "自检",
        subtitle = "在本机读一次界面树、截一张图，不改任何状态。用来确认「通了」。",
    ) {
        SettingRow(title = "运行一次", description = "结果附在本卡片下方") {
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
                    Text(report, style = MonoStyle, modifier = Modifier.padding(MaterialTheme.spacing.md))
                }
            }
        }
    }
}

// ------------------------------------------------------------------ 本机能力
@Composable
private fun LocalCapabilitiesTab(ui: MainUi, actions: MainActions) {
    val byId = ui.permissions.associateBy { it.id }
    val groups = listOf(
        Triple("读屏与操作", "桥最底层的两个能力，都随无障碍服务走。", listOf(Permissions.ACCESSIBILITY, Permissions.SCREENSHOT)),
        Triple(
            "应用与文件",
            "列 App、读写共享存储、装 APK。",
            listOf(Permissions.APP_LIST, Permissions.FILE_ACCESS, Permissions.INSTALL_PACKAGES, Permissions.USAGE_STATS),
        ),
        Triple(
            "通知与系统",
            "读通知、调静音、改勿扰、在后台弹窗。短信只读，总开关在「设备」页。",
            listOf(
                Permissions.NOTIFICATION_LISTENER,
                Permissions.POST_NOTIFICATIONS,
                Permissions.OVERLAY,
                Permissions.DND,
                Permissions.BATTERY,
                Permissions.AUDIO_MUTE,
                Permissions.SMS,
            ),
        ),
    )

    PageIntro("这些权限属于这个 App，手机端点一下就能给；PC 也可以代你申请一次，会在手机上弹审批页。")
    groups.forEach { (title, subtitle, ids) ->
        SectionCard(title = title, subtitle = subtitle) {
            ids.forEachIndexed { index, id ->
                val line = byId[id] ?: return@forEachIndexed
                if (index > 0) HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                CapabilityLine(line, ui, actions)
            }
        }
    }
}

// ------------------------------------------------------------------ PC 授权
/** 只能由 PC 发起的三项：改的是整机调试开关或要把配对码交出去，手机端没有可点的入口。 */
private val PcOnlyCapabilities = listOf(
    Permissions.ADB_WIRELESS,
    Permissions.DEVELOPER_OPTIONS,
    Permissions.ADB_PAIRING,
)

@Composable
private fun PcCapabilitiesTab(ui: MainUi) {
    val byId = ui.permissions.associateBy { it.id }
    PageIntro(
        "PC 能拿到的全部能力都列在这里，右侧只报此刻能不能用。要给某项授权，" +
            "到「本机能力」页点按钮，或让 PC 发一次权限申请（手机上弹一次勾选审批页，可整批确认）。",
    )
    SectionCard(title = "只能由 PC 发起", subtitle = "这三项改的是整机调试开关或配对码，手机端不提供按钮。") {
        PcOnlyCapabilities.forEachIndexed { index, id ->
            val line = byId[id] ?: return@forEachIndexed
            if (index > 0) HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            PcAbilityLine(line, ui)
        }
    }
    val shared = Permissions.all().filter { it !in PcOnlyCapabilities }
    SectionCard(title = "PC 也能申请", subtitle = "这些本机自己也能给；由 PC 发起时走审批页，结果同样写回这里。") {
        shared.forEachIndexed { index, id ->
            val line = byId[id] ?: return@forEachIndexed
            if (index > 0) HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            PcAbilityLine(line, ui)
        }
    }
}

/** PC 视角的能力行：只报状态，不给按钮——发起权在电脑那边。 */
@Composable
private fun PcAbilityLine(line: PermissionLine, ui: MainUi) {
    val risk = Permissions.risk(line.id).ifEmpty { howLabel(line.id) }
    val available = when {
        // 短信是双条件：权限给了、设备侧开关也开着，PC 才真的读得到。
        line.id == Permissions.SMS -> line.granted && ui.smsEnabled
        else -> line.granted
    }
    val unavailable = if (line.id == Permissions.SMS && line.granted) "未开启" else "不可用"
    SettingRow(title = line.label, description = risk) {
        GrantedPill(available, yes = "可用", no = unavailable)
    }
}

@Composable
private fun PageIntro(text: String) {
    Text(
        text,
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

@Composable
private fun CapabilityLine(line: PermissionLine, ui: MainUi, actions: MainActions) {
    val id = line.id
    val risk = Permissions.risk(id).ifEmpty { howLabel(id) }
    val isPc = line.scope == Permissions.SCOPE_PC
    SettingRow(title = line.label, description = risk) {
        when {
            // PC 组只给状态，不给按钮：改的是整机调试开关，必须由 PC 走审批。
            isPc -> GrantedPill(line.granted, yes = "已开放", no = "未开放")
            id == Permissions.SMS -> when {
                !line.granted -> RowAction("申请", { actions.requestPermission(id) }, tonal = true)
                ui.smsEnabled -> GrantedPill(true, yes = "可用")
                else -> GrantedPill(false, yes = "可用", no = "未开启")
            }
            // 小米/HyperOS 上这次弹框就是唯一一次授权；其它机型安装即得，不会走到这里。
            id == Permissions.APP_LIST && !line.granted ->
                RowAction("申请", { actions.requestPermission(id) }, tonal = true)
            line.granted -> GrantedPill(true, yes = "可用")
            Permissions.how(id) == "system_dialog" -> RowAction("申请", { actions.requestPermission(id) }, tonal = true)
            Permissions.how(id) == "manual" -> RowAction("去设置", { actions.requestPermission(id) })
            // 没有独立授权的项（截屏）也占一个同尺寸胶囊，右侧才是一条直线。
            else -> Pill(
                text = "随无障碍",
                container = MaterialTheme.colorScheme.surfaceContainerHighest,
                content = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

// ------------------------------------------------------------------ 设备
@Composable
private fun DeviceTab(ui: MainUi, actions: MainActions) {
    SectionCard(
        title = "行为开关",
        subtitle = "改的是这台手机当下的状态，PC 侧下次调用立刻生效。",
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
            description = "桥运行期间保持亮屏；结束进程后按系统息屏时间自动锁屏。",
            checked = ui.keepAwake,
            onCheckedChange = { actions.toggleKeepAwake() },
        )
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
        SwitchRow(
            title = "短信读取",
            description = "只读收件箱，不能发短信；关掉后 /v1/sms 一律拒绝。没授读取权限时会先弹系统框。",
            checked = ui.smsEnabled,
            onCheckedChange = actions.toggleSms,
        )
    }

    SectionCard(
        title = "设备信息",
        subtitle = "只读；坐标与截图尺寸都按这里的屏幕为准。",
    ) {
        KeyValueRow("机型", ui.deviceLine)
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
        KeyValueRow("屏幕", ui.screenLine)
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
        KeyValueRow("屏幕状态", ui.screenState)
    }
}

// ------------------------------------------------------------------ 行内组件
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

/**
 * 行尾按钮：和状态胶囊共用 [RowControlHeight] / [RowControlMinWidth]，
 * 这样同一屏里所有右侧元素左右边缘对齐，不会一条长一条短。
 *
 * tonal 用于「主行动」（启动、运行、申请），描边用于「次行动」（去设置、复制、轮换），
 * danger 只给会中断服务的动作（停止），仍沿用描边形态，只把文字换成 error 色。
 */
@Composable
private fun RowAction(
    label: String,
    onClick: () -> Unit,
    tonal: Boolean = false,
    danger: Boolean = false,
) {
    val size = Modifier
        .height(RowControlHeight)
        .widthIn(min = RowControlMinWidth)
    val padding = PaddingValues(horizontal = MaterialTheme.spacing.md)
    if (tonal) {
        FilledTonalButton(onClick = onClick, modifier = size, contentPadding = padding) {
            Text(label)
        }
    } else {
        OutlinedButton(
            onClick = onClick,
            modifier = size,
            contentPadding = padding,
            colors = ButtonDefaults.outlinedButtonColors(
                contentColor = if (danger) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface,
            ),
        ) {
            Text(label)
        }
    }
}

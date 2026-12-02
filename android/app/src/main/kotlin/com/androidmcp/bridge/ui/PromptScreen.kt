package com.androidmcp.bridge.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.androidmcp.bridge.Permissions
import com.androidmcp.bridge.ui.theme.spacing

internal data class PromptItem(
    val id: String,
    val reason: String,
    val granted: Boolean,
)

internal data class PromptUi(
    val client: String,
    val items: List<PromptItem>,
    val waitingLabel: String? = null,
)

@Composable
internal fun PromptScreen(
    ui: PromptUi,
    onApprove: (Set<String>) -> Unit,
    onDenyAll: () -> Unit,
    onCancelWaiting: () -> Unit,
) {
    val single = ui.items.size == 1
    val waiting = ui.waitingLabel != null
    // 默认全部勾上，用户自己取消不想要的项。
    var checked by remember(ui.items) {
        mutableStateOf(ui.items.filter { !it.granted }.map { it.id }.toSet())
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black.copy(alpha = 0.45f))
            .padding(horizontal = MaterialTheme.spacing.lg),
        contentAlignment = Alignment.Center,
    ) {
        Card(
            modifier = Modifier
                .widthIn(max = 460.dp)
                .fillMaxWidth(),
            shape = MaterialTheme.shapes.extraLarge,
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
            elevation = CardDefaults.cardElevation(defaultElevation = 8.dp),
        ) {
            Column(
                modifier = Modifier
                    .verticalScroll(rememberScrollState())
                    .padding(MaterialTheme.spacing.lg),
            ) {
                Text("PC 请求权限", style = MaterialTheme.typography.titleLarge)
                Text(
                    "来自 ${ui.client} 的请求",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = MaterialTheme.spacing.xs),
                )

                Spacer(Modifier.height(MaterialTheme.spacing.md))

                if (single) {
                    SingleItem(ui.items.first())
                } else {
                    Text(
                        "共 ${ui.items.size} 项，请逐项确认",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    ui.items.forEachIndexed { index, item ->
                        if (index > 0) {
                            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                        }
                        BatchItem(
                            item = item,
                            checked = checked.contains(item.id),
                            onCheckedChange = { on ->
                                checked = if (on) checked + item.id else checked - item.id
                            },
                        )
                    }
                }

                if (waiting) {
                    Spacer(Modifier.height(MaterialTheme.spacing.md))
                    WaitingBlock(ui.waitingLabel.orEmpty(), onCancelWaiting)
                }

                Spacer(Modifier.height(MaterialTheme.spacing.lg))

                if (single) {
                    val item = ui.items.first()
                    Row(horizontalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.sm)) {
                        TextButton(
                            onClick = onDenyAll,
                            modifier = Modifier.weight(1f),
                        ) { Text("拒绝") }
                        Button(
                            onClick = { onApprove(setOf(item.id)) },
                            modifier = Modifier.weight(1f),
                        ) { Text("同意") }
                    }
                } else {
                    Row(horizontalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.sm)) {
                        TextButton(
                            onClick = onDenyAll,
                            modifier = Modifier.weight(1f),
                        ) { Text("全部拒绝") }
                        Button(
                            onClick = { onApprove(checked) },
                            enabled = checked.isNotEmpty(),
                            modifier = Modifier.weight(1f),
                        ) { Text("同意所选") }
                    }
                }

                Text(
                    if (single) {
                        hintFor(ui.items.first())
                    } else {
                        "同意的项会按顺序执行；系统权限弹框会逐条出现，设置页需要你手动打开开关。"
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = MaterialTheme.spacing.sm),
                )
            }
        }
    }
}

/** 单条审批时，底部提示要跟这一项的实际获取方式对应。 */
private fun hintFor(item: PromptItem): String = when {
    item.id == Permissions.ADB_PAIRING ->
        "同意后会自动跳到「无线调试」，替你点开配对码弹窗并读出 6 位码，交回电脑完成配对。"
    item.id == Permissions.ADB_WIRELESS ->
        "同意后会自动跳到「无线调试」并替你打开开关，随后回读系统状态确认。"
    // 小米/HyperOS 会弹一次「获取应用列表」系统框，这也是用户在这台机器上唯一要点的授权。
    item.id == Permissions.APP_LIST ->
        "同意后弹一次系统权限框（小米/HyperOS 才有），选「始终允许」；其他机型安装即得、不用点。"
    // 小米把未知来源落到应用列表，还要过一层「危险」说明页才能拨动开关。
    item.id == Permissions.INSTALL_PACKAGES ->
        "同意后跳到「安装未知应用」：在列表里先点本应用，再勾「我已知晓」+ 点「确定」，开关才会打开；返回时自动判定。"
    item.id == Permissions.USAGE_STATS ->
        "同意后跳到「使用情况访问权限」：打开开关时小米会先弹「危险」说明，勾「我已知晓」+ 点「确定」；返回时自动判定。"
    else -> when (Permissions.how(item.id)) {
        "manual" -> "同意后会跳到系统设置，返回时自动判定结果。"
        "system_dialog" -> "同意后会弹出系统权限框，选“允许”即可。"
        "automatic" -> "这一项不需要额外授权，同意后立即生效。"
        "none" -> "这一项跟随无障碍服务一起生效，无需单独授权。"
        else -> "同意后自动处理。"
    }
}

@Composable
private fun SingleItem(item: PromptItem) {
    Text(
        Permissions.label(item.id),
        style = MaterialTheme.typography.titleMedium,
        modifier = Modifier.padding(bottom = MaterialTheme.spacing.xs),
    )
    ItemDetails(item)
}

@Composable
private fun BatchItem(item: PromptItem, checked: Boolean, onCheckedChange: (Boolean) -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = MaterialTheme.spacing.sm),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Checkbox(
            checked = checked && !item.granted,
            onCheckedChange = { if (!item.granted) onCheckedChange(it) },
            enabled = !item.granted,
        )
        Column(modifier = Modifier.padding(start = MaterialTheme.spacing.sm)) {
            Text(
                Permissions.label(item.id) + if (item.granted) "（已授予）" else "",
                style = MaterialTheme.typography.bodyLarge,
                fontWeight = FontWeight.Medium,
            )
            ItemDetails(item)
        }
    }
}

@Composable
private fun ItemDetails(item: PromptItem) {
    if (item.reason.isNotEmpty()) {
        Text(
            "理由：${item.reason}",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(top = MaterialTheme.spacing.xs),
        )
    }
    val risk = Permissions.risk(item.id)
    if (risk.isNotEmpty()) {
        Text(
            "风险：$risk",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.error,
            modifier = Modifier.padding(top = MaterialTheme.spacing.xs),
        )
    }
    Text(
        howLabel(item.id),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(top = MaterialTheme.spacing.xs),
    )
}

@Composable
private fun WaitingBlock(label: String, onCancel: () -> Unit) {
    Column(modifier = Modifier.fillMaxWidth()) {
        Text(
            "正在等你完成「$label」",
            style = MaterialTheme.typography.bodyLarge,
            fontWeight = FontWeight.Medium,
        )
        Text(
            "在系统设置里打开开关后返回即可，回到桌面或切到别的应用也会自动判定。",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(top = MaterialTheme.spacing.xs),
        )
        Spacer(Modifier.height(MaterialTheme.spacing.sm))
        LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
        TextButton(onClick = onCancel, modifier = Modifier.fillMaxWidth()) {
            Text("没找到开关，先跳过")
        }
    }
}

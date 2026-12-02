package com.androidmcp.bridge

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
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
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import com.androidmcp.bridge.ui.theme.BridgeTheme
import com.androidmcp.bridge.ui.theme.MonoStyle
import com.androidmcp.bridge.ui.theme.spacing

/**
 * 一次配对确认：只有「拒绝 / 同意」两个结果，同意即长期有效。
 * 倒计时显示在「拒绝」按钮上，归零即自动拒绝（denied + reason=timeout），
 * 不留 pending 记录；App 不在前台时由 PC 轮询拿到 expired。
 */
class PairRequestActivity : ComponentActivity() {

    private var requestId: String = ""
    private var finished = false
    private var remainMs by mutableLongStateOf(PairRequests.TTL_MS)
    private val handler = Handler(Looper.getMainLooper())
    private val tick = object : Runnable {
        override fun run() {
            val record = PairRequests.record(requestId)
            if (record == null || record.optString("state") != "pending_user") {
                finish()
                return
            }
            remainMs = maxOf(0L, record.optLong("deadline") - System.currentTimeMillis())
            if (remainMs <= 0L) {
                PairRequests.deny(requestId, "no answer within 30 s")
                finished = true
                toast("已自动拒绝")
                setResult(RESULT_CANCELED)
                finish()
                return
            }
            handler.postDelayed(this, 500L)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        requestId = intent.getStringExtra(EXTRA_ID).orEmpty()
        val record = PairRequests.record(requestId)
        if (record == null || record.optString("state") != "pending_user") {
            finish()
            return
        }
        cancelNotification(this, requestId)
        handler.post(tick)
        setContent {
            BridgeTheme {
                PairPrompt(
                    clientName = record.optString("client_name"),
                    clientId = record.optString("client_id"),
                    address = record.optString("ip"),
                    remainMs = remainMs,
                    onDeny = { deny() },
                    onApprove = { approve() },
                )
            }
        }
    }

    override fun onDestroy() {
        handler.removeCallbacks(tick)
        if (!finished) PairRequests.abandon(requestId)
        super.onDestroy()
    }

    private fun approve() {
        val result = PairRequests.approve(this, requestId)
        finished = true
        if (result == null) {
            toast("这条请求已经失效")
        } else if (result.optString("state") != "approved") {
            toast(result.optString("reason", "配对失败"))
        } else {
            toast("已同意，这台电脑以后可以直接连")
        }
        setResult(RESULT_OK)
        finish()
    }

    private fun deny() {
        PairRequests.deny(requestId)
        finished = true
        toast("已拒绝")
        setResult(RESULT_CANCELED)
        finish()
    }

    private fun toast(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
    }

    companion object {
        private const val EXTRA_ID = "pair_request_id"
        private const val CHANNEL_ID = "pairing"
        private const val CHANNEL_NAME = "配对请求"

        /** @return startActivity 是否成功；系统静默拦截时仍可能返回 true，靠超时兜底。 */
        @JvmStatic
        fun show(context: Context, requestId: String): Boolean = try {
            val intent = Intent(context, PairRequestActivity::class.java)
                .putExtra(EXTRA_ID, requestId)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            context.startActivity(intent)
            true
        } catch (error: Exception) {
            PairRequests.failedLaunch(requestId, "后台无法弹出配对框：请授予悬浮窗，或让 App 保持在前台")
            false
        }

        /**
         * 弹窗之外再发一条高优先级通知：Android 10 起后台启动 Activity 会被静默拦掉，
         * 通知是唯一可靠的兜底入口。没有通知权限时静默跳过。
         */
        @JvmStatic
        fun notifyPending(context: Context, requestId: String, clientName: String, ip: String) {
            if (Build.VERSION.SDK_INT >= 33 &&
                context.checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) !=
                PackageManager.PERMISSION_GRANTED
            ) {
                return
            }
            val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
            try {
                manager.createNotificationChannel(
                    NotificationChannel(CHANNEL_ID, CHANNEL_NAME, NotificationManager.IMPORTANCE_HIGH).apply {
                        description = "有电脑请求连接这台手机"
                    },
                )
                val open = PendingIntent.getActivity(
                    context,
                    requestId.hashCode(),
                    Intent(context, PairRequestActivity::class.java)
                        .putExtra(EXTRA_ID, requestId)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
                )
                val notification = Notification.Builder(context, CHANNEL_ID)
                    .setContentTitle("有电脑请求连接")
                    .setContentText("$clientName（$ip）等待你确认，30 秒内有效")
                    .setSmallIcon(android.R.drawable.stat_notify_chat)
                    .setContentIntent(open)
                    .setAutoCancel(true)
                    .setCategory(Notification.CATEGORY_CALL)
                    .build()
                manager.notify(requestId.hashCode(), notification)
            } catch (ignored: Exception) {
            }
        }

        private fun cancelNotification(context: Context, requestId: String) {
            try {
                (context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager)
                    ?.cancel(requestId.hashCode())
            } catch (ignored: Exception) {
            }
        }
    }
}

@Composable
private fun PairPrompt(
    clientName: String,
    clientId: String,
    address: String,
    remainMs: Long,
    onDeny: () -> Unit,
    onApprove: () -> Unit,
) {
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
            Column(modifier = Modifier.padding(MaterialTheme.spacing.lg)) {
                Text("PC 请求连接", style = MaterialTheme.typography.titleLarge)
                Text(
                    "来自 $clientName",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = MaterialTheme.spacing.xs),
                )
                Spacer(Modifier.height(MaterialTheme.spacing.md))
                Text(clientId, style = MonoStyle, color = MaterialTheme.colorScheme.onSurface)
                Text(
                    address,
                    style = MonoStyle,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = MaterialTheme.spacing.xs),
                )
                Spacer(Modifier.height(MaterialTheme.spacing.sm))
                Text(
                    "同意后这台电脑长期可用，直到你在首页撤销；不点就自动拒绝。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.height(MaterialTheme.spacing.lg))
                Row(horizontalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.sm)) {
                    OutlinedButton(onClick = onDeny, modifier = Modifier.weight(1f)) {
                        Text(
                            "拒绝 · ${(remainMs + 999) / 1000}s",
                            color = if (remainMs < 10_000) MaterialTheme.colorScheme.error
                            else Color.Unspecified,
                        )
                    }
                    Button(onClick = onApprove, modifier = Modifier.weight(1f)) { Text("同意") }
                }
                Text(
                    "只有本次确认，没有「仅这一次」；不确定对方是谁就点拒绝。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = MaterialTheme.spacing.sm),
                )
            }
        }
    }
}

# 权限：怎么申请、怎么看状态

`android_permissions` 返回三部分：`gate`（`open` / `locked`）、`required`（`accessibility`）、`optional` / `guide`（逐项带 `granted`、`how`、`scope`）。

`scope` 决定谁能授：

- `local` — 手机上的 App 权限，用户自己给。未授予时手机界面给「申请」或「去设置」。
- `pc` — `adb_wireless` / `developer_options` / `adb_pairing`，只能由 PC 发申请、手机确认，界面只报状态。

## 十六项

| id | 类别 | 谁授 | 获取方式 | 能做什么 |
|---|---|---|---|---|
| `accessibility` | required | local | 人工去系统设置开 | 桥的全部点击、读屏、截图 |
| `screenshot` | optional | local | 跟随无障碍（API 30+） | 截图 |
| `app_list` | optional | local | 安装即得；小米另有一次系统弹框 | 列应用与启动组件；缺它只能看到自己 |
| `file_access` | optional | local | 人工开「所有文件访问」 | 读写共享存储 |
| `usage_stats` | optional | local | 人工开「使用情况访问」 | 使用时长与前台历史 |
| `install_packages` | optional | local | 人工开「安装未知应用」 | 无 ADB 也能装 APK |
| `do_not_disturb` | optional | local | 人工开「勿扰模式访问」 | 开关勿扰 |
| `sms` | optional | local | 系统运行时弹框（只声明 `READ_SMS`） | 只读短信；系统提示会写成「发送和查看」 |
| `post_notifications` | optional | local | 系统运行时弹框 | 前台服务通知可见 |
| `battery_optimization` | optional | local | 系统确认框（小米跳「耗电详情」选无限制） | 后台不被杀 |
| `notification_listener` | optional | local | 人工开「通知使用权」 | 读结构化通知 |
| `overlay` | optional | local | 人工开「悬浮窗」 | 后台也能弹审批页 |
| `audio_mute` | optional | local | 随安装生效 | 只静音媒体流 |
| `adb_wireless` | guide | pc | 审批页自动跳「无线调试」并代拨 | 无线 adb 可用（双条件 `adb_enabled=1 && adb_wifi_enabled=1`） |
| `developer_options` | guide | pc | 只送到开发者选项列表 | 用户自己拨 |
| `adb_pairing` | guide | pc | 自动代点配对入口并读 6 位码 | PC 执行 `adb pair` |

`guide` 不阻塞任务，`granted` 每次按系统实时值判定，手机界面每 2 秒重读。

## 申请

```
android_permission_request(permissions=["overlay","adb_pairing"], reason="需要后台弹窗并配对无线调试")
  → {"ok": true, "request_id": "pr-…", "accepted": true}
android_permission_status(request_id="pr-…")
  → pending_user →（用户点「同意」）→ finished + results[]
```

要点：

- **一个审批窗列整批**，未授予项默认全勾，用户可取消；全部取消时「同意所选」置灰。
- 返回 `accepted=false` + `code` 表示手机侧直接拒收：限流为同 client + 同权限 60 秒 1 次，同 client 3 分钟最多 2 批（`rate_limited`）。测试多批时换 `client_id`。
- 批次内全部已授予时直接 `finished`，不弹窗。
- 结果只存内存，服务重启后旧 `request_id` 变 `not_found`，重发即可。

## 状态值

| state | 含义 | 下一步 |
|---|---|---|
| `pending_user` | 请求已受理，等用户在手机上操作 | 轮询 `status` |
| `granted` | 已授予 | 继续任务 |
| `denied_user` | 用户拒绝，或从设置页返回但没授权 | 换方案，别再申请同一项 |
| `denied_system` | 系统层没给成 | 提示用户手动开 |
| `pending_manual` | 已送到设置页，需用户自己拨（引导类） | 告知用户去做，别阻塞其它步骤 |
| `manual_gate` | 需要先开无障碍 | 先申请 `accessibility` |
| `failed_launch` | 后台启动被拦 | 给悬浮窗，或让 App 留在前台 |
| `pair_code` | 已读到配对码，附 `pair:{host,port,code}` | 电脑侧立即 `adb pair` |
| `unsupported` | 该项不支持自动获取 | 请用户手动完成 |
| `aborted` | 审批界面被关掉，该项未处理 | 重发 |

## 配对码怎么用

`state=pair_code` 时拿 `pair.host` / `pair.port` / `pair.code`，在电脑上执行：

```
adb pair <host>:<port> <code>
```

成功标志 `Successfully paired ... [guid=…]`。码一次性、5 分钟有效；重复配对同一台电脑只会刷新同一条记录（guid 不变），不必先删旧配对。

## 硬边界

- 不要用 `adb shell pm grant` 代授 `accessibility`、`overlay` 等权限——绕过用户确认，也让审批链路失去验证意义。
- **`pc` 组不要想从手机端「一键打开」**：那三项改的是整机调试开关或要把配对码交出去，只能 PC 申请 → 手机确认。
- 不要让 AI 替用户勾选高风险项（悬浮窗、通知读取、电池优化）。请求里可以列，勾选留给用户。
- `adb_enabled` 关掉后 adb 通道自己恢复不了（除非手机上还有桥且已授 `WRITE_SECURE_SETTINGS`）；关闭前先确认还有别的控制手段。

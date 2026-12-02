# 权限模型与审批流程

`android_permissions` 返回三部分：

- `gate`：`open` / `locked`。`locked` 表示无障碍没开，a11y 通道整体不可用（纯 adb 任务不受影响）。
- `required`：`accessibility`。
- `optional` / `guide`：逐项带 `granted`（是否已授予）、`how`（怎么获得）与 `scope`（谁授）。

`scope` 把权限分成两组，手机端界面也按这两组分区展示：

- `local` —— 手机上的 App 权限，用户自己就能给。未授予时手机界面右侧给「申请」（弹系统框）或「去设置」（跳系统设置页）。
- `pc` —— 桥替电脑干活才需要的开关：`adb_wireless`、`developer_options`、`adb_pairing`。**只能由 PC 发 `/v1/permission/request` 触发、手机端确认后生效**，界面只显示「已开放 / 未开放」，不提供主动开启按钮。

## 十六项权限

| id | 类别 | 谁授 | 获取方式 | 授予后能做什么 |
|---|---|---|---|---|
| `accessibility` | required | local | 人工去系统设置打开（`manual`） | 桥的全部点击/读屏能力 |
| `screenshot` | optional | local | 跟着无障碍服务（`none`） | 截屏 |
| `app_list` | optional | local | 安装即得 `QUERY_ALL_PACKAGES`；MIUI 13/HyperOS 另需系统弹框授「获取应用列表」（`com.android.permission.GET_INSTALLED_APPS`，选「始终允许」） | 列应用与启动组件（`/v1/apps`），纯 a11y 也能按包名拉起 App。只给第一层时只能看到本 App 自己 |
| `file_access` | optional | local | 人工开「所有文件访问」（`manual`） | 读写共享存储里的截图、安装包、导出数据 |
| `usage_stats` | optional | local | 人工开「使用情况访问」（`manual`） | 看应用使用时长与前台历史 |
| `install_packages` | optional | local | 人工开「安装未知应用」（`manual`） | 无 ADB 也能装 APK（仍需系统确认框） |
| `do_not_disturb` | optional | local | 人工开「勿扰模式访问」（`manual`） | 开关勿扰，屏蔽通知声 |
| `sms` | optional | local | 系统运行时弹框（`system_dialog`） | 读短信验证码。系统提示会写成「发送和查看短信」，manifest 只声明 `READ_SMS`，实际只读 |
| `post_notifications` | optional | local | 系统运行时弹框（`system_dialog`） | 前台服务通知可见 |
| `battery_optimization` | optional | local | 系统弹框（`system_dialog`） | 后台不被杀 |
| `notification_listener` | optional | local | 人工开「通知使用权」（`manual`） | 读结构化通知 |
| `overlay` | optional | local | 人工开「悬浮窗」（`manual`） | App 在后台也能弹出审批页 |
| `audio_mute` | optional | local | 随服务生效（`automatic`） | 静音媒体流（铃声/闹钟不动） |
| `adb_wireless` | guide | pc | 审批页自动跳「无线调试」并代拨开关 | 无线 adb 可用 |
| `developer_options` | guide | pc | 只把用户送到开发者选项页 | 用户自己找开关 |
| `adb_pairing` | guide | pc | 自动进「无线调试」→ 代点「使用配对码配对设备」→ 读 6 位码 | PC 用码执行 `adb pair` |

`guide` 类不阻塞任务，`granted` 每次都按系统实时值判定。手机端界面每 2 秒重读一次，从系统设置页授权完回来不用手动刷新。

## 申请流程

```
android_permission_request(permissions=["overlay","adb_pairing"], reason="需要后台弹窗并配对无线调试")
  → {"ok": true, "request_id": "pr-…", "accepted": true}
android_permission_status(request_id="pr-…")
  → pending_user → （用户点「同意」）→ finished + results[]
```

要点：

- **一个审批窗列整批**，未授予项默认全勾，用户可取消；全部取消时「同意所选」置灰。
- 返回 `accepted=false` + `code` 表示手机侧直接拒绝（限流：同 client + 同权限 60 秒 1 次，同 client 3 分钟最多 2 批）。测试时换 `client_id`。
- `state`：`pending_user`（等用户点）/ `finished`（跑完，看 `results`）/ `aborted`（界面被关，未处理项在 `results` 里带 `aborted`）。
- 每项结果 `state` 取值：`granted`、`denied_user`、`denied_system`、`pending_manual`（需要人再去设置里拨）、`failed_launch`、`unsupported`、`aborted`、`pair_code`（附 `pair:{host,port,code}`）。
- 已授予的项会被跳过，全部已授予时直接 `finished`，不弹窗。

## 配对码怎么用

`state=pair_code` 时拿到 `pair.host` / `pair.port` / `pair.code`，在电脑上：

```
adb pair <host>:<port> <code>
```

成功标志 `Successfully paired ... [guid=…]`。配对码一次性、5 分钟有效；重复配对同一台电脑只会刷新同一条设备记录（guid 不变），不必先删旧配对。

## 硬边界

- 不要用 `adb shell pm grant` 去代授 `accessibility`、`overlay` 等权限——那会绕过用户确认，也让审批链路测不出来。用户必须自己点。
- **`pc` 组别想着从手机端「一键打开」**：那三项要么改的是整台机器的调试开关，要么要把配对码交出去，只能走 PC 申请 → 手机确认。手机界面故意只给状态。
- 不要让 AI 替用户勾选高风险项（悬浮窗、通知读取、电池优化）。请求里可以列，勾选留给用户。
- `adb_enabled` 关掉后 adb 通道自己恢复不了（除非手机上还有桥且已授 `WRITE_SECURE_SETTINGS`）；关闭前先确认这台设备还有别的控制手段。

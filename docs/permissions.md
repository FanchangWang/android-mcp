# 权限清单

本文是**唯一权威的权限表**：16 项能力、谁授、怎么获得、授予后能做什么、验证状态。界面上怎么呈现见 [`bridge.md`](bridge.md)；从 PC 发起申请见本文 §3。

## 1. 单一事实源

APK 里的 `Permissions` 类用 `category / how / granted / risk / scope` 五元组描述每一项，界面、`/v1/permissions`、PC 工具读的都是这一份。

`scope` 决定「谁授」：

- `local`：这台手机上 App 的权限，用户自己能给。
- `pc`：桥替电脑干活才需要的开关，**只能 PC 发申请、手机确认**，界面只报状态不给按钮。

## 2. 十六项

| id | 类别 | 谁授 | 获取方式 | 授予后能做什么 | 验证 |
|---|---|---|---|---|---|
| `accessibility` | 必需 | local | 人工：设置 → 无障碍 | 桥的全部点击、读屏、截图能力 | 真机 ✅ |
| `screenshot` | 可选 | local | 跟随无障碍（API 30+ `canTakeScreenshot`） | 截图，无需 MediaProjection | 真机 ✅ |
| `app_list` | 可选 | local | 安装即得（`QUERY_ALL_PACKAGES`）；小米另有一次系统弹框 | 列应用与启动组件；缺它时只能看到自己 | 真机 ✅ |
| `file_access` | 可选 | local | 人工：所有文件访问 | 读写共享存储（截图、安装包、导出） | 真机 ✅ |
| `usage_stats` | 可选 | local | 人工：使用情况访问 | 应用使用时长与前台历史 | 真机 ✅ |
| `install_packages` | 可选 | local | 人工：安装未知应用 | 无 ADB 也能装 APK（仍需系统确认） | 真机 ✅ |
| `do_not_disturb` | 可选 | local | 人工：勿扰模式访问 | 开关勿扰，屏蔽通知声 | 编译 ✅ |
| `sms` | 可选 | local | 系统运行时弹框（只声明 `READ_SMS`） | 只读短信（正文不写日志） | 真机 ✅ |
| `post_notifications` | 可选 | local | 系统运行时弹框 | 前台服务通知可见 | 真机 ✅ |
| `battery_optimization` | 可选 | local | 系统确认框（小米跳厂商「耗电详情」，选「无限制」） | 后台不被杀 | 真机 ✅ |
| `notification_listener` | 可选 | local | 人工：通知使用权 | 读结构化通知 | 真机 ✅ |
| `overlay` | 可选 | local | 人工：悬浮窗 | App 在后台也能弹审批页 | 真机 ✅ |
| `audio_mute` | 可选 | local | 随安装生效（普通权限） | 只静音媒体流，铃声闹钟不动 | 真机 ✅ |
| `adb_wireless` | 引导 | pc | 审批页自动跳「无线调试」并代拨开关 | 无线 adb 可用 | 真机 ✅ |
| `developer_options` | 引导 | pc | 只把用户送到开发者选项列表 | 用户自己拨总开关 | 真机 ✅ |
| `adb_pairing` | 引导 | pc | 自动代点配对入口并读 6 位码 | PC 执行 `adb pair` | 真机 ✅ |

`guide` 类不阻塞任务，`granted` 每次按系统实时值判定。界面每 2 秒重读，从设置页返回后自动刷新。

### 2.1 两个容易误会的地方

- **`app_list` 只有一次用户操作。** `QUERY_ALL_PACKAGES` 是清单里的包可见性声明，装完即得、不弹框；小米/HyperOS 额外叠了一层 `com.android.permission.GET_INSTALLED_APPS`（属主 `com.lbe.security.miui`），那一次「获取应用列表」弹框就是用户看到的唯一一次，选「始终允许」。不肯给时 `/v1/apps` 只返回调用方自己。
- **`adb_wireless` 是双条件。** 必须 `adb_enabled=1 && adb_wifi_enabled=1` 才算授予；只看后者会在 adbd 已停时误报「已授予」。

## 3. PC 发起申请

```
POST /v1/permission/request
{"client_id":"android-mcp","items":[{"permission":"overlay","reason":"App 在后台时也能弹出审批界面"}]}
→ {"ok":true,"request_id":"pr-…","state":"pending_user"}

POST /v1/permission/status {"request_id":"pr-…"}
→ {"ok":true,"state":"finished","results":[…],"summary":{"granted":1,"denied":0,"pending":0}}
```

MCP 侧封装为 `android_permission_request(permissions=[…], reason=…)` 与 `android_permission_status(request_id)`。

状态值与限流规则见 [`bridge.md` §4.4](bridge.md#44-结果状态)。要点：结果只存内存，重启后旧 `request_id` 变 `not_found`，重发即可。

## 4. 明确没纳入的权限

| 权限 | 为什么不加 |
|---|---|
| `READ_LOGS` | 签名级权限，设置里给不了，只能 `pm grant` |
| `WRITE_SETTINGS` | 已有 `WRITE_SECURE_SETTINGS`，目前只用来代拨 ADB；常亮不写系统设置 |
| MediaProjection | 无障碍 `takeScreenshot` 已够用，每次会话授权太吵 |
| `RECORD_AUDIO` / `CAMERA` / 位置 / 通讯录 / 日历 | 无用例 |
| `BIND_DEVICE_ADMIN` | 无障碍 + 电源键已可锁屏 |
| `CHANGE_WIFI_STATE` | Android 10+ 普通应用已无此能力 |
| `RECEIVE_BOOT_COMPLETED` | 只声明了权限，`BootReceiver` 未写，重启后仍需手动开一次 App |

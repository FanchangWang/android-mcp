# 手机端桥（AndroidMcpBridge）

一个 Kotlin APK：把 AccessibilityService 通过局域网 HTTP 暴露给电脑，另外承担「权限门」与「审批界面」两件事。权限条目本身见 [`permissions.md`](permissions.md)，电脑怎么连上来见 [`pairing.md`](pairing.md)。

## 1. 组成

| 组件 | 职责 |
|---|---|
| `BridgeAccessibilityService` | 节点树序列化、`dispatchGesture`、`ACTION_SET_TEXT`、`GLOBAL_ACTION_*`、`takeScreenshot`（API 30+） |
| `BridgeService` | 前台服务 + 常驻通知，承载 HTTP（默认 8765） |
| `HttpBridge` | 零第三方依赖的 HTTP/1.1 + JSON 实现，Bearer 鉴权 |
| `NotificationRelayService` | 结构化通知 |
| `Discovery` | `NsdManager` 注册 `_android-mcp._tcp` + 每 3 秒 UDP 广播到 45678 |
| `MainActivity` / `ui/*` | 四页主界面（Compose） |
| `PermissionRequestActivity` | 半透明审批窗口 |

Reinstall 之后 `enabled_accessibility_services` 会被清空，HTTP 服务也不会自动复活；`onServiceConnected` 里重启 `BridgeService`，安装脚本负责重写无障碍开关。

## 2. 权限门

桥的所有能力都长在无障碍服务上：没有 `AccessibilityService` 就没有节点树、手势和截图。因此「先有权限、再给功能」是正确性问题，不是 UI 风格问题。

- 无障碍未开启或正在重连时，四页顶部统一出现红色横幅（`GateBanner`），写明「桥不可用」并给「去开启」。内容是可见的，只是不可操作。
- `MainActivity` 每 2 秒重读一次状态，用户从系统设置返回后自动恢复，**不再需要手动「重新检测」**。
- `/v1/health` 直接报 `gate`、`a11y`、`granted` 布尔表，PC 不必猜。

## 3. 四页结构

按**职责**分组，同一批权限只在一个地方出现一次：

| 页 | 内容 |
|---|---|
| 连接 | 桥服务（运行状态、停止/启动、监听地址与端口）、无障碍服务（连接状态与入口）、PC 接入令牌（复制/轮换）、自检 |
| 本机能力 | `scope=local` 的权限，按用途分三组：读屏与操作 / 应用与文件 / 通知与系统 |
| PC 授权 | PC 能拿到的全部能力，两组：只能由 PC 发起（3 项）、PC 也能申请（13 项） |
| 设备 | 行为开关（静音媒体、屏幕常亮、短信读取）+ 只读设备信息（机型、屏幕、屏幕状态） |

两条硬规则：

- **本机能力页**：已授予显示「可用」；未授予按 `how` 给动作——系统弹框类给「申请」，只能进设置页的给「去设置」。
- **PC 授权页**：只报状态（可用 / 不可用 / 未开启），**不给按钮**。发起点在电脑那边，手机只负责确认。

### 3.1 行尾控件规范

右侧的状态与动作共用一套尺寸（定义在 `ui/Components.kt`）：

| 元素 | 规格 |
|---|---|
| 全部行尾控件 | 96 × 48 dp 胶囊、文字居中 `labelLarge`、右边缘对齐 |
| 状态 | 青绿（`tertiaryContainer`）= 可用，灰（`surfaceContainer`）= 不可用；无边框、不可点 |
| 主操作 | 蓝色实心（`FilledTonalButton`）：去开启、启动、申请、运行 |
| 次操作 | 描边（`OutlinedButton`）：去设置、复制、轮换、停止（停止用 `error` 文字） |

这样同一屏里「能点的」和「只是状态的」在颜色与形态上都不重叠，右侧也不会一条长一条短。

## 4. 审批流程

### 4.1 单条与批量

- 单条：直接把一项摊开，给「拒绝 / 同意」，无勾选框。
- 批量：保留勾选，未授予项默认全勾，用户手动取消；全部取消时「同意所选」置灰。同意后按顺序**串行**执行。

审批窗口是独立的半透明 Activity（`Theme.Bridge.Prompt`），不是内嵌在主页，所以 App 在后台时也能浮在屏幕上（前提是有悬浮窗权限，或 ROM 未拦截）。

### 4.2 三段串行

1. 系统弹窗类：`post_notifications` → `battery_optimization`；
2. 手动设置类：`notification_listener` → `overlay`（跳页后暂停队列，用户返回时回检再继续）；
3. 引导类：`adb_wireless` / `developer_options` / `adb_pairing`（跳页即记 `pending_manual`，不阻塞整批）。

### 4.3 从设置页返回的判定

不依赖 `onResume`（用户可能从设置页直接回主界面，审批 Activity 一直 paused），改为：

- 跳转后每 700ms 轮询该项真实授权态，已授予直接记 `granted`；
- 用无障碍前台包名判断「设置页 → 回到本 App 连续 2 tick」或「又切到第三方 2 tick」为「用户已返回」；
- 返回而未授权：引导类记 `pending_manual`，其余记 `denied_user`，随后自动进入下一项；
- 120 tick（约 84 秒）兜底超时；`onDestroy` 给未处理项补 `aborted`，PC 能知道哪项没回答。

### 4.4 结果状态

| 状态 | 含义 |
|---|---|
| `granted` | 已授予 |
| `denied_user` | 用户在手机上拒绝，或从设置页返回但没授权 |
| `denied_system` | 弹框/设置页没给成 |
| `pending_manual` | 已送到设置页，还需用户自己拨（引导类） |
| `manual_gate` | 需要先开无障碍 |
| `failed_launch` | 后台启动被系统拦（给悬浮窗，或让 App 留在前台） |
| `pair_code` | 已读到配对码，附 `pair:{host,port,code}` |
| `aborted` | 审批界面被关闭，该项未处理 |

限流：同一 `client_id` + 同一权限 60 秒 1 次；同一客户端 3 分钟最多 2 批。结果只存内存，重装或服务重启后旧 `request_id` 变 `not_found`（PC 重发即可）。

### 4.5 引导类的自动化程度

| 项 | 自动化 |
|---|---|
| `adb_wireless` | 自动进「无线调试」页并代拨开关（3 秒冷却防二次点击把开关关回去）；`adb_enabled=0` 时不代拨，直接 `pending_manual` |
| `adb_pairing` | 自动进「无线调试」→ 代点「使用配对码配对设备」→ 读 6 位码与端口 → 回传 `pair_code`，PC 执行 `adb pair` |
| `developer_options` | 只送到开发者选项列表，该页没有可代拨的单一开关 |

配对码 5 分钟有效、每次随机，不要缓存复用。行筛选要求「可点击容器 + 子树含目标文字 + 高度 ≥ 120px」，否则会点到大标题。

## 5. 亮屏与唤醒

睡着的手机表面接受点击、实际全吞掉；HyperOS/MIUI 还会在息屏后几十秒内断掉无线调试。所以「先常亮，再开跑」是硬顺序。

桥侧两层，都不写系统设置（不涉及 ADB）：

1. 长持 `SCREEN_BRIGHT_WAKE_LOCK | ACQUIRE_CAUSES_WAKEUP`（`androidmcp:screen`）——这是守屏的主力，进程死则系统自动释放；
2. 1×1 不可触摸的 `TYPE_ACCESSIBILITY_OVERLAY` 窗口带 `FLAG_KEEP_SCREEN_ON`，作为第二道保险。

实测 HyperOS 上第 2 条不生效：那个 1×1 窗口的 `FLAG_KEEP_SCREEN_ON` 不会被 WMS 记成 hold-screen（`dumpsys window` 里 `mHoldScreenWindow=null`），只靠它屏幕仍按 1 分钟熄。所以守屏必须以唤醒锁为主。

常亮的生命周期 = 桥进程的生命周期：手动杀掉 App / 系统回收进程，唤醒锁随之释放、悬浮窗消失，屏幕回到系统的「息屏时间」自动锁屏。**不要**改 `screen_off_timeout` 或 `stay_on_while_plugged_in`——那是替用户改全局设置，现在已去掉，旧版本写过的那两项会在启动时还原一次。

用户主动按电源键熄屏时不自动点亮（尊重手动操作），要亮屏由 MCP 在触屏类工具前先查状态并唤醒（`ANDROID_AUTO_WAKE=0` 可关）。唤醒**不依赖无障碍**：无障碍断开（息屏、被 force-stop）时桥进程用 10 秒唤醒锁点亮屏幕，否则会出现「点不亮又连不上 adb」的死局。安全锁屏不去猜，直接返回 `locked` + `next_action`。

## 6. 装机与重装的后果

- `adb install -r` 会清空 `enabled_accessibility_services`，必须重设：`settings put secure accessibility_enabled 1` + `enabled_accessibility_services com.androidmcp.bridge/com.androidmcp.bridge.BridgeAccessibilityService`，等 5 秒让服务重绑。
- 换签名（历史上用 debug 密钥签的旧包）必须先 `pm uninstall`，会丢 token、16 项授权和 MIUI「启动应用」白名单。
- 同一签名下 debug 与 release 可互相覆盖，数据保留。
- 首次用包名冷启动别的 App，MIUI/HyperOS 会弹一次「启动应用」确认框，选「始终允许」后不再弹；**重装后白名单失效**。

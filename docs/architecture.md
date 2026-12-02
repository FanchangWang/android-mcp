# 架构与设计

本文回答「为什么这样设计」：为什么必须有两条通道、路由怎么挑、profile 是什么、节点模型为什么统一、安全边界在哪。

安装与日常操作见 [`operations.md`](operations.md)；手机端界面与审批流程见 [`bridge.md`](bridge.md)；权限清单见 [`permissions.md`](permissions.md)。

## 1. 职责切分

android-mcp 是**通用的 Android 自动化底座**，不是某个业务（签到、刷任务）的脚本。

| 层 | 归属 | 内容 |
|---|---|---|
| 能力层 | android-mcp | 两条通道、设备发现、UI 树归一化、输入注入、截图、应用生命周期、能力探测 |
| 业务层 | 消费方（如 `android-sign`） | 哪个 App 用哪条通道、步骤编排、账号、成功判定、结果汇报 |

业务语义通过 **profile**（每个包一份 JSON 策略）下发给 MCP，私密信息因此可以全部留在消费方，本仓库保持可公开。

## 2. 为什么必须是两条通道

单通道在真实设备上一定会撞墙：

- **ADB 通道**（`input` / `uiautomator dump` / `screencap`）：通用、快，但要求调试常开。金融、支付、强风控类 App 检测到 `adb_enabled=1` 时直接拒绝启动或拒绝登录。
- **无障碍通道**（`AndroidMcpBridge` 的 AccessibilityService + 局域网 HTTP）：不需要 ADB，但另一批 App（金融、游戏、部分政务）检测到无障碍服务就禁用功能。

两条通道**互为对方的解禁条件**，不是冗余备份。路由按 profile 选通道，并把本次实际用了哪条写回结果。

### 2.1 能力矩阵

| 能力 | ADB | 无障碍桥 | 备注 |
|---|---|---|---|
| 装卸 APK、`force-stop`、`pm grant`、logcat、`shell` | ✅ | ❌ | 需要 shell 权限 |
| 读节点树 | ✅ `uiautomator dump` | ✅ 原生，含 WebView / Compose 语义树 | 桥通常更完整 |
| 截图 | ✅ `screencap` | ✅ API 30+ `takeScreenshot` | `FLAG_SECURE` 页两边都拿不到 |
| 点击 / 滑动 / 长按 | ✅ `input` | ✅ `dispatchGesture`，支持多指与路径 | |
| 中文等非 ASCII 输入 | ⚠️ 需装 IME | ✅ `ACTION_SET_TEXT` | `input text` 只吃 ASCII |
| 原生节点动作（`node_action`） | ❌ | ✅ Accessibility Action | 不注入手势，比坐标稳 |
| 应用清单（含 label / 启动组件） | ⚠️ 仅包名过滤 | ✅ `/v1/apps` | 带文字查询时优先桥 |
| 通知内容 | 纯文本 | 结构化 | |
| 唤醒 / 常亮 | ✅ | ✅ 不依赖 ADB | |
| 免 ADB 运行 | ❌ | ✅ | 桥的核心价值 |

共同天花板：**`FLAG_SECURE` 窗口截不到图**，只能靠节点文本判状态，汇报里必须标「截图不可用」，不能假装成功。

### 2.2 选路矩阵

| 场景 | ADB | 无障碍 | 结论 |
|---|---|---|---|
| 普通 App（多数签到类） | 任意 | 开 | 优先 a11y；失败降级 ADB |
| App 禁 ADB | 必须关 | 开 | 只能 a11y，前置操作在「ADB 窗口期」做完 |
| App 禁无障碍 | 开 | 必须关 | 只能 ADB |
| 两者都禁 | — | — | 标 `manual`，交人工 |
| `FLAG_SECURE` 页面 | 任意 | 任意 | 可操作、不可截图 |

`hybrid` 的含义是**分阶段**：ADB 做前置（装包、授权、关调试），执行期走 a11y。

## 3. 路由与 profile

`android_device_use` 不指定 `channel` 时：

1. 有 profile 且 `channel` 不是 `auto` → 按 profile；
2. 该操作只有一条通道能做 → 直接选，另一条缺失时报 `adb_required` / `a11y_required`；
3. 两条都能做 → 优先 ADB（延迟低），不可用再降级 a11y。

例外：`android_app_list` 带文字 `query` 时走 a11y——ADB 只能按包名匹配。

profile 存在 `~/.android-mcp/profiles/<package>.json`（`ANDROID_MCP_PROFILE_DIR` 可改），由消费方通过 `android_profile_set` 注入：

```json
{
  "package": "com.example.app",
  "channel": "a11y",
  "adb_policy": "forbidden",
  "a11y_policy": "allowed",
  "secure_window": true,
  "input": "a11y_settext"
}
```

| 字段 | 取值 | 作用 |
|---|---|---|
| `channel` | `adb` \| `a11y` \| `hybrid` \| `manual` | 期望通道 |
| `adb_policy` / `a11y_policy` | `allowed` \| `forbidden` \| `unknown` | `forbidden` 且状态冲突时**拒绝执行**并说明前置条件 |
| `secure_window` | bool | 已知不可截图，跳过截图步骤 |
| `input` | `adb_text` \| `a11y_settext` \| `ime` | 中文输入手段 |

`forbidden` 命中即 `adb_forbidden_by_profile` / `a11y_forbidden_by_profile`，这是**状态冲突**而非临时错误：要改 profile，或把设备改成 profile 期望的样子。`unknown` 允许试探，跑完建议 `android_profile_probe` 落结论。

`android_profile_probe` 会实测两条通道并给建议值，但**推断不出「App 是否检测并拒绝」**——那一条需要人观察一次再手填。

## 4. 统一节点模型

`uiautomator` 的 XML 与桥的 JSON 字段不同，必须在服务端归一化，消费方配方才能通用：

```json
{"ref":"n7","text":"签到","desc":"","id":"com.example.app:id/btn",
 "cls":"android.widget.Button","bounds":[120,880,960,960],
 "clickable":true,"enabled":true,"checked":false,"editable":false,
 "children":[],"source":"a11y"}
```

三条约定：

- `ref` 只在**同一次 dump 内**有效。点击携带 `dump_id`，界面变了就返回 `stale_dump`，而不是按旧坐标点错。
- 附带 `flat_text`（可见文本按 y 排序），用于低成本判断「当前在哪个页面」。
- 返回 `empty_tree` / `truncated` / `tree_ok` 三个可信度标记，调用方据此决定是否改用截图 + OCR。

三个真机踩过的坑，已固化为实现：

1. **敏感窗口**：Android 14+ 只对声明 `isAccessibilityTool="true"` 的服务开放设置、银行类窗口的节点树，否则 `getRoot()` 返回 null、dump 只剩状态栏。
2. **窗口选根**：优先取面积最大的 `TYPE_APPLICATION` 窗口，再退到最大窗口，最后才用 `getRootInActiveWindow()`（它可能返回状态栏）。
3. **零宽标签**：Compose 的标题节点会出现 `[160,85,160,139]` 这类零宽 bounds，直接点会落到左上角。实现上取「包含该标签锚点的最小可点击祖先」。

## 5. 安全设计

- 首次启动生成 32 字节令牌，**只显示在手机屏幕上**，不进 mDNS/UDP 广播。
- 每个请求要求 `Authorization: Bearer <token>`；服务只绑定局域网地址、拒绝非局域网来源；界面可一键轮换。
- 发现顺序：mDNS（`_android-mcp._tcp`）→ UDP 45678 广播 → `adb forward` → 手工 `ANDROID_BRIDGE_HOST`。模拟器 NAT 与跨 VLAN 常看不到 mDNS，此时用 `adb forward tcp:18765 tcp:8765` + `ANDROID_BRIDGE_HOST=127.0.0.1`。
- `isAccessibilityTool="true"` 是**诚实声明**：本工具就是用户自装的自动化工具，也正因此不面向 Play 分发。

**明确不做**：不隐藏无障碍/调试状态，不做反检测，不规避应用的安全检查。App 拒绝就换合法通道，两条都拒绝就标 `manual`。

## 6. 已知限制

| 限制 | 影响 |
|---|---|
| `FLAG_SECURE` 页面不可截图 | 只能读节点文本判定 |
| PIN / 图案锁屏需人工解锁一次 | 默认常亮就是为了避免跑批期间出现 |
| 重新**打开** `adb_enabled` 需 `WRITE_SECURE_SETTINGS` | 部分 ROM 拒绝，需手拨 |
| 装/卸/强停/授权/logcat 只有 ADB 能做 | 桥侧 `appstop` 只是「尽力清理后台」 |
| `adb input text` 只支持 ASCII | 中文走桥的 `ACTION_SET_TEXT` |
| Lynx / Canvas 自绘页（如汽水音乐）树里无 text 节点 | 只能截图 + OCR / 模板图 + 坐标 |

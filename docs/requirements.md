# android-mcp 需求与架构分析

> 状态：设计稿（待评审）｜公开仓库，文档与代码不得包含任何个人信息、设备序列号、账号、Token。

## 1. 项目定位与边界

android-mcp 是**通用**的 Android 自动化底座：一个 Python MCP Server + 一个局域网无障碍 APK，任何 MCP 客户端（Claude Desktop、豆包、自研 Agent）都能直接调用，完成"看界面 → 点/滑/输入 → 截图取证"的闭环。

它不是针对某个业务（签到、刷任务）写的脚本，业务语义放在消费方（`android-sign`）里，通过"应用标记（profile）"把策略传给 MCP。

职责切分：

| 层 | 归属 | 内容 |
|---|---|---|
| 传输/能力层 | android-mcp | ADB 通道、无障碍桥通道、设备发现、UI 树归一化、输入注入、截图、App 生命周期、能力探测 |
| 策略/业务层 | android-sign | 哪个 App 用哪条通道、签到步骤、账号、成功判定、结果汇报 |

这样 MCP 可以公开、可复用；私密信息全部留在 sign 侧。

## 2. 为什么必须双通道

单通道在真实场景里一定会撞墙，这是本项目最核心的设计前提：

- **ADB 通道**（`adb shell input` / `uiautomator dump` / `screencap`）：不依赖任何 App，最通用，但要求 USB 调试或无线调试常开。相当一部分金融、支付、企业办公、风控严格的 App 检测到 `adb_enabled=1` 或开发者选项开启时直接拒绝启动/拒绝登录。
- **无障碍通道**（自建 APK 的 AccessibilityService）：不需要 ADB，可通过局域网操控；但另一批 App（同样集中在金融/游戏/部分政务）会检测无障碍服务列表，检测到就禁用功能或退出。Android 13+ 对侧载 App 还有"受限设置"拦截，需手动放行一次。

结论：**两条通道不是冗余备份，而是互为对方的解禁条件**。MCP 必须能按"应用标记"自动选路、必要时引导切换设备状态，并把实际用了哪条通道记录下来回传给调用方。

### 2.1 能力矩阵（决定选路的物理依据）

| 能力 | ADB | 无障碍 APK | 说明 |
|---|---|---|---|
| 安装/卸载/更新 APK | ✅ | ❌ | 无障碍无法调 PackageInstaller 静默装 |
| 强制停止 / 清数据 | ✅ | ❌ | 需 shell 权限 |
| 授予运行时权限 | ✅ | ❌ | `pm grant` |
| 读取界面节点树 | ✅ `uiautomator dump` | ✅ 原生、更细（含 WebView 内嵌节点、Compose 语义树） | a11y 通常更完整 |
| 截图 | ✅ `exec-out screencap -p` | ✅ API 30+ `takeScreenshot`（服务需 `canTakeScreenshot`） | **FLAG_SECURE 窗口两者都黑屏** |
| 点击/滑动/长按 | ✅ `input tap/swipe` | ✅ `dispatchGesture` | a11y 支持多指、路径手势 |
| 中文/Unicode 输入 | ⚠️ 需装 ADBKeyboard 等 IME | ✅ `ACTION_SET_TEXT` / 输入法 | 纯 `input text` 只支持 ASCII |
| 读取前台应用 | ✅ `dumpsys` | ✅ 窗口事件 | |
| 读取通知内容 | ⚠️ `dumpsys notification` 纯文本 | ✅ NotificationListener 结构化 | |
| 按键（返回/Home/最近/电源） | ✅ `input keyevent` | ✅ `performGlobalAction`（电源键除外） | |
| 文件传输 / logcat | ✅ | ❌ | |
| 屏幕常亮 / 唤醒 / 解锁 | ✅ | ✅（WakeLock、`GLOBAL_ACTION_*`） | 解锁密码仍需人 |
| 免 ADB 运行 | ❌ | ✅ | 核心价值 |

两条通道共同的天花板：**FLAG_SECURE 窗口截不到图**（银行/密码管理器/部分支付页），此时只能靠节点树读状态，汇报里必须标记"截图不可用"，不能假装成功。

### 2.2 选路矩阵

| 场景 | ADB 状态 | 无障碍状态 | 结论 |
|---|---|---|---|
| 普通 App（大部分签到类） | 任意 | 开 | 优先 a11y（快、节点全、中文输入好）；失败回退 ADB |
| App 禁 ADB（金融/支付/强风控） | **必须关** | 开 | 只能 a11y。安装、授权、改配置都在"ADB 窗口期"提前做完 |
| App 禁无障碍（部分金融/游戏/政务） | 开 | **必须关/不启用** | 只能 ADB。跑完再按需恢复 |
| 两者都禁 | — | — | 不支持自动化，标记 `manual`，由 sign 侧汇报"需人工" |
| FLAG_SECURE 页面 | 任意 | 任意 | 可操作、不可截图；用节点文本判定结果 |

`hybrid` 的含义：**分阶段**用两条通道 —— 用 ADB 做前置（装包、授权、关 ADB），用 a11y 做执行。标记为 `hybrid` 的 App 指的是"执行期走 a11y，前置期允许 ADB"。

## 3. 应用标记（Profile）——两个项目共用的契约

MCP 侧维护一份本地 profile 库（`~/.android-mcp/profiles/<package>.json`，不进仓库），sign 侧在 `apps/<slug>/task.yaml` 里写权威标记，运行时通过 `android_profile_set` 注入。示例（全部为占位值）：

```json
{
  "package": "com.example.app",
  "title": "示例应用",
  "channel": "a11y",
  "adb_policy": "forbidden",
  "a11y_policy": "allowed",
  "secure_window": true,
  "input": "a11y_settext",
  "notes": "启动时校验调试状态，未关闭时直接退出",
  "probe": { "verified_at": "2026-11-27", "verified_by": "agent", "evidence": "artifacts/probe/app-001.png" }
}
```

字段语义（固定枚举，避免各写各的）：

| 字段 | 取值 | 作用 |
|---|---|---|
| `channel` | `adb` \| `a11y` \| `hybrid` \| `manual` | 期望通道；`manual` 表示不自动跑 |
| `adb_policy` | `allowed` \| `forbidden` \| `unknown` | `forbidden` 时若检测到 adb 开启，MCP **拒绝执行并返回前置条件**，不做检测规避 |
| `a11y_policy` | 同上 | `forbidden` 时若桥在线，提示先停用无障碍 |
| `secure_window` | bool | 已知不可截图，跳过截图步骤，节省时间也避免误判"黑图=失败" |
| `input` | `adb_text` \| `a11y_settext` \| `ime` | 中文输入手段 |
| `probe` | 对象 | 上次探测结论与证据，供后续复用 |

`unknown` 的 App 首次运行走 `android_profile_probe`：依次试探 ① adb 是否在 → ② a11y 树是否有内容 → ③ 截图是否全黑 → ④ 输入是否可用，产出建议标记并写回 profile，同时在结果里标注"标记为推测值"。

## 4. APK 设计（无障碍桥）

命名建议 `AndroidMcpBridge`（公开、中性）。minSdk 26（`dispatchGesture` 要求 24，取 26 省心），targetSdk 35/36。

模块：

1. **BridgeAccessibilityService**
   - `canRetrieveWindowContent` / `canPerformGestures` / `canTakeScreenshot` / `flagRetrieveInteractiveWindows` / `flagReportViewIds`
   - 能力：节点树序列化、`dispatchGesture`（点击/长按/滑动/多段路径）、`ACTION_SET_TEXT`、`GLOBAL_ACTION_BACK/HOME/RECENTS/NOTIFICATIONS`、窗口变化事件、`takeScreenshot`（API 30+，失败时回退 MediaProjection，需一次性用户授权）
2. **NotificationRelayService**（`NotificationListenerService`）：结构化通知，供"签到成功"类消息取证
3. **BridgeServer**：前台服务 + 常驻通知，HTTP/1.1 + JSON（NanoHTTPD 或 Ktor CIO，二选一，倾向 NanoHTTPD 减依赖），端口默认 8765
4. **Discovery**：`NsdManager` 注册 `_android-mcp._tcp.`，TXT 记录 `v=1,id=<随机短ID>,alias=<别名>,a11y=1,take_ss=1`；同时每 3s 发 UDP 广播到 45678 端口（应对路由器 AP 隔离/mDNS 被拦）
5. **SettingsBridge**（可选能力）：用 `WRITE_SECURE_SETTINGS`（通过 `pm grant` 一次性授予）尝试写 `adb_enabled` / `development_settings_enabled`，让桥自己完成"ADB 开/关"的窗口切换。**此项需在真机实测，部分 ROM 会拒绝；不成立时降级为"提示人工切换"**
6. **UI 页**：连接状态、IP:端口、Token（可长按复制）、二维码（`amcp://ip:port#token`）、自检按钮（树/手势/截图/通知四项打分）、日志

协议（Python ↔ APK）：

| 方法 | 路径 | 用途 |
|---|---|---|
| GET | `/v1/health` | 设备信息、能力位、无障碍是否在线 |
| GET | `/v1/ui` | 归一化节点树 |
| GET | `/v1/screenshot.png?max=1080` | PNG，带 `secure=true` 标记 |
| POST | `/v1/gesture` | `{strokes:[{points:[...],duration}]}` |
| POST | `/v1/tap` `/v1/text` `/v1/key` | 语义化输入 |
| POST | `/v1/launch` | 包名/组件/action/data；只给包名时自动解析候选组件 |
| GET | `/v1/apps?q=&all=1&include_system=1` | 应用清单：label + 启动组件（`all=1` 列全部已安装包） |
| POST | `/v1/appstop` | 杀后台进程（`KILL_BACKGROUND_PROCESSES`，不依赖 ADB） |
| GET | `/v1/notifications?since=` | 通知增量 |
| GET | `/v1/events` | SSE：前台应用、通知、无障碍断开 |
| POST | `/v1/settings/adb` | 可选，切换调试开关 |
| GET | `/v1/permissions` | 权限清单与门状态（见 §10）；每项含 `scope`（`local` / `pc`） |
| POST | `/v1/permission/request` | PC 批量申请权限，返回 `request_id` |
| POST | `/v1/permission/status` | 轮询审批结果 |
| POST | `/v1/audio` | 媒体流静音/恢复 |

安全：首次启动生成 32 字节随机 Token，**只显示在手机屏幕上**（二维码/文本），mDNS 广播里绝不带 Token；请求走 `Authorization: Bearer`；服务仅监听局域网网卡、拒绝公网来源；提供"一键轮换 Token"。

## 5. Python MCP 设计

技术栈：`uv` + `mcp[cli]`（FastMCP）+ `httpx` + `zeroconf` + `pydantic` + `Pillow`。

目录：

```
android-mcp/
├─ src/android_mcp/
│  ├─ server.py          # FastMCP 入口，注册工具与资源
│  ├─ channels/adb.py    # AdbChannel：exec-out / input / am / pm / dumpsys 封装
│  ├─ channels/a11y.py   # BridgeChannel：HTTP 客户端 + 事件流
│  ├─ router.py          # 选路与降级：按 profile + 设备状态决定通道
│  ├─ discovery.py       # mDNS 浏览 + UDP 监听 + adb forward 兜底
│  ├─ uimodel.py         # 统一节点模型（归一化 XML 与 a11y JSON）
│  ├─ profiles.py        # profile 读写、probe
│  └─ artifacts.py       # 截图/日志落盘，返回绝对路径
├─ android/              # Gradle 工程（APK）
├─ docs/
├─ scripts/              # build_apk.ps1 / install.ps1 / pair.ps1
└─ pyproject.toml
```

### 5.1 统一节点模型（关键设计）

`uiautomator dump` 的 XML 和 a11y 的 JSON 字段不同，必须归一化，否则上层配方无法通用：

```json
{"ref":"n7","text":"签到","desc":"","id":"com.example.app:id/btn",
 "cls":"android.widget.Button","bounds":[120,880,960,960],
 "clickable":true,"enabled":true,"checked":false,"editable":false,
 "children":[],"source":"a11y"}
```

- `ref` 只在**同一次 dump** 内有效；点击时携带 `dump_id`，若界面已变化则拒绝执行并让调用方重新 dump（避免坐标漂移点错）。
- 附带 `flat_text`（可见文本按 y 排序的纯文本列表），供低成本判断"当前在哪个页面"。

### 5.2 工具清单

设备与通道（6）

- `android_device_list` — adb 设备 + 已发现的桥 + 一键能力快照（系统版本、分辨率、是否锁屏、adb 是否开、桥是否在线）
- `android_device_use` — 指定当前设备（序列号或桥 ID），支持多机
- `android_bridge_discover` / `android_bridge_pair` — mDNS/UDP/手动 IP 三种发现方式 + Token 校验
- `android_channel_state` — 逐项状态：adb / a11y / 屏幕 / 锁屏 / 前台应用 / 可用截图方式
- `android_set_adb_enabled` — 走桥写 secure settings，危险操作需显式确认

界面与视觉（5）

- `android_screenshot`（全屏/区域/单节点，返回 ImageContent + 落盘路径；`secure=true` 时明确告知不可用）
- `android_ui_dump`（节点树 / flat_text / 仅可见）
- `android_find_nodes`（text/desc/id/class/regex，返回 ref 列表）
- `android_wait_for`（文本出现/消失、前台应用变化、节点可点击，超时返回最后状态）
- `android_screen_info`（尺寸/密度/旋转/状态栏高度）

输入（6）

- `android_tap`（坐标 / ref / 文本三选一）
- `android_long_press`
- `android_swipe`（起止点 + 时长，或自定义路径点）
- `android_gesture`（多笔画，a11y 专属，ADB 侧自动降级为连续 swipe 并标注降级）
- `android_input_text`（自动选 a11y setText / IME / adb text）
- `android_key`（back/home/recents/enter/keycode）

应用与系统（6）

- `android_app_list` / `android_app_info`（版本、是否 debug、权限、安装来源）
- `android_app_launch` / `android_app_stop`：`app_launch` 支持 `activity` / `action` / `data`，可发深链（a11y 与 adb 通道都支持）
- `android_app_install` / `android_app_uninstall`（ADB 专属）
- `android_permission_grant`（ADB 专属）

辅助（4）

- `android_wake` / `android_keep_awake` / `android_unlock`（仅 dismiss keyguard）
- `android_notifications` / `android_logcat`
- `android_batch`（一次下发多步，减少 LLM 往返与状态漂移）
- `android_shell`（默认关闭，需 `ANDROID_MCP_ALLOW_SHELL=1`，且只放行白名单前缀）

策略（3）

- `android_profile_get` / `android_profile_set`
- `android_profile_probe`（自动探测并给出建议标记）
- `android_preflight`（按 profile 检查前置条件，返回可执行动作清单，例如"需先关闭 USB 调试"）

资源：`android://devices`、`android://device/{id}/screen.png`、`android://device/{id}/ui`。

返回值统一信封，便于上层机器判定：

```json
{"ok":true,"channel":"a11y","dump_id":"d-7f31","artifact":"C:/.../shot-01.png",
 "screen":{"app":"com.example.app","text_hint":"签到页"},"warnings":["secure_window:截图不可用"]}
```

失败时 `ok:false` 且 `reason` 取固定枚举：`adb_required` / `a11y_required` / `adb_forbidden_by_profile` / `a11y_forbidden_by_profile` / `secure_window` / `stale_dump` / `not_found` / `timeout` / `unauthorized`，调用方据此决定重试还是换路。

### 5.3 选路与降级逻辑

```
读 profile（未命中则 probe）
  → 检查设备状态（adb 可用? 桥在线? adb_enabled? 无障碍已启用?）
  → 若 profile.adb_policy=forbidden 且 adb 开启：直接返回 adb_forbidden_by_profile（附"关闭 ADB"的下一步）
  → 若 profile.a11y_policy=forbidden 且桥在线：返回 a11y_forbidden_by_profile
  → 按 channel 执行；单步失败按能力矩阵降级一次（截图黑→换另一通道；文本失败→换输入手段）
  → 记录 channel_used，回写 profile.probe.last_channel，供 sign 侧统计"哪条真的能用"
```

**明确不做**：不检测无障碍/调试状态的"隐藏"，不做反检测。App 拒绝就换合法通道，两条都拒绝就标 `manual`。这是公开项目的底线，也避免把工具做成风控绕过器。

## 6. 里程碑

| 阶段 | 内容 | 验收 |
|---|---|---|
| M1 | ADB 通道全量（树/截图/输入/App/系统）+ MCP 骨架 + 文档 | 真机点开任意 App 完成"打开→找按钮→点击→截图" |
| M2 | APK 骨架：无障碍服务 + HTTP 服务 + mDNS + Token | Python 自动发现并拉到 UI 树与截图，全程不插线 |
| M3 | 选路/降级/profile/probe/preflight | 两个典型 App（一个禁 ADB、一个禁无障碍）各自跑通 |
| M4 | 可选调试开关、通知、事件流、批处理、CI 打 Release APK | 一条命令装包并自检通过 |

## 7. 待实测与风险

1. `WRITE_SECURE_SETTINGS` 授权后能否真正写 `adb_enabled`（不同 ROM 差异大）；不成立则退化为人工切换，MCP 只做前置检查与提示。
2. 关闭 ADB 后如何恢复：只能靠桥（若可用）或人工；这决定"窗口期"编排方式，必须写进 sign 的运行顺序里。
3. FLAG_SECURE 下的判定手段：只能靠节点文本，需在配方里显式声明 `verify: text_only`。
4. Android 13+ 侧载 App 的无障碍"受限设置"需一次手动放行，装机脚本里要给提示。
5. mDNS 在双频/AP 隔离网络下常失效，UDP 广播与 `adb forward` 兜底必须一并实现。
6. 截图性能：`exec-out screencap` 约 0.5–1.5s，a11y `takeScreenshot` 约 200–400ms；批量步骤里要用 `android_batch` 控制往返。

## 8. M1/M2 实测记录（模拟器 Android 15 / API 35，非 root）

已完成端到端验证的部分：

| 项 | 结果 | 备注 |
|---|---|---|
| ADB dump / tap / 截图 | 通过 | `uiautomator dump` 改为先落盘再 `cat`，避免 `/dev/tty` 末尾状态行污染 XML |
| 无障碍 dump / tap / 截图 | 通过 | 设置页 136 节点，`tap(text="Network & internet")` 跳转成功并用截图核对 |
| 中文输入 | 通过 | `input_text("电池")` 走 a11y `ACTION_SET_TEXT`，搜索框正确显示 |
| profile 切通道 | 通过 | 同页强制 `channel=adb` 后 dump/tap/截图全部走 ADB；改回 `auto` 即回到 a11y |
| 陈旧 dump 守卫 | 通过 | 节点选择与坐标点击都校验 `dump_id`，屏幕变化返回 `stale_dump` |
| 批量 | 通过 | `android_batch` 两步均 ok |
| MCP 工具层 | 通过 | 36 个工具注册，`android://devices` 可读 |

四个必须记住的实现细节：

1. **敏感窗口**：Android 14+ 对标记为 accessibility-data-sensitive 的窗口（设置、银行类）只向 `isAccessibilityTool=true` 的服务开放节点树。未声明时 `getWindows()` 能看到全屏应用窗口，但 `getRoot()` 返回 null，dump 只剩 48px 状态栏。已在 `accessibility_service_config.xml` 声明该属性。这是公开、诚实的声明，不是绕过。
2. **窗口选根**：`getRootInActiveWindow()` 可能返回状态栏；改为优先取面积最大的 `TYPE_APPLICATION` 窗口，再退到最大窗口，最后才用活动窗口。
3. **零宽标签**：Compose/Material 的标题节点会出现 `[160,85,160,139]` 这类零宽 bounds，直接点会落在屏幕左上角。已实现"最小可点击祖先"解析：取包含标签锚点的最小 clickable 容器。
4. **重装副作用**：`install -r` 会清空 `enabled_accessibility_services`；桥的 HTTP 前台服务也不会自动复活。已在 `onServiceConnected` 里重启 `BridgeService`，安装脚本负责重写无障碍开关。

仍未实测：`set_adb_enabled`（会自断连接）、mDNS/UDP 发现（模拟器 NAT 下不可见）、FLAG_SECURE 截图失败路径、真实第三方 App 的 hybrid/manual 标记。

## 9. 真机实测记录（Redmi K50 / 22041211AC，Android 14 / HyperOS 2.0，非 root）

| 项 | 结果 | 备注 |
|---|---|---|
| 装包 | 通过 | MIUI 首次 `adb install` 会弹「USB安装提示」，需点「继续安装」；同一签名后续安装直接放行 |
| 无障碍 dump | 通过 | 设置首页 139 节点，中文文本完整；`isAccessibilityTool` 在 HyperOS 上同样必需 |
| ADB dump | 通过 | 设置首页 106 节点 — HyperOS 没有把「设置」对 uiautomator 标为敏感窗口；AOSP 模拟器上同样的页面只剩状态栏。**通道能力必须以 probe 实测为准，不能按 ROM 猜** |
| 点击/等待/截图 | 通过 | `tap(text="WLAN")` 进入 WLAN 页，`wait_for(WLAN)` 命中，a11y 截图 1080×2400 非黑屏 |
| 中文输入 | 通过 | `input_text("电池")` 经 `ACTION_SET_TEXT` 生效，搜索页出现「电池」 |
| 滚动 | 通过 | `scroll("up")` 走 a11y 手势，页面滚动 |
| ADB 截图 | 通过 | 桌面 `screencap` 486 KB，正常 |
| 息屏后自动化 | 失败（预期） | 屏幕睡眠会同时掉无线 ADB 和局域网 HTTP；必须靠常亮预防，而不是事后唤醒 |
| 安全锁屏 | 明确报错 | 有 PIN 时 `wm dismiss-keyguard` 无效，工具返回 `locked` + `next_action`，不产生假成功 |

**常亮实现（不依赖 ADB）**：APK 默认 `keepAwake=on`，三层机制叠加 —

1. `SCREEN_BRIGHT_WAKE_LOCK | ACQUIRE_CAUSES_WAKEUP` 只做短时唤醒（10s）。HyperOS 会在锁屏/后台时把这种长持锁判为 DISABLED 并释放，不能指望它长期守屏。
2. 无障碍 `TYPE_ACCESSIBILITY_OVERLAY` 的 1×1 透明窗口带 `FLAG_KEEP_SCREEN_ON`。这是 HyperOS 认的窗口级规则，实测在解锁态下把 `screen_off_timeout` 压到 15s 仍持续亮屏。
3. 有 `WRITE_SECURE_SETTINGS` 时把 `screen_off_timeout` 提到 30 分钟、`stay_on_while_plugged_in` 设为 AC/USB/无线充电；关闭开关时恢复保存的原值（实测 60000 → 1800000 → 60000，`stay_on` 0 → 7 → 0）。

**无线调试的坑**：HyperOS 息屏后几十秒内 mDNS 服务消失、`adb devices` 掉线；亮屏后 mDNS 会自动重连（实测无需重新配对）。所以「先常亮、再开跑」是硬顺序，sign 运行器在 preflight 后显式 `wake()` 就是为此。

**未做**：真正 `adb_enabled=0` 的纯局域网长跑（怕断连后无法恢复）；`FLAG_SECURE` 样本；第三方 App 的 hybrid/manual 实测。

## 10. 权限体系（v1.1）

### 10.1 为什么 APK 必须自己设权限门

桥的全部能力都长在无障碍服务上：没有 `AccessibilityService` 就没有节点树、没有 `dispatchGesture`、没有 `takeScreenshot`。因此"先有权限、再给功能"不是 UI 风格问题，而是正确性问题。实现方式：

- `MainActivity` 启动即判门：`gate=locked` 时隐藏全部功能面板（token、自检、常亮、静音），只留一段说明 + 「去开启无障碍」「重新检测」两个按钮，并每 2 秒重判一次（用户从设置页返回会自动解锁）。**v1.3 起改为四页结构 + 全局横幅，见 §10.6**。
- `/v1/health` 增加 `gate`、`muted` 与 `granted` 布尔表，PC 不必猜。
- 权限清单集中在一个类里（`Permissions`），`category/how/granted/risk/scope` 五元组是唯一事实源；UI、HTTP、PC 工具都读同一份。`scope` 把权限分成 `local`（手机用户自己给）与 `pc`（只能 PC 申请、手机确认）两组，手机界面据此分区，`pc` 组不给主动开启入口。

### 10.2 三类权限

| 权限 | 类别 | 获取方式 | 说明 |
|---|---|---|---|
| `accessibility` | 必要 | 完全手动 | Android 不允许程序化开启，也不允许 `requestPermissions` 弹窗；只能跳 `ACTION_ACCESSIBILITY_SETTINGS` 后回检 |
| `foreground_service` / `network` / `wake_lock` | 必要 | 安装即得 | Manifest 声明，无运行时询问 |
| `screenshot` | 可选 | 随无障碍获得 | `takeScreenshot`（API 30+，需 `CAPABILITY_CAN_TAKE_SCREENSHOT`），**不依赖 MediaProjection**，因此不存在"每次会话都要同意"的问题 |
| `post_notifications` | 可选 | 系统弹窗 | Android 13+ 运行时权限 |
| `battery_optimization` | 可选 | 系统确认框 | `ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS` |
| `notification_listener` | 可选 | 手动跳设置页 | 通知监听服务只能由用户在设置里勾选 |
| `overlay` | 可选 | 手动跳设置页 | 同时是"App 在后台时仍能弹出审批框"的前提（BAL 例外） |
| `audio_mute` | 可选 | 安装即得 | `MODIFY_AUDIO_SETTINGS` 普通权限 |
| `app_list` | 可选 | 安装即得 | `QUERY_ALL_PACKAGES`（Android 11+ 包可见性）+ `<queries>`；列出桌面应用、label、启动组件 |
| `file_access` | 可选 | 手动跳设置页 | `MANAGE_EXTERNAL_STORAGE`（Android 11+「所有文件访问」），旧系统用 `READ_EXTERNAL_STORAGE`；读写共享存储 |
| `usage_stats` | 可选 | 手动跳设置页 | `PACKAGE_USAGE_STATS` 走 AppOps，`ACTION_USAGE_ACCESS_SETTINGS` |
| `install_packages` | 可选 | 手动跳设置页 | `REQUEST_INSTALL_PACKAGES` + `ACTION_MANAGE_UNKNOWN_APP_SOURCES`；无 ADB 也能装 APK，仍需系统确认框 |
| `do_not_disturb` | 可选 | 手动跳设置页 | `ACCESS_NOTIFICATION_POLICY` + `ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS` |
| `sms` | 可选 | 运行时弹框 | `READ_SMS`，用于登录验证码 |
| `adb_wireless` / `developer_options` | 引导 | 手动跳开发者选项页 | 打开调试开关需要 `WRITE_SECURE_SETTINGS`，非 root 普通 App 做不到；桥只回读 `adb_wifi_enabled` / `development_settings_enabled` |
| `adb_pairing` | 引导 | 暂不支持 | 代读系统配对码依赖中文文案节点，未实测，先标 unsupported |

### 10.3 PC 主动申请：一次弹窗、串行执行

PC 侧 `android_permission_request(permissions=[…], reason=…)` → APK `POST /v1/permission/request` → `PermissionRequestActivity` 一屏勾选（权限名 + PC 给的理由 + 风险提示 + 当前状态），底部「同意所选 / 全部拒绝」。用户确认后按三段串行：

1. 系统弹窗类：`post_notifications` → `battery_optimization`；
2. 手动设置类：`notification_listener` → `overlay`（跳页后暂停队列，用户返回时回检再继续）；
3. 引导类：`adb_wireless` / `developer_options`（跳页即记 `pending_manual`，不阻塞整批）。

返回状态四值 `granted` / `denied_user` / `denied_system` / `pending_manual`，另加 `manual_gate`（需先开无障碍）、`failed_launch`（Android 10+ 后台启动被拦，需悬浮窗或 App 在前台）、`unsupported`、`aborted`。汇总 `summary{granted,denied,pending}`。

限流：同一 `client_id` + 同一权限 60 秒 1 次；同一 `client_id` 3 分钟最多 2 批；结果表保留最近 20 条供轮询。

已知限制：审批 Activity 由前台服务发起，Android 10+ 的后台启动限制会拦截；放任方式是授予 `overlay` 或用常驻通知点入。这一点写进返回值的 `failed_launch` 提示，不做绕过。

### 10.4 静音

`POST /v1/audio {"mute":true|false}` 只改 `STREAM_MUSIC`，不动铃声/闹钟/通话；静音前记住原音量，恢复时回填（`Prefs` 里的 `savedMusicVolume`）。`/v1/health` 报 `muted`。

### 10.5 本轮未验证

- 新 APK 未安装到真机（当轮无 adb），全部端点只在编译期验证；
- `failed_launch` 的实际触发条件、`notification_listener` 返回回检、`adb_wireless` 回读在 HyperOS 上的表现均待真机实测；
- 免 token 局域网开关（原 2.1）未实现，仍以 Bearer token + 同网段校验为唯一入口。

### 10.6 手机界面结构（v1.3 重构）

v1.1/v1.2 的主界面在「概览」列了一遍能力状态（读界面、截屏、通知使用权、写入安全设置、短信读取），又在「能力」页用「本机权限 / PC 可用能力」两张卡把同一批东西再列一次；检测入口还散在概览、权限卡、设置页三处。v1.3 按职责重新分组：

- **连接**：桥服务（运行状态 + 停止 / 启动 + 监听地址端口）、无障碍服务（连接状态 + 「去开启」）、PC 接入令牌（复制 / 轮换）、自检（运行 + 报告）。
- **本机能力**：属于这个 App 的权限（`scope=local`），按用途分三组——读屏与操作 / 应用与文件 / 通知与系统。每行说明只用 `Permissions.risk()` 的能力语义（开了这个 PC 能做什么），不重复获取方式；已授显示「可用」，未授按 `how` 给「申请」或「去设置」。短信是特例：未授「申请」，已授但设备侧开关关着「未开启」，两者都满足才「可用」。
- **PC 授权**：PC 能拿到的全部能力，分两组——「只能由 PC 发起」三项（`scope=pc`：`adb_wireless` / `developer_options` / `adb_pairing`）与「PC 也能申请」的本机能力；右侧一律只报「可用 / 不可用」（短信双条件不满足时是「未开启」），不给按钮，发起点在电脑那边。说明文字复用 `Permissions.risk()`。
- **设备**：行为开关（静音媒体 / 屏幕常亮 / 短信读取）与只读设备信息（机型、屏幕、屏幕状态）。
- 无障碍未开或重连中时，所有页顶部统一出现横幅（`GateBanner`，带「去开启」），替代原来的「隐藏整个功能面板 + 重新检测按钮」；2 秒轮询已能自动恢复，因此删掉了手动检测入口。

## 11. 权限体系真机实测（Redmi K50 / Android 14 / HyperOS，2026-11-28）

装的是 `app-debug.apk`（versionCode 2 / versionName 1.1），全程**没有**用 `pm grant` 给任何权限，所有授权都走界面点击。

| 项 | 结果 | 证据 |
|---|---|---|
| 权限门（无无障碍） | 通过 | 主界面只剩红标题 + 说明 + 「去开启无障碍（再次申请）」「重新检测」，功能面板整块隐藏；`/v1/health` 返回 `gate=locked` |
| 无障碍开启后自动解锁 | 通过 | 系统「危险」确认框勾选 + 确定后，2 秒轮询内 `gate=open`、`a11y=true`，功能面板出现并列出 10 项权限状态 |
| `GET /v1/permissions` | 通过 | 10 项，`category/how/granted/risk` 齐全；`post_notifications`、`notification_listener`、`adb_wireless`、`developer_options`、`audio_mute` 按旧授权如实为 true |
| 批量审批 UI | 通过 | 「来自 android-mcp 的请求」+ 每项 checkbox/理由/风险/获取方式 + 「同意所选 / 全部拒绝」；`adb_pairing` 默认不勾选 |
| 手动设置类（overlay） | 通过 | 跳「显示在其他应用的上层」→ 列表 → 开关 → 回检，1.2s 内判定 `granted`；返回后自动继续队列 |
| 电池优化 | 通过（与 AOSP 不同） | HyperOS 把 `ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS` 改成「耗电详情」页，需手动选「无限制」；`isIgnoringBatteryOptimizations` 随即为 true，`summary.granted=1` |
| 已授予项直通 | 通过 | 全部已授予的批次直接返回 `state=finished` + `results`，不再弹空壳界面 |
| 全部拒绝 | 通过 | `state=denied_user`，`results[].state=denied_user`，`summary.denied=1` |
| `/v1/audio` | 通过 | 静音后 `volume=0 max=15 restore=3`，`/v1/health muted=true`；恢复回填 3 档 |
| 免 adb 截图 | 通过 | 无障碍开启后 `GET /v1/screenshot.png` 返回 307552 字节 / 1080×2400，`takeScreenshot=true` |
| `/v1/settings/adb` 关→开 | 通过 | 关：`value=0`，`adb devices` 立即清空；桥再开：`value=1`，历史配对过的电脑 6 秒内自动重连，无需重新配对 |
| 审批结果持久性 | 已知限制 | 结果表在内存里，重装 APK 后旧 `request_id` 返回 `not_found`，PC 侧需重发 |

测试中发现并修掉的两个问题：

1. **设置页返回后队列卡死**：原先靠 `onResume` 回检，但用户可能从设置页直接回到主界面，审批 Activity 一直处于 paused，队列不推进。改为 1.2 秒轮询目标权限（90 秒未授权则记 `pending_manual` / `denied_user` 并继续），并且拿到授权后把审批任务拉回前台（此时已有悬浮窗，后台启动不受 BAL 限制）。
2. **全部已授予时弹空壳**：所有项都已是 granted 时 checkbox 全部禁用，用户点「同意所选」只会得到「没有勾选任何权限」。改为服务端预判直通返回 `finished`，Activity 侧再兜一层同样的判断。

### 11.1 第二轮补充实测（用户配合手动操作）

| 项 | 结果 | 说明 |
|---|---|---|
| `adb_wireless` 引导跳转（adb 已关） | 通过 | 审批页点同意 → 直接落到「开发者选项」页（截图 `artifacts/permission-test/jump-1.png`）；用户未开开关返回，90 秒后记 `pending_manual`，note「开关仍关闭，用户可稍后自行开启」 |
| 关 adb → 桥再开 → 电脑自动重连 | 通过 | 全程不重新配对，历史 TLS 会话直接恢复 |
| `notification_listener` 设置页回检 | 通过 | 用 `settings put secure enabled_notification_listeners` 撤掉授权（只撤不给），请求后用户手动开开关，轮询判定 `granted`，note「settings screen returned granted」 |
| 后台弹审批（无悬浮窗） | 与预期相反 | 把 overlay 的 appop 设为 deny + 按 HOME 退到桌面后，审批页仍被成功拉起；HyperOS 未拦带前台服务的后台启动，`failed_launch` 分支在本机复现不出来 |
| 审批页被关掉 | 发现问题并修复 | 按返回关掉审批 Activity 时原实现返回 `state=aborted` 但 `results` 为空，PC 拿不到是哪一项没回答 |

第二轮修掉的问题：

1. **`adb_wireless` 误报已授予**：判定只看 `adb_wifi_enabled`，所以 `adb_enabled=0`（adbd 已死、电脑连不上）时仍报 true。改为必须 `adb_enabled=1 && adb_wifi_enabled=1`。
2. **`/v1/health` 的 `package` 陈旧**：该字段取的是「最后一个无障碍事件的包名」，打开设置页后一段时间仍返回 `com.android.systemui`，与 `/v1/ui` 的 `com.android.settings` 矛盾。改为优先取活动窗口根节点的包名；`activity` 只在事件类名以 `Activity` 结尾时输出，避免把 `FrameLayout` 当 Activity 报出去。
3. **`aborted` 结果为空**：`onDestroy` 时对每个尚未处理的权限补一条 `{permission, state:"aborted", note:"审批界面被关闭，未处理"}`，PC 可据此重发。

仍未实测：`failed_launch`（本机复现不出）、`adb_pairing` 代读配对码（现为 `unsupported`）。


## 12. 界面改版（Compose 全量迁移）

目标：界面全部中文化（只保留 MCP / ADB / Token / WSS 这类专业词）、整体美化、权限申请改成弹窗（后台也能浮在屏幕上）、单条申请不再需要先勾选。

### 12.1 技术栈与构建约束

- 界面从 Java View 全量迁到 Jetpack Compose：`MainActivity.kt`、`PermissionRequestActivity.kt`、`ui/MainScreen.kt`、`ui/PromptScreen.kt`、`ui/Components.kt`、`ui/Labels.kt`、`ui/theme/*`；旧 `MainActivity.java`、`PermissionRequestActivity.java` 删除。
- AGP 9.4.1 **内置 Kotlin**：app 模块不能再 apply `org.jetbrains.kotlin.android`，只保留 `com.android.application` + `org.jetbrains.kotlin.plugin.compose`。
- `android.useAndroidX=true`（原为 false）；`compileSdk=37`（Compose 1.12.1 的 AAR 要求 ≥37），`targetSdk` 保持 36；Compose BOM 等价组合 `1.12.1` + `material3 1.4.0`，Java/Kotlin 目标 17。
- 主题 token 先行：`Color.kt`（浅/深两套完整 colorScheme，主色海蓝 `#1558C0`）、`Type.kt`（含等宽 token 字体）、`Shape.kt`（8/12/16/22/28dp）、`Spacing.kt`（4/8/16/24/32/48），全部经 `BridgeTheme` 注入，页面里不写魔法值。

### 12.2 交互形态

- 主界面：标题 + 「运行中」状态 pill、服务状态卡、访问令牌卡（等宽 + 复制/轮换）、常用操作两列按钮、权限状态逐条 pill；每 2 秒刷新一次。
- 审批页改为**半透明对话框式窗口**（`Theme.Bridge.Prompt`：windowIsTranslucent、透明背景、关闭系统 dim、自绘 45% 遮罩 + Material3 居中卡片），不再内嵌在主界面里。
- 单条：直接「拒绝 / 同意」两个按钮，无勾选框；底部提示按该项实际获取方式区分（跳系统设置 / 系统弹框 / 自动生效 / 随无障碍生效），`adb_pairing` 单独说明暂不支持代读配对码。
- 批量：保留勾选，未授予项**默认全部勾选**，由用户手动取消不想要的（风险文案仍逐项显示，勾完才点「同意所选」）；全部取消时「同意所选」置灰；同意的项按顺序串行执行。
- 等待态：显示「正在等你完成「X」」+ 进度条 + 「没找到开关，先跳过」。

### 12.3 从系统设置返回的自动判定

- 审批页在跳转设置后每 700ms 轮询一次：先查该项真实授权态（已授予直接记 `granted`，note「系统设置返回：已授予」）；再用无障碍 `foregroundPackage()` 判断「已经看到设置页 → 又回到本 App 连续 2 个 tick」或「设置页之后又切到第三个应用 2 个 tick」即视为用户返回。
- 返回而未授权：指南类（`adb_wireless` / `developer_options` / `adb_pairing`）记 `pending_manual`，其余记 `denied_user`（note「从系统设置返回，未完成授权」），随后**自动关闭当前项并进入队列下一项**；队列跑完即 `state=finished`。
- 120 个 tick（约 84 秒）为兜底超时；`onDestroy` 对未处理项补 `aborted`。

### 12.4 真机实测（Redmi K50 / Android 14 / HyperOS）

| 场景 | 结果 | 说明 |
|---|---|---|
| 单条 `adb_pairing` 点「拒绝」 | 通过 | `state=denied_user`，`results=[{adb_pairing, denied_user, 用户拒绝}]`，弹窗立即关闭 |
| 单条悬浮窗点「同意」→ 跳设置 → 直接返回 | 通过 | 约 1.5~2 秒内判定 `denied_user`，note「从系统设置返回，未完成授权」，弹窗自动关闭，请求 `finished` |
| 批量 2 项点「全部拒绝」 | 通过 | `results` 两条均为 `denied_user`，说明串行队列正常 |
| 批量默认勾选 | 通过 | 悬浮窗 + 配对码两项默认全部勾选；取消全部勾选后「同意所选」自动置灰 |
| 后台弹审批（有悬浮窗） | 通过 | 手机停留在主界面/桌面时 PC 发请求，弹窗直接浮在屏幕中央 |

### 12.5 已知限制

- `adb_pairing` 已改为「APK 代点 + 代读码 + PC 执行 `adb pair`」，真机跑通（见 12.6）；仍属引导类，`granted()` 恒 false，每次都需要用户点同意并提供一次性码。
- debug 包 11.8MB（含 `ui-tooling`），release 版未裁剪。
- 尚未补 `@Preview` 预览矩阵与 Token/UI Audit 记录。


### 12.6 adb_pairing（代读配对码）可行性验证

问题：APK 能不能自己读出「使用配对码配对设备」弹窗里的 6 位码和配对端口，交给 PC 执行 `adb pair`。

1. 进「开发者选项 → 无线调试 → 使用配对码配对设备」，弹出的系统对话框在无障碍树里是明文的：`WLAN 配对码` 一行是 6 位数字，`IP 地址与端口` 一行是 `ip:port`，两者都带可选中的 text 节点（截图 `pair-dialog-1.png`，树 `ui-pair-dialog.xml`）。也就是说无障碍服务能直接读到，不需要 root、不需要截屏 OCR。
2. 再用 **APK 自己的无障碍服务**（`GET /v1/ui`，不是 uiautomator）在弹窗打开时抓树：`package=com.android.settings`、`activity=com.android.settings.development.AdbWirelessDialog`，文本里直接有 `WLAN 配对码 224690` 和 `IP 地址和端口 192.168.31.61:34775`（存 `ui-bridge-pairdialog.json`）。用这组码执行 `adb pair` 同样 `Successfully paired`，原有连接未断。
3. 用读到的 `192.168.31.61:36487` / `276426` 在电脑上执行 `adb pair`：`Successfully paired ... [guid=adb-LJSKJJZPU4UWCMSC-chVoIz]`，配对成功后原有无线连接未断，`adb devices` 仍是同一台设备、同一个 guid。
4. **不需要先删手机里的配对记录**：配对本质是「用一次性码把主机公钥登记进设备」，同一台电脑重复配对只会刷新同一条记录（guid 不变）；只有想强制让对方重新握手时才需要「已配对的设备 → 取消配对」。
5. 需要满足的前提：这个对话框必须是**打开着的**（码 5 分钟内有效、每次随机）。已实测的自动链路是「用户点同意 → APK 跳开发者选项 → 无障碍滚动/代点「无线调试」→ 代点「使用配对码配对设备」→ 读码 → 回传 PC → PC 配对」，不再需要用户手点入口（见 12.7）。

### 12.7 adb_pairing 自动读码实测（2026-11-28）

实现：`PermissionRequestActivity.startPairFlow()` 置 `waitingManual` 与 90 秒期限，跳 `Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS`，`pollPair()` 每 900ms 取无障碍树：

1. 树里出现 `WLAN 配对码` → 用 `\d{6}` 与 `ip:port` 正则取码与端口，写结果 `{state:"pair_code", pair:{host,port,code}}`，视为该项完成。
2. 已在「无线调试」详情页（树里含 `使用配对码配对设备` / `使用二维码配对设备` / `已配对的设备`）→ 直接代点配对入口。
3. 否则在开发者选项列表里找入口：先最多 4 次上拉把列表复位到顶部（该页会记住上次滚动位置），再逐屏查找并点击，最多下滚 10 次。行匹配要求「可点击容器 + 子树含目标文字 + 高度 ≥120px + 宽度 ≤1080」，避免命中页面大标题或整页容器。

实测（`request_id=pr-1-6749cf`）：点同意后约 5 秒完成 —— 树识到已在无线调试页（`SubSettings`）→ 代点 `使用配对码配对设备 @544,1191` → 约 4 秒后 `AdbWirelessDialog` 弹出，读到 `504030` / `192.168.31.61:41585`；PC 执行 `adb pair 192.168.31.61:41585 504030` 返回 `Successfully paired ... [guid=adb-LJSKJJZPU4UWCMSC-chVoIz]`，原无线连接未断，`adb devices` 仍是同一设备同一 guid。配对完成后系统对话框自动关闭。

### 12.8 adb_wireless 自动代开实测（2026-11-28）

决策变更：原先 `adb_wireless` / `developer_options` 都只 `startActivity` 到开发者选项总列表，然后等用户自己拨开关，超时记 `pending_manual`。用户明确要求「开发者选项里的项都做全自动」，因此 `adb_wireless` 改为代导航 + 代拨开关。

实现（`PermissionRequestActivity.kt`）：

- `startWirelessFlow()`：置 `waitingManual=ADB_WIRELESS`、90 秒期限，跳 `ACTION_APPLICATION_DEVELOPMENT_SETTINGS`，随后 `wirelessTick` 每 900ms 轮询。
- `pollWireless()` 判定顺序：`adb_enabled != 1` → 直接 `pending_manual`（提示先开 USB 调试，不代拨，避免把用户踢出设置页）；`adb_enabled==1 && adb_wifi_enabled==1` → `granted`；超时 → `pending_manual`；否则取树。
- 页面判定复用配对流程的「树里是否含 `使用配对码配对设备` / `使用二维码配对设备` / `已配对的设备`」：不在无线调试页就先 4 次上拉复位、找 `无线调试` / `连接到 WLAN 后启用调试模式` 行、最多下滚 10 次；在页内则对「连接到 WLAN 后启用调试模式」行调用 `tapRow` 代拨。
- 防抖：`pairToggleTaps < 2` 且距上次点击 >3 秒才再点一次。原因是设置值回写有滞后，第一次点成功后立刻再点会把开关又关回去。

实测（关掉无线调试后 adb 会断，全程改用桥 `POST /v1/tap` 操作）：

1. `settings put global adb_wifi_enabled 0` → `adb devices` 清空，桥 `/v1/health` 仍 `gate=open`、`granted.adb_wireless=false`。
2. 桥发起 `adb_wireless` 申请（`pr-1-99c5a2`，`state=pending_user`），审批页显示「同意后自动跳页并代你打开开关」+ 底部「同意后会自动跳到「无线调试」并替你打开开关，随后回读系统状态确认」。
3. 点「同意」后约 4 秒 `state=finished`、`results=[{adb_wireless, granted}]`。
4. 系统侧确认：`settings get global adb_wifi_enabled = 1`、`adb_enabled = 1`，`adb devices` 自动重连回同一 guid；开关没有被第二次点击关回去。

尚未自动化：`developer_options` 仍是「只把用户送到开发者选项页」（该页内没有可代拨的单一开关），语义上保留为引导项。

## 13. 源码规范与仓库配置

### 13.1 语言统一为 Kotlin

APK 原先 11 个 Java 类（`Permissions`、`Prefs`、`UiTree`、`AudioControl`、`SettingsToggles`、`Discovery`、`PermissionRequests`、`NotificationRelayService`、`BridgeService`、`BridgeAccessibilityService`、`HttpBridge`）与 2 个 Compose Activity 混用，不符合单一语言约定，已全部改写为 Kotlin：

- 无状态工具类改为 `object`（`Permissions`、`Prefs`、`UiTree`、`AudioControl`、`SettingsToggles`、`PermissionRequests`）；组件类保持 `class`，静态入口放进 `companion object`（`BridgeService.instance/serverInstance/start/stop`、`BridgeAccessibilityService.get()`、`NotificationRelayService.isConnected()`、`Discovery.localAddress()`）。
- 源码目录从 `app/src/main/java/…` 迁到 `app/src/main/kotlin/…`，与语言一致；AGP 9 内置 Kotlin 直接识别该源集，`build.gradle.kts` 无需额外 `sourceSets` 配置。
- HTTP 引擎仍是零第三方依赖的 `HttpBridge`，`Response`/`Request` 内部类、`readRequest/readLine/pngSize` 原样保留语义；`HttpBridge.token` 改为 `private set`，轮换统一走 `rotateToken()`，避免界面与请求处理各自持有不同令牌。
- 迁移后全量 `clean assembleDebug` 通过（无 `e:` 编译错误），并装机复测：`/v1/health`（`gate=open`、`a11y=true`、`takeScreenshot=true`）、`/v1/ui`（57 节点）、`/v1/permissions`（10 项）、`/v1/screenshot.png`（约 207KB）、`/v1/permission/request`（overlay 已授予 → 直接 `finished`）均与迁移前一致。

### 13.2 换行符与忽略规则

- 根目录新增 `.gitattributes`：`* text=auto eol=lf`，并逐类显式声明 `*.kt/*.kts/*.py/*.md/*.json/*.xml/...(text eol=lf)`；`*.png/*.apk/*.jar/*.so/*.keystore` 等标记 `binary`，避免被 diff 文本化。
- 根目录 `.gitignore` 在原规则上补齐 Python（`*.py[cod]`、`__pycache__`、`.pytest_cache`）、Android 产物（`*.apk/*.aab/*.keystore`）、编辑器与系统文件。
- `android/` 下单独放 `.gitignore`（`build/`、`.gradle/`、`local.properties`、`captures/`、签名材料、`.idea/`、`.cxx/`）与 `.gitattributes`（同样默认 LF，`gradlew`/`gradlew.bat` 强制 LF）。
- 清理历史遗留：`docs/requirements.md`（479 行）、`android/gradle.properties`、`android/local.properties`、`android/app/build.gradle.kts`、`android/gradlew`、`android/gradlew.bat` 以及本地 `.env` 均从 CRLF 转为 LF；全仓扫描确认除二进制外无 CRLF 残留。


## 14. 分发与发布（2026-11-28）

决策：不发 PyPI、不发 npm，用户 `git clone` 后用 `uv` 本地安装（`uv run android-mcp` 或 `uv tool install --editable .`）；skill 随仓库分发，默认装到 `~/.agents/skills`；keystore 入库、口令只留本地 `android/keystore.properties` 与 GitHub Secrets；tag 发布时 `android/` 子树哈希未变就复用上一 release 的 APK。

落地：`skills/android-mcp/`（SKILL.md + 4 个 references，其中 `tools.md` 由 `scripts/gen_skill_docs.py` 从 40 个工具的注册表生成并在 CI `--check`）、`scripts/install_skill.py`、`android/app/build.gradle.kts` 的 `signingConfigs.release` 与 versionCode 注入、`.github/workflows/release.yml` 与 `ci.yml`。实测 `v1.0.0` 签名编译 2 分 28 秒、证书与本地 keystore 一致；`v1.0.1` 仅改文档，15 秒复用 `v1.0.0` 的 APK。

细节与风险清单见 `docs/distribution.md`。

## 15. 应用清单与权限扩展（2026-11-28）

起因：真机用纯 APK 通道跑「抖音商城」任务时 adb 被刻意断开，`android_app_list` 直接失明，`/v1/launch` 对 `com.ss.android.ugc.livelite` 报 `unsupported`，最后只能翻桌面、走全局搜索找「前往」才把 App 打开。用户点明「这暴露了 MCP APK 缺少读取应用列表的权限」，本轮补齐，并把常见 Android 权限逐项过了一遍。

### 15.1 应用清单

- Manifest 声明 `QUERY_ALL_PACKAGES` 与 `<queries>`（MAIN + LAUNCHER），都是安装即得，不需要运行时弹框；
- 新增 `Apps.kt`：`GET /v1/apps` 默认列桌面应用（`package`/`label`/`component`/`system`），`all=1` 列全部已安装包（附 `launchable`），`q=` 按 label 或包名过滤，`limit` 截断；
- `/v1/launch` 纯包名启动改走候选链：`getLaunchIntentForPackage` → LAUNCHER 组件 → MAIN 组件 → 已导出活动（优先 Main/Home/Launcher/Splash），逐个 `startActivity`，第一个成功即返回 `component`/`attempts`/`rescued`；
- Python 侧 `android_app_list(include_system, query)` 在 a11y 通道走 `/v1/apps`，返回 `apps[]`；`android_app_launch` 签名不变；
- `POST /v1/appstop` 用 `KILL_BACKGROUND_PROCESSES` 杀后台进程，`android_app_stop` 不再硬性要求 adb（真停前台仍需先回桌面）。

### 15.2 常见权限逐项结论

| 权限 / 能力 | 用途 | 结论 |
|---|---|---|
| `QUERY_ALL_PACKAGES` | 应用清单、按包名找组件 | ✅ 本轮已加（`app_list`，安装即得） |
| `REQUEST_INSTALL_PACKAGES` | 无 ADB 装 APK（仍需系统确认框） | ✅ 已加（`install_packages`） |
| `MANAGE_EXTERNAL_STORAGE` / `READ_EXTERNAL_STORAGE`(≤32) / `READ_MEDIA_IMAGES` `READ_MEDIA_VIDEO` | 读写共享存储：存截图、导入安装包、导出数据 | ✅ 已加（`file_access`，手动「所有文件访问」） |
| `PACKAGE_USAGE_STATS` | 使用时长 / 前台历史，验证自动化确实跑过 | ✅ 已加（`usage_stats`，AppOps 手动开关） |
| `READ_SMS` | 登录验证码 | ✅ 已加（`sms`，运行时弹框） |
| `ACCESS_NOTIFICATION_POLICY` | 勿扰，屏蔽通知声 | ✅ 已加（`do_not_disturb`） |
| `KILL_BACKGROUND_PROCESSES` | 无 ADB 的情况停后台 | ✅ 已加（`/v1/appstop`） |
| `RECEIVE_BOOT_COMPLETED` | 开机自启桥 | ⏭️ 只声明了权限，`BootReceiver` 未写；重启后仍需手动开 App 一次 |
| `READ_LOGS` | 无 ADB 读 logcat | ❌ 签名级权限，设置里给不了，只能 `pm grant`，与本轮「adb 断开」目标冲突 |
| `WRITE_SETTINGS` | 亮度、息屏时间 | ⏭️ 已有 `WRITE_SECURE_SETTINGS`（adb 一次性授予）覆盖息屏与常亮，不重复加 |
| MediaProjection（`FOREGROUND_SERVICE_MEDIA_PROJECTION`） | 高频录屏 / 更快的截图 | ⏭️ 无障碍 `takeScreenshot` 已够用，每次会话授权太吵，暂不加 |
| `RECORD_AUDIO` / `CAMERA` | 录音、拍照 | ❌ 目前没有用例 |
| `ACCESS_FINE_LOCATION` | 地理围栏（只在某地跑） | ❌ 无用例 |
| `READ_CONTACTS` / `READ_CALENDAR` / `READ_CALL_LOG` | 联系人、日程、通话记录 | ❌ 无用例 |
| `GET_TASKS` / `REAL_GET_TASKS` | 最近任务列表 | ❌ Android 5.0 起弃用，无障碍事件已够 |
| `BIND_DEVICE_ADMIN` | 程序化锁屏 | ❌ 无障碍 + 电源键已可锁 |
| `CHANGE_WIFI_STATE` / `CHANGE_NETWORK_STATE` | 开关 Wi-Fi/移动数据 | ❌ Android 10+ 普通应用已无此能力 |
| `BLUETOOTH_*` / `NFC` / `BODY_SENSORS` / `ACTIVITY_RECOGNITION` | — | ❌ 无用例 |

结论：真正缺的只有「应用列表」；文件存储、安装、使用情况、勿扰、短信验证码属于「以后大概率用得上」，一并纳入权限模型（全部 `optional`，PC 申请才跳设置页，不阻塞启动门）。

### 15.3 验证状态

**编译**：`assembleDebug`、`assembleRelease` 均通过。debug 也复用 `signingConfigs.release`（见 F-33），两个包证书指纹一致，可互相覆盖安装。

**真机实测（2026-11-28，Redmi K50 / Android 14，debug 包覆盖安装）**：

- `/v1/apps` 第一次只返回 1 条（`com.androidmcp.bridge` 自己）：MIUI 在 `QUERY_ALL_PACKAGES` 之上还叠了一层运行时权限「获取应用列表」（`com.android.permission.GET_INSTALLED_APPS`，属主 `com.lbe.security.miui`）。Manifest 补声明 + 审批页补系统弹框后，`?all=1&limit=0` 返回 185 个包；
- `?all=1&q=抖音` 返回 3 条（抖音、抖音插件、抖音商城），`label`/`component`/`system`/`launchable` 都对；
- `POST /v1/launch {"package":"com.ss.android.ugc.livelite"}` 一次命中 `com.ss.android.ugc.livelite/com.ss.android.ugc.aweme.splash.SplashActivity`，直接进商城首页，`attempts` 只有 1 条、`rescued=false`；
- 冷启动时 MIUI 会弹一次「启动应用：AndroidMcpBridge 想要打开 抖音商城，是否允许」，选「始终允许」后 `am force-stop` 再启动不再弹（白名单已记住）；
- `/v1/appstop` 走桥返回 `{"ok":true,"scope":"background"}`，但 `pidof` 前后都是 13530——Android 14 上 `killBackgroundProcesses` 对这个 App 是空操作；同一调用走 adb 通道的 `am force-stop` 立刻生效（pid 变空）。结论：桥侧这个端点只能当「尽力而为」的清理，真停进程仍需 adb 或用户划掉最近任务；
- `file_access`：审批页「同意」→ 跳「所有文件访问权限」→ 打开开关 → 页内 700ms 轮询判定 `granted`（note「系统设置返回：已授予」），`/v1/permissions` 同步变 true；
- `app_list` 中文过滤此前返回 0 条，原因是 `HttpBridge.parseQuery` 没做 URL 解码（`%E6%8A%96%E9%9F%B3` 原样比对包名）；补 `URLDecoder` 后正常。

- `install_packages`：审批页「同意」→ 跳「安装未知应用」→ 点本应用行 → 开关被 MIUI 拦了一层「危险」说明页（勾「我已知晓」→「确定（1）」才真正打开）→ 返回判定 `granted`；
- `usage_stats`：跳到的是**本应用专属页**，开关同样要过「危险」页确认，`appops` 显示 `GET_USAGE_STATS: allow`，判定 `granted`；
- `sms`：审批页「同意」后弹系统框「是否允许 AndroidMcpBridge 读取短信与彩信」（拒绝/始终允许），选始终允许后 `results=[{sms, granted}]`；
- 连发三批时撞到限流（`rate_limited`：同 client 3 分钟 2 批），换 `client_id` 即恢复——限流行为符合设计。

**16 项最终状态**：除 `adb_pairing`（需现配对新设备才走引导）外，其余 15 项全部 `granted=true`。

**release 包真机验证（同日晚，release 签名版）**：

- 机上原包是历史 debug 密钥签的，`pm uninstall -k` 后装 release 仍报 `INSTALL_FAILED_UPDATE_INCOMPATIBLE`（保留数据不算真卸载），只能 `pm uninstall` 全清再装——token、16 项授权、MIUI「启动应用」白名单全部重置；
- 装完后 App 首页给出新 token（`mcp-a1e1e5b9`），PC 侧 `.env` 的 `ANDROID_BRIDGE_TOKEN` 同步更新后才通；
- 无障碍要在系统里重新走一遍：设置 → 无障碍 → 已下载的应用 → AndroidMcpBridge → 开（MIUI 会先弹「危险」页，勾「我已知晓」+「确定」）。开完首页先显示「无障碍正在重连」，几秒后自动恢复，无需二次点击；
- 重新授权 15 项全部通过（app_list 仍走小米系统弹框「始终允许」；install_packages / usage_stats 仍要过「危险」页；notification_listener 的开关在「设备和应用通知」二级页里，需先点应用行再拨主开关；battery_optimization 在「耗电详情」里选「无限制」）；
- release 包能力与 debug 完全一致：`/v1/apps?all=1` 185 包、`q=抖音` 2 条、包名启动直达 `SplashActivity`、`/v1/appstop`（adb）真停、截图与 UI dump 正常；
- `adb install -r` 双向覆盖实测：debug 覆盖 release 成功、release 再覆盖 debug 成功，token 与授权状态全程保持——签名统一目标达成。

**未测**：`/v1/appstop` 在其它 App 上的效果；`RECEIVE_BOOT_COMPLETED`（`BootReceiver` 未写）；`adb_pairing` 的 release 包复测。

## 修复反馈区

| 编号 | 级别 | 复核结果 | 原因 | 修复说明 |
|---|---|---|---|---|
| F-01 | 高 | ✅ 已修 | 审批队列只在 `onResume` 回检，用户从设置页直接回主界面时 Activity 不被 resume，请求永久 `pending_user` | 改为 Handler 每 1.2s 轮询目标权限，与前台状态解耦；授权后若窗口无焦点用 `REORDER_TO_FRONT` 拉回；90s 超时记 `pending_manual`/`denied_user` 后继续下一项 |
| F-02 | 中 | ✅ 已修 | 批次内全部已授予时 checkbox 全为禁用态，点「同意所选」只报「没有勾选任何权限」，界面空转 | 服务端 `permissionRequest` 预判全已授予直接返回 `state=finished`+`results`+`summary` 不拉起界面；Activity 内再加 `finishIfNothingToAsk` 与空队列兜底 |
| F-03 | 低 | ✅ 已修 | 审批页副标题重复客户端名（「来自 android-mcp 的 android-mcp 请求」） | 文案改为「来自 <client_id> 的请求，请逐项确认：」 |
| F-04 | 低 | ✅ 已修 | README / requirements 未记录 HyperOS 把电池优化换成厂商「耗电详情」页、悬浮窗为两级列表 | README 权限表与说明、requirements §11 补充 MIUI/HyperOS 实机表现与操作路径 |
| F-05 | 低 | ⏭️ 不改 | 审批结果只存内存，重装/重启服务后旧 `request_id` 变 `not_found` | 列入已知限制：PC 侧对 `not_found` 重发即可，避免落盘敏感请求历史 |
| F-06 | 中 | ✅ 已测 | `adb_wireless` 引导跳转未实测 | 已改为实测：adb 关闭时点同意直接落到「开发者选项」页，90 秒未开开关记 `pending_manual`；期间发现并用 F-07 修掉误报 |

| F-07 | 高 | ✅ 已修 | `adb_wireless` 用 `adb_wifi_enabled` 单条件判定，`adb_enabled=0`（adbd 已停）时仍报已授予，PC 会以为能连 | 改为 `adb_enabled==1 && adb_wifi_enabled==1`；实测关 adb 后立即变 false，桥再开 adb 后电脑自动重连 |
| F-08 | 中 | ✅ 已修 | `/v1/health.package` 取最后一个无障碍事件包名，设置页打开后仍返回 `com.android.systemui`，与 `/v1/ui` 不一致 | 改为优先取活动窗口根节点包名；`activity` 仅在事件类名为 `*Activity` 时输出，免得把 `FrameLayout` 当 Activity 报出 |
| F-09 | 中 | ✅ 已修 | 审批页被返回键关闭时 `state=aborted` 但 `results=[]`，PC 无法得知哪项未处理 | `onDestroy` 对未处理的每项补 `{permission,state:"aborted",note:"审批界面被关闭，未处理"}` |
| F-10 | 低 | ⏭️ 记录 | 无悬浮窗且 App 后台时，HyperOS 仍成功拉起审批页，`failed_launch` 分支在本机复现不出 | 保留该分支作为其它 ROM 的兜底，不做额外改动；需求文档标注为未复现 |
| F-11 | 中 | ✅ 已测 | 从设置页直接返回时审批页仍停在 `pending_user`，不会自动判定也不再往下走 | 跳设置后每 700ms 轮询：先查真实授权态（已授予记 `granted`），再用无障碍前台包名判「设置页 → 回到本 App 连续 2 tick」/「又切到第三方 2 tick」为返回；未授权即 `denied_user`（指南类 `pending_manual`）并自动进入下一项，队列空则 `finished`。实测约 1.5~2 秒判定并关页 |
| F-12 | 中 | ✅ 已修 | 批量申请默认勾选所有未授予项，含「悬浮窗」「通知读取」这类高风险权限，用户不看清就批量同意 | 默认只勾选无风险说明的项；高风险项必须用户自己勾；一项未勾时「同意所选」置灰 |
| F-13 | 低 | ✅ 已修 | 单条审批的底部提示统一写「同意后跳到系统设置」，对系统弹框类（通知/电池）和自动生效类（媒体静音）是误导；`adb_pairing` 也不该提示跳设置 | 按 `Permissions.how()` 分四种提示文案；`adb_pairing` 单独提示「暂不支持代读配对码，需在开发者选项自己配对」 |
| F-14 | 低 | ✅ 已修 | 界面中英文混排（按钮半中半英、旧 View 页无统一风格） | 全量迁 Compose + 统一主题 token，文案统一中文，仅保留 MCP / ADB / Token / WSS 等专业词 |
| F-15 | 低 | ⏭️ 记录 | 权限申请原先内嵌在 App 页面里，App 在后台时必须先手动打开 App 才能看到审批 | 改为独立的半透明对话框式 Activity，配合悬浮窗权限可后台直接浮屏（HyperOS 实测可弹）；无悬浮窗的设备仍可能被系统拦截，保留 `failed_launch` 兜底 |
| F-16 | 低 | ✅ 已修 | `install -r`/升级后无障碍服务重新绑定要几秒，界面在这期间显示「功能已锁定」，看起来像授权丢了 | 新增「系统已勾选但服务未连上」的判定，此时界面显示「无障碍正在重连 + 重新检测」，几秒后自动恢复 |
| F-17 | 中 | ✅ 已修 | 批量默认「只勾无风险项」太保守，多项批次还要手动补勾 | 改为未授予项默认全部勾选、用户手动取消；全部取消时「同意所选」置灰（本条推翻 F-12 的默认策略，风险文案仍逐项展示） |
| F-18 | 低 | ✅ 已测 | `adb_pairing` 长期标 `unsupported`，不确定能否自动拿到 6 位码 | 实测无障碍树可读到 `WLAN 配对码` 与 `IP 地址与端口`；用读到的码执行 `adb pair` 成功且原连接未断，不需要先删已有配对记录。后续已接入自动读码（见 F-20） |
| F-19 | 中 | ✅ 已测 | 需要确认「APK 自己的无障碍服务」能否读到 `AdbWirelessDialog`（uiautomator 能读不代表本服务能读） | 实测 `GET /v1/ui` 抓到 `activity=com.android.settings.development.AdbWirelessDialog`，明文含 `WLAN 配对码`（6 位）与 `IP 地址和端口`；用该组码 `adb pair` 成功、原连接未断 |
| F-20 | 高 | ✅ 已修 | 自动流程连续三次停在 `pending_user`：手机已停在「无线调试」详情页，但找入口时把页面**大标题**（`[397,118,683,192]`，可点击且含「无线调试」）当成列表行去点，点标题无反应，`pairClickedWireless` 永远置不上，90 秒耗尽 | ①先判「是否已在无线调试页」（树含 `使用配对码配对设备`/`使用二维码配对设备`/`已配对的设备`），在页内直接点配对入口，不再找入口；②行筛选增加 `height ≥ 120px`，排除标题节点；③入口与配对项都增加副标题文字作为备用匹配；④加 `PairFlow` 日志（tick/命中坐标/树文本）便于定位 |
| F-21 | 中 | ✅ 已测 | 前端读码链路跑通后，PC 侧仍是手工执行 `adb pair`，`permission_status` 不会自动消费 `pair` 字段 | 本轮完成端到端验证（`pr-1-6749cf` + `adb pair` 成功）；PC 侧自动配对（`AdbChannel.pair()` + `router.permission_status()` 按 `request_id` 去重）仍待接入，登记为下一步 |
| F-22 | 中 | ✅ 已修 | APK 源码 Java 与 Kotlin 混用（11 个 `.java` + 11 个 `.kt`），不符合单一语言规范；源码还放在 `src/main/java` 下 | 11 个 Java 类全部改写为 Kotlin（无状态工具类用 `object`，组件类用 `companion object` 承载静态入口），源码迁到 `app/src/main/kotlin`；`HttpBridge.token` 收敛为 `private set` + `rotateToken()`。`clean assembleDebug` 通过，真机 `/v1/health`、`/v1/ui`、`/v1/permissions`、截图、权限申请接口全部复测一致 |
| F-23 | 低 | ✅ 已修 | 仓库无 `.gitattributes`，默认换行符不受控；`docs/requirements.md`、`gradle.properties`、`build.gradle.kts`、`gradlew(.bat)` 等应为 LF 的文件实为 CRLF；`.gitignore` 覆盖不全 | 根目录 `.gitattributes` 设 `* text=auto eol=lf` 并逐类固定 LF、二进制单列；根 `.gitignore` 补齐 Python/Android/编辑器规则；`android/` 下新增独立 `.gitignore` 与 `.gitattributes`；上述 CRLF 文件及本地 `.env` 统一转 LF，全仓扫描无残留 |
| F-24 | 中 | ✅ 已修 | `adb_wireless` 只把用户送到开发者选项列表，还需要人工滚到「无线调试」并手拨开关，与「开发者类项全自动」的决策不符 | 新增 `startWirelessFlow/pollWireless`：自动导航进「无线调试」页并代点「连接到 WLAN 后启用调试模式」，3 秒冷却防二次点击把开关关回去；`adb_enabled=0` 时不代拨直接记 `pending_manual`。实测 `pr-1-99c5a2` 4 秒 `granted`，系统值 `adb_wifi_enabled=1` 且 adb 自动重连 |
| F-25 | 高 | ✅ 已测（真机 185 包） | adb 断开后 `android_app_list` 完全失效：桥没有列应用的端点，`getLaunchIntentForPackage` 又对快捷方式类 App 返回 null，只能翻桌面、翻应用列表、走全局搜索找「前往」，慢且容易误开别的 App | 新增 `Apps.kt` 与 `GET /v1/apps`（`QUERY_ALL_PACKAGES` + `<queries>`，安装即得）：默认列桌面应用 `package/label/component`，`all=1` 列全部已安装包，`q=` 过滤；`android_app_list(include_system, query)` 在 a11y 通道改走该端点 |
| F-26 | 中 | ✅ 已测（一次命中 SplashActivity） | `/v1/launch` 只给包名的路径只有 `getLaunchIntentForPackage` 一条，抖音商城（`com.ss.android.ugc.livelite`）这类桌面图标是快捷方式的 App 直接 `unsupported` | 纯包名启动改走候选链：launcher intent → LAUNCHER 组件 → MAIN 组件 → 已导出活动（优先 Main/Home/Launcher/Splash），逐个 `startActivity` 试到成功，返回 `component`/`attempts`/`rescued`；显式组件启动失败时提示去 `GET /v1/apps` 查组件 |

| F-27 | 中 | ✅ 已修 | 权限模型只覆盖无障碍/截屏/通知/电池/悬浮窗/静音/调试七类，文件存储、装 APK、使用情况、勿扰、短信这些「以后用得上」的能力既没声明也没纳入审批 | Manifest 补 `QUERY_ALL_PACKAGES`、`REQUEST_INSTALL_PACKAGES`、`MANAGE_EXTERNAL_STORAGE`、`READ_MEDIA_IMAGES/VIDEO`、`PACKAGE_USAGE_STATS`、`ACCESS_NOTIFICATION_POLICY`、`READ_SMS`、`KILL_BACKGROUND_PROCESSES`、`RECEIVE_BOOT_COMPLETED`；`Permissions` 增加 `app_list`/`file_access`/`usage_stats`/`install_packages`/`do_not_disturb`/`sms` 六项（含 granted 判定与设置页跳转），审批页加 `READ_SMS` 运行时弹框。`READ_LOGS`、`WRITE_SETTINGS`、MediaProjection 等逐项评估后决定不加，结论见 §15.2 |
| F-28 | 高 | ✅ 已修 | 新 APK 装机后 `GET /v1/apps` 只返回 1 条（调用方自己），`QUERY_ALL_PACKAGES` 却是 `granted`；`appops` 里 `MIUIOP(10022)` 被 reject。MIUI 13+/HyperOS 在 `QUERY_ALL_PACKAGES` 之上又叠了一层厂商运行时权限 | Manifest 声明 `com.android.permission.GET_INSTALLED_APPS`（属主 `com.lbe.security.miui`）；`Permissions.appListPermission()` 用 `getPermissionInfo` 判断该权限是否由小米定义（非小米返回 null）、`appListGranted()` 动态判定，`app_list` 的 `how` 改运行时；审批页 `APP_LIST` 分支走系统弹框，`PromptScreen` 提示「小米会再弹一次，选始终允许」。实测弹框后 `GET_INSTALLED_APPS: granted=true`，清单从 1 条变 185 条 |
| F-29 | 中 | ✅ 已修 | `/v1/apps?q=抖音` 恒返回 0 条（`q=livelite`、`q=com.ss.android` 正常），中文查询实际拿到的是 `%E6%8A%96%E9%9F%B3` 原文 | `HttpBridge.parseQuery` 取值后统一 `URLDecoder.decode(..., "UTF-8")`，解码失败回落原文；实测 `q=抖音` 命中 3 条 |
| F-30 | 中 | ✅ 已测（降级记录） | `/v1/appstop` 在 a11y 通道返回 `{"ok":true}` 但进程没死（`pidof` 前后同为 13530），`killBackgroundProcesses` 在 Android 14 + MIUI 上对这个 App 无效，PC 会误以为停成功 | 端点保留为「尽力而为」并返回 `scope:background`，`android_app_stop` 在 a11y 通道的 `detail` 明确标注只清理后台、不能保证进程退出；真停走 adb `am force-stop`（已实测 pid 清空）。requirements §15.3 与 skill `channels.md` 同步口径 |
| F-31 | 低 | ✅ 已测（含重装重置） | 包名冷启动抖音商城时 MIUI/HyperOS 2.0 叠加「启动应用」确认框（AndroidMcpBridge 想要打开 抖音商城），自动化会被卡在这一步 | 不改代码（属 ROM 管控）：选「始终允许」后进白名单，同一次安装内 `am force-stop` 再启动不再弹（已复测）。**卸载/重装会清掉白名单**，release 版首启又弹了一次；README、requirements 与 skill 都写明「首次启动目标 App 可能弹一次，重装后要再允许一次」 |
| F-32 | 低 | ✅ 已测（补提示） | 敏感权限在 MIUI 上还有一层 ROM「危险」说明页（勾选「我已知晓」+ 倒数「确定（n）」）才真正打开开关；`ACTION_MANAGE_UNKNOWN_APP_SOURCES` 带了 `package:` 仍被 MIUI 落到应用列表，要再点本应用行 | 跳转链不改（属 ROM 交互，PC 侧轮询仍判定 `granted`）。`PromptScreen.hintFor` 给 `install_packages`（「列表里先点本应用，再勾已知晓+确定」）与 `usage_stats`（「开开关时会弹危险说明」）各加一条 MIUI 路径提示，避免用户以为跳转失败 |
| F-33 | 高 | ✅ 已修（真机双向覆盖验证） | debug 与 release 用不同密钥，`adb install -r` 互相覆盖报 `INSTALL_FAILED_UPDATE_INCOMPATIBLE`，真机联调要卸载重装——每次都丢 token、无障碍勾选和整套授权，验证成本极高 | `app/build.gradle.kts` 的 `debug` 也复用 `signingConfigs.release`，两包证书同为 `SHA-256 e958a487…`；实测 debug→release、release→debug 双向 `install -r` 都成功且数据全保留。仅「历史上用 debug 密钥签的旧装机」需要最后一次 `pm uninstall`；README 补了构建与例外说明 |
| F-34 | 中 | ✅ 已测（记录口径） | `/v1/audio {"mute":true}` 返回的 `restore:3` 表示静音会在几分钟后自动解除（保护性恢复音量），长流程（连续多支激励视频）中途会重新出声，容易被误判为「静音失效」 | 不改行为（自动恢复本身是保护）；在 README、requirements 与 skill 里写明「长流程每段操作前补发一次 `{"mute":true}`」，实跑汽水音乐 4 支广告时即按此做 |
| F-35 | 低 | ✅ 已测（降级记录） | Lynx/Canvas 类 App（汽水音乐 `com.luna.music`，`LynxOverlayDialog`）`/v1/ui` 节点树 text 全空，`android_ui_find(text=…)`、`wait`、`assert` 这类文本步骤全部空跑；纯 a11y 下只能截图 + 坐标 | 不改代码（属宿主 App 无文本节点，非桥缺陷）；口径写入 README 的「通道口径」：这类应用 `channel=a11y` 仍可点，但定位必须坐标 + 截图核对。顺带记录：整轮纯 a11y（ADB 关闭）操作未见该 App 的任何检测/警告提示 |


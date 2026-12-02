# android-mcp

一个 MCP 服务端，让任意 MCP 客户端通过**两条可互换的通道**驱动一台 Android 手机——读屏、点击、滑动、输入、截图：

1. **ADB 通道**：不用装任何 App，任何开了调试的设备都能用。
2. **局域网无障碍桥**：一个小的伴随 APK（`AndroidMcpBridge`），把 AccessibilityService 通过 HTTP 暴露在局域网里。**关掉 USB 调试也能用**。

之所以保留两条通道，是因为任何一条都不通吃：有些 App 在 `adb_enabled=1` 时拒绝运行，另一些检测到无障碍服务就自我禁用。路由按「每个包一份 profile」选通道，并如实报告本次实际用了哪条。

> 本仓库**不含任何个人数据**：没有账号名、设备序列号、令牌或应用清单，所有示例都是占位符。

## 目录结构

```
android-mcp/
├─ src/android_mcp/        # Python MCP 服务端
│  ├─ server.py            # FastMCP 入口与工具注册
│  ├─ channels/adb.py      # adb exec-out / input / am / pm / dumpsys
│  ├─ channels/a11y.py     # 访问桥 APK 的 HTTP 客户端
│  ├─ router.py            # profile 策略 + 通道选择 + 回退
│  ├─ discovery.py         # mDNS 浏览、UDP 广播、adb forward 兜底
│  ├─ uimodel.py           # uiautomator XML 与无障碍 JSON 共用的节点模型
│  └─ profiles.py          # 按包的能力标签
├─ android/                # AndroidMcpBridge（Kotlin，无第三方依赖）
├─ skills/android-mcp/     # 给其它 AI Agent 用的配套 skill
├─ docs/requirements.md    # 设计与通道矩阵
├─ scripts/                # 构建 / 安装 / 文档生成脚本
├─ .github/workflows/      # 打 tag 自动出 release
```

## 环境要求

- Python 3.11+（仓库用 `uv` 管理：`uv sync`）
- Android SDK platform-tools（`adb` 在 PATH 里，或设 `ANDROID_ADB_PATH`）
- 桥需要 Android 8.0+ 设备（截图需 Android 11+）

## 安装

本服务端**只从源码安装，不发 PyPI、不发 npm**（所以也没有 `npx` 这一层）。`uv` 会按 `pyproject.toml` 建独立环境并装好依赖。

```bash
git clone https://github.com/FanchangWang/android-mcp.git
cd android-mcp
uv sync
```

三种用法按需要挑一种：

```bash
# 1) 临时跑一次（不写全局命令，最干净）
uv run android-mcp

# 2) 装成全局命令 android-mcp（可编辑模式，git pull 后自动用新代码）
uv tool install --editable .

# 3) 只在其它目录调用这份代码
uv run --directory /path/to/android-mcp android-mcp
```

升级：`git pull`。可编辑安装无需重装；如果装的是不可编辑模式，重跑 `uv tool install --force .`。

`uv tool install` 的二进制落在 `~/.local/bin`（Linux/macOS）或 `%USERPROFILE%\.local\bin`（Windows），该目录需要在 PATH 里。

MCP 客户端（Claude Desktop / Cursor / Codex 等）里这样配：

```json
{
  "mcpServers": {
    "android": {
      "command": "uv",
      "args": ["run", "--directory", "C:/Users/me/code/android-mcp", "android-mcp"],
      "env": {
        "ANDROID_BRIDGE_HOST": "192.168.1.20",
        "ANDROID_BRIDGE_PORT": "8765",
        "ANDROID_BRIDGE_TOKEN": "<手机屏幕上那个>"
      }
    }
  }
}
```

用全局命令时把 `command` 换成 `android-mcp`、`args` 留空即可。stdio 必须直通，别在中间套 `| tee` 或缓冲层。

## 配套 Skill（给其它 AI Agent）

光有工具名，别的 AI 仍然不知道「先 dump 再 tap」「两条通道什么时候选哪条」「哪些权限必须人点」。`skills/android-mcp/` 就是把这些经验固化下来的说明文件，装到 agent 的 skill 目录后它会在合适的任务里自动加载：

```bash
uv run python scripts/install_skill.py                 # 默认 ~/.agents/skills
uv run python scripts/install_skill.py --target claude   # ~/.claude/skills
uv run python scripts/install_skill.py --target project  # 当前目录 .claude/skills
uv run python scripts/install_skill.py --dest D:/skills  # 任意目录
uv run python scripts/install_skill.py --link --force    # 软链到仓库，改文档即时生效
```

结构是 `SKILL.md`（入口 + 核心工作流 + 失败码处置）加 `references/{tools,channels,permissions,troubleshooting}.md`。其中 `tools.md` 由 `scripts/gen_skill_docs.py` 从 `server.py` 的工具注册表生成，`--check` 会在 CI 里比对，工具改了文档没改就让构建失败，避免 skill 教 AI 调不存在的工具。

## 快速开始

```bash
uv sync

# 1. 纯 ADB 模式
adb devices
uv run android-mcp            # stdio MCP 服务端

# 2. 构建并安装桥
pwsh scripts/build_apk.ps1
pwsh scripts/install_bridge.ps1 -Serial <serial>

# 3. 在手机上开启服务（一次即可）
#    设置 > 无障碍 > AndroidMcpBridge > 打开
#    Android 13+ 可能还需要：应用信息 > ⋮ >「允许受限设置」

# 4. 授予可选的系统设置写权限（一次性，需要 ADB 开着）
adb shell pm grant com.androidmcp.bridge android.permission.WRITE_SECURE_SETTINGS

# 5. 从手机屏幕读到局域网令牌，写进 .env
#    （令牌存在应用私有目录，没有 root 时 adb 读不到）
```

`scripts/install_bridge.ps1` 会替你完成第 2–4 步，然后打开 App 让令牌可见。

## 配置

把 `.env.example` 复制成 `.env`，按需填写。APK 不会读取 `.env` 里的任何东西。

| 变量 | 含义 |
|---|---|
| `ANDROID_ADB_PATH` | `adb` 不在 `PATH` 时的完整路径 |
| `ANDROID_SERIAL` | 接多台设备时的默认设备 |
| `ANDROID_BRIDGE_HOST` / `_PORT` / `_TOKEN` | 固定指定一个桥，跳过自动发现 |
| `ANDROID_MCP_ARTIFACTS` | 截图与 dump 输出目录（默认 `./artifacts`） |
| `ANDROID_MCP_ALLOW_SHELL` | 设为 `1` 才暴露 `android_shell`（且只允许白名单前缀） |
| `ANDROID_MCP_PROFILE_DIR` | 按包 profile 的存放目录（默认 `~/.android-mcp/profiles`） |
| `ANDROID_AUTO_WAKE` | 设为 `0` 可关掉「每次触屏类工具前先唤醒」的默认行为 |

## 权限

桥离了无障碍服务就是废的，所以无障碍未开启时每个页面顶部都会出现一条横幅，写明「桥不可用」并给「去开启」；`/v1/health` 报告 `gate` 和完整的 `granted` 表，`android_permissions` 返回全貌。

手机界面按「职责」分四页，不再把同一批权限在两个地方各说一遍：

- **连接**：桥服务（运行状态、停止 / 启动、监听地址与端口）、无障碍服务（连接状态与入口）、PC 接入令牌（复制 / 轮换）、自检。
- **本机能力**：属于这个 App 的权限，按用途分三组——读屏与操作、应用与文件、通知与系统。每行说明讲「开了这个 PC 能做什么」，不重复申请方式；未授予时右侧直接给动作——能弹系统框的给「申请」，只能进设置页的给「去设置」。
- **PC 授权**：PC 能拿到的全部能力都列在这一页，分两组——「只能由 PC 发起」三项（`adb_wireless`、`developer_options`、`adb_pairing`）与「PC 也能申请」的本机能力（读屏、截图、通知、短信、悬浮窗…）。右侧只报「可用 / 不可用」，不给按钮；发起点在电脑那边，手机只负责确认。
- **设备**：行为开关（静音媒体、屏幕常亮、短信读取，改的是这台手机当下的状态）与只读的设备信息（机型、屏幕、屏幕状态）。

谁授的语义没有变：

- **本机权限（`scope=local`）**：这台手机上 App 的权限，用户自己在手机界面点一下就能给。
- **PC 可用能力（`scope=pc`）**：桥替电脑干活才需要的三项（`adb_wireless`、`developer_options`、`adb_pairing`）。它们改的是整台机器的调试开关、或要把配对码交给请求方，**只能由 PC 发 `/v1/permission/request`、用户在手机上确认**，所以界面只报状态、不提供主动开启的按钮。

| 权限 | 类别 | 谁授 | 获得方式 |
|---|---|---|---|
| `accessibility` | 必需 | local | 手动：设置 → 无障碍（PC 申请时返回 `manual_gate`） |
| `screenshot` | 可选 | local | 依附无障碍（`canTakeScreenshot`，API 30+），无需单独申请 |
| `post_notifications` | 可选 | local | 运行时弹框 |
| `battery_optimization` | 可选 | local | `ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS` 确认框（MIUI/HyperOS 会跳到厂商「耗电详情」页——选「无限制」） |
| `notification_listener` | 可选 | local | 手动：通知使用权页面 |
| `overlay` | 可选 | local | 手动：`ACTION_MANAGE_OVERLAY_PERMISSION` |
| `app_list` | 可选 | local | 安装即得：`QUERY_ALL_PACKAGES` 是包可见性声明，装完就有、不弹框。小米 13/HyperOS 上系统另加一次「获取应用列表」（`com.android.permission.GET_INSTALLED_APPS`）弹框，选「始终允许」；**用户总共只看到这一次**，不肯给时 `GET /v1/apps` 只返回调用方自己 |
| `file_access` | 可选 | local | 手动：`ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION`（Android 11+，读写共享存储） |
| `usage_stats` | 可选 | local | 手动：`ACTION_USAGE_ACCESS_SETTINGS`（使用情况访问，可看前台历史） |
| `install_packages` | 可选 | local | 手动：`ACTION_MANAGE_UNKNOWN_APP_SOURCES`（无 ADB 也能装 APK，仍需系统确认框） |
| `do_not_disturb` | 可选 | local | 手动：`ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS` |
| `sms` | 可选 | local | 运行时弹框（只声明 `READ_SMS`）。系统按权限组提示成「发送和查看短信」，实际只读 |
| `audio_mute` | 可选 | local | 普通权限，随 APK 安装生效 |
| `adb_wireless`、`developer_options` | 引导 | pc | 用户点同意后，APK 自动跳到「无线调试」页并代拨开关（回读 `adb_wifi_enabled` 确认）；`developer_options` 只送到开发者选项总列表，开关仍需人手拨 |
| `adb_pairing` | 引导 | pc | 用户点同意后，APK 自动跳到「无线调试」代点「使用配对码配对设备」，读出 6 位码与配对端口回传 PC，由 PC 执行 `adb pair`（PC 侧自动执行待接入，目前读到码返回 `state=pair_code`） |

PC 发起的权限申请走同一个审批界面，整批一起确认，而不是每个权限弹一次：

```
POST /v1/permission/request {"client_id":"android-mcp","items":[{"permission":"overlay","reason":"App 在后台时也能弹出审批界面"}]}
→ {"ok":true,"request_id":"pr-…","state":"pending_user"}
POST /v1/permission/status {"request_id":"pr-…"}
→ {"ok":true,"state":"finished","results":[…],"summary":{"granted":1,"denied":0,"pending":0}}
```

单条结果状态：`granted`、`denied_user`（用户在手机上拒绝）、`denied_system`（弹框或设置页没给授权）、`pending_manual`（设置页还需用户操作）、`manual_gate`（要先有无障碍）、`failed_launch`（后台启动被拦——给悬浮窗或让 App 留在前台）、`aborted`、`pair_code`（已读到配对码，附 `pair:{host,port,code}`）。限流：同一客户端+同一权限每分钟 1 次；同一客户端每 3 分钟最多 2 批。结果只存内存，重装或服务重启后旧 `request_id` 变 `not_found`。

审批界面每 1.2 秒轮询目标权限，而不是依赖 `onResume`，所以用户从设置页直接回 App 主界面（而不是回到审批页）时整批流程照样能收尾；90 秒没有授权则记 `pending_manual` / `denied_user` 并继续下一项。MIUI/HyperOS 上悬浮窗开关藏在两级列表里（应用列表 → 本应用），电池优化是厂商电源页，都用同一套「跳过去 + 回检」路径处理。

`android_permission_request(permissions=[…], reason=…)` 封装第一次调用；`android_permission_status(request_id)` 用来轮询。`android_audio(mute=True)` 只静音 `STREAM_MUSIC`，并记住静音前的音量供 `android_audio(mute=False)` 恢复。

## 桥的安全设计

- 首次启动生成 32 字节令牌。它**只在手机屏幕上**（主界面）显示，绝不进 mDNS/UDP 广播。
- 每个请求都要 `Authorization: Bearer <token>`。
- 服务只绑定局域网地址、拒绝非局域网来源，并可在界面上轮换令牌。
- 发现顺序：mDNS（`_android-mcp._tcp`）→ 45678 端口 UDP 广播 → `adb forward` 到 `127.0.0.1:8765` → 手工 `ANDROID_BRIDGE_HOST`。
- 服务声明了 `android:isAccessibilityTool="true"`。Android 14+ 会把*敏感*窗口（设置、银行类应用）的节点树对未声明此标记的服务隐藏；不加这个标记，`getWindows()` 能看到窗口但 `getRoot()` 返回 `null`。这是用户自装自动化工具的真实声明，不是在绕应用检查——也正是本应用不面向 Play 分发的原因。
- mDNS 在模拟器（NAT）或跨 VLAN 时不可见；这种情况下用 `adb forward tcp:18765 tcp:8765` 配 `ANDROID_BRIDGE_HOST=127.0.0.1` / `ANDROID_BRIDGE_PORT=18765`。
- 重装 APK 后 `enabled_accessibility_services` 会被清空，`scripts/install_bridge.ps1` 会重新写回。HTTP 服务本身由无障碍服务在连接时拉起。

## 屏幕与唤醒行为

睡着的手机表面接受点击、实际全吞掉；某些 ROM（HyperOS/MIUI）还会在几秒内自己断掉无线调试——自动化看起来像坏了，但每次调用都「成功」。两件事防住它：

- **桥自己维持亮屏，不涉及 ADB。** `keepAwake` 默认开启，三层协作：一次短暂的 `SCREEN_BRIGHT_WAKE_LOCK | ACQUIRE_CAUSES_WAKEUP` 点亮屏幕；一个 1×1、不可触摸的 `TYPE_ACCESSIBILITY_OVERLAY` 窗口带 `FLAG_KEEP_SCREEN_ON`（厂商省电策略认这个）；有 `WRITE_SECURE_SETTINGS` 时再把 `screen_off_timeout` 提到 30 分钟、`stay_on_while_plugged_in` 设为 AC/USB/无线。关掉时会把原值还原。
- **MCP 在触屏前先唤醒。** `ui_dump`、`tap`、`long_press`、`swipe`、`gesture`、`input_text`、`key`、`screenshot` 都会先查屏幕状态，需要时唤醒并解除非安全键盘锁。安全锁屏不去猜：直接返回 `locked` 与 `next_action`，绝不给假成功。设 `ANDROID_AUTO_WAKE=0` 可关闭。

用 Python 通过 `android_keep_awake(true|false)`（两条通道都支持）或 HTTP `POST /v1/keepawake {"enabled": true}` 控制；`/v1/health` 里报告 `keepAwake` 与 `screen.on`。

## 通道策略

每个包可以带一份 profile。当前设备状态与 profile 冲突时，路由直接拒绝执行，而不是临场发挥：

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

`channel` 取值 `adb` | `a11y` | `hybrid` | `manual`；`*_policy` 取值 `allowed` | `forbidden` | `unknown`。`hybrid` 表示：准备阶段用 ADB（安装、授权、开关调试），实际运行时用无障碍。

服务端**不会**隐藏无障碍服务、也不会伪装调试状态。两条通道都被拒时如实报告 `manual`——工具不去规避应用的安全检查。

Lynx / Canvas / 部分自绘页（如汽水音乐 `com.luna.music`）在无障碍树里**没有任何 text 节点**：`android_ui_dump` 能返回结构但 `text`/`desc` 全空，`android_find_nodes(text=…)`、`android_wait_for` 这类文本步骤会空跑。这类应用照样能走 `channel=a11y` 点击，但定位只能靠截图 + 坐标，脚本里不要写文本断言。

现在这条路径有两条兜底：`android_ocr(screenshot_id)` 把截图里的文字连同 bbox 一起吐出来（RapidOCR，模型随包安装、离线可用），`android_find_image(screenshot_id, template_path)` 用 OpenCV 在截图里找模板图并返回匹配框与中心点。两者都只读本地图片，拿到坐标后统一交给 `android_click_at(x, y, screenshot_id)` ——它校验 `sha256` 对应的那张图是否过期、是否被裁剪、屏幕尺寸/包名是否变过、坐标是否越界，任何一条不满足就报 `stale_observation` 而不是盲点。

`android_ui_dump` 现在会明确告知树可不可信：`empty_tree=true`（`nodeCount` 很小、根 bounds 全零）说明这页 dump 出来是空壳（微信前台常见 1 个节点），`truncated=true` 说明树被截断，`tree_ok=false` 时别再用文字找节点。等页面用 `android_wait_stable`（连续 `quiet_ms` 内包名、节点数、可见文本不变）而不是固定 sleep；连续两次 dump 都失败时它会返回 `dump_failed`，而不是空转到超时。

长流程里用 `android_audio {"mute": true}` 静音时注意：返回的 `restore` 表示静音会在几分钟后**自动解除**（保护性恢复音量），所以每段操作前要补发一次静音，而不是只在开头按一次。

## 工具

| 分组 | 工具 |
|---|---|
| 设备 | `android_device_list`、`android_device_use`、`android_bridge_discover`、`android_bridge_pair`、`android_channel_state`、`android_set_adb_enabled` |
| 权限 | `android_permissions`、`android_permission_request`、`android_permission_status`、`android_audio`、`android_sms_list` |
| 视觉 | `android_screenshot`、`android_screenshot_crop`、`android_ui_dump`、`android_find_nodes`、`android_wait_for`、`android_wait_stable`、`android_find_image`、`android_ocr`、`android_find_ocr_text`、`android_screen_info` |
| 输入 | `android_tap`、`android_click_at`、`android_node_action`、`android_long_press`、`android_swipe`、`android_gesture`、`android_input_text`、`android_key` |
| 应用 | `android_app_list`、`android_app_info`、`android_app_launch`、`android_app_stop`、`android_app_install`、`android_app_uninstall`、`android_permission_grant` |
| 系统 | `android_wake`、`android_keep_awake`、`android_unlock`、`android_notifications`、`android_logcat`、`android_shell` |
| 批量 / 策略 | `android_batch`、`android_profile_get`、`android_profile_set`、`android_profile_probe`、`android_preflight` |

`android_app_launch` 接受 `package`，可选 `activity`（`<pkg>/<activity>`）、`action`、`data`。给出 `action` + `data` 时走深链而不是启动图标，例如 `android.intent.action.VIEW` 配应用自己的 `scheme://…`；ADB 通道与桥（`/v1/launch`）都支持，所以快捷方式和桌面小部件的 intent 都能复现，不用回主屏。

只给 `package` 时，桥会自己解析候选组件：`getLaunchIntentForPackage` → LAUNCHER 组件 → MAIN 组件 → 已导出活动（优先名字含 Main/Home/Launcher/Splash），逐个试到成功为止，返回 `component`、`attempts`、`rescued`。国内不少 App（比如抖音商城的 `com.ss.android.ugc.livelite`）桌面图标是快捷方式、`getLaunchIntentForPackage` 返回 null，就靠这条兜底链起来。

`android_app_list(include_system, query)` 两条通道都给，但形状不同：ADB 只能按包名过滤（结果带 `note` 说明）；无障碍通道返回应用的 `package/label/component`（`GET /v1/apps`，`query` 支持中文名字过滤，`all=1` 列全部已安装包），所以**带 `query` 时优先走无障碍通道**。`android_app_stop` 在无障碍通道只能尽力清理后台（`KILL_BACKGROUND_PROCESSES`，Android 14 + MIUI 实测对本 App 进程无效、返回 `ok` 但 pid 不变），要真停请走 ADB 的 `am force-stop` 或先 `android_key("home")` 再停。包名冷启动别的 App 时 MIUI 会弹一次「启动应用」确认框，选「始终允许」后不再弹。

所有工具返回同一种信封，调用方可以机械地决定重试、换通道还是停下：

```json
{"ok": true, "channel": "a11y", "dump_id": "d-7f31", "artifact": "artifacts/shot-01.png",
 "screen": {"package": "com.example.app", "text_hint": "签到页"},
 "warnings": ["secure_window: screenshot unavailable"]}
```

失败时 `reason` 是 `adb_required`、`a11y_required`、`adb_forbidden_by_profile`、`a11y_forbidden_by_profile`、`secure_window`、`stale_dump`、`not_found`、`timeout`、`unauthorized`、`unsupported` 之一，并附人可读的 `detail`。

### 节点定位规则

- 每个视觉/输入调用都会返回 `dump_id`；回传它可在视图已经移动时得到 `stale_dump`，而不是点错。坐标点击也接受 `dump_id`。
- `text`/`desc` 默认按子串匹配，并做字形归一化（`Wi‑Fi` 等同 `Wi-Fi`）。要精确匹配用 `exact=true`，要正则用 `regex=true`。
- 命中多个时返回 `ambiguous` 与候选，用 `ref` 或 `index` 指定。
- Compose/Material 工具栏标签有时带零宽 bounds。路由会回溯到包含该标签的最小可点击祖先，所以 `tap(text=...)` 仍能落在整行上。

## 限制

- `FLAG_SECURE` 窗口两条通道都截不到；状态只能从节点树读。截图会如实报「不可用」，不会报成功。
- PIN/图案锁屏仍需要人解锁一次；默认开常亮正是为了让它别在跑批期间出现。如果手机已经在安全锁屏下睡着，HTTP 和 adb 都可能连不上，直到解锁。
- 把 `adb_enabled` 重新**打开**需要带 `WRITE_SECURE_SETTINGS` 的桥（部分 ROM 拒绝），否则得动手。
- 安装、卸载、强停、授权、logcat 只有 ADB 能做。
- `adb shell input text` 只支持 ASCII；其它文字走无障碍通道。

## 发布与签名

APK 由 GitHub Actions 在打 tag 时自动构建，不用本地打包发给别人：

```bash
git tag v1.0.0 && git push origin v1.0.0
```

`release.yml` 会：

1. 算 `android/` 子树的 git 哈希（`git rev-parse HEAD:android`），与上一个 `v*` release 里的 `android-tree.sha` 比对。
2. **相同且上一个 release 有 APK** → 直接复用那个 APK 挂到新 release，不重复编译（release 正文会写明复用自哪个 tag）。
3. 不同或找不到历史 → 用 CI 里的 keystore 编译签名版，`apksigner verify` 校验通过才上传。
4. `versionCode` 由 tag 现算（`major*10000 + minor*100 + patch`），不用手改 `build.gradle.kts`。

已发布的版本在 [Releases](https://github.com/FanchangWang/android-mcp/releases) 页，每个版本带 `AndroidMcpBridge-<tag>-release.apk`、`SHA256SUMS` 与 `android-tree.sha`。

签名材料：`android/app/release.keystore` 随仓库公开提交（同一签名的更新才能覆盖安装），**口令不入库**——本地放 `android/keystore.properties`（已 git 忽略），CI 侧用仓库 Secrets：`ANDROID_KEYSTORE_BASE64`、`ANDROID_KEYSTORE_PASSWORD`、`ANDROID_KEY_PASSWORD`、`ANDROID_KEY_ALIAS`。

> keystore 公开不等于可签名：没有口令拿不到私钥。但口令一旦泄露，别人就能签出「看起来是同一位发布者」的 APK，所以口令只留在本地与 Secrets 里。

### 本地构建：debug 与 release 同签名

`android/app/build.gradle.kts` 里 `debug` 也复用 `signingConfigs.release`，所以：

```
cd android
.\gradlew.bat assembleDebug assembleRelease
adb install -r app\build\outputs\apk\debug\app-debug.apk      # 可覆盖已装的 release
adb install -r app\build\outputs\apk\release\app-release.apk  # 也能覆盖已装的 debug
```

两种包证书指纹一致（`CN=android-mcp bridge`，`SHA-256 e958a487…`），覆盖安装不会丢无障碍勾选、token 和已授权状态——真机联调不用为了签名再卸载一次。

例外：如果机器上装的是**历史上用 debug 密钥签的那版**（2026-11-28 之前构建的），因为签名不同，最后一次仍需 `adb uninstall com.androidmcp.bridge` 再装；此后 debug/release 就能随意互换。卸载会重置 token（要到 App 首页重新抄一份填进 `ANDROID_BRIDGE_TOKEN`）与 16 项授权状态，MIUI 的「启动应用」白名单也会失效、需要重新允许一次。

## 许可

MIT

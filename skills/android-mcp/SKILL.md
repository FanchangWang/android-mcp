---
name: android-mcp
description: 通过 android-mcp MCP 服务操作一台真实 Android 手机——读界面树、按节点或坐标点击、输入、截图、装卸载应用、批量跑 UI 流程、申请权限、查看日志。当任务需要「在手机上点/看/装/跑」时使用；纯代码问题、纯接口设计问题不需要。
---

# android-mcp 使用手册

本 skill 配套 `android-mcp` MCP 服务使用：服务端在电脑上（Python），手机端是一个带无障碍服务的桥 APK（`AndroidMcpBridge`），服务通过两条通道操作同一台手机——`adb` 和 `a11y`（局域网 HTTP 桥）。

## 0. 开工前先看状态

1. `android_device_list`：看有没有 adb 设备、局域网有没有发现桥。
2. `android_channel_state`：看 `adb`/`a11y` 各自是否可用、`adb_enabled`、屏幕状态、前台包名。
3. `android_permissions`：只有 `a11y` 通道时先看 `gate`——`gate=open` 才能操作；否则先走 `android_permission_request(["accessibility"])`，让人去开无障碍。

不要在没看状态的情况下直接点按：通道不可用时任何点击都会以 `adb_required` / `a11y_required` / `device_offline` 失败，白耗一轮。

## 1. 核心循环：dump → find → act → 再 dump

```
android_ui_dump            → dump_id
android_find_nodes(text=…) → 命中的 ref
android_tap(ref="…", dump_id="…")
android_ui_dump            → 确认界面真的变了
```

三条铁律：

- **每次操作后重新 dump**。不要拿上一次的 `dump_id` 连点两个不同控件，界面一变就会 `stale_dump`。
- 定位优先用 `node_action`（原生 Action，不注入手势），其次 `ref` + `tap`，再是 `text`/`desc`/`id`，最后才是坐标。坐标点击要用 `click_at` 带上产生坐标的那张 `screenshot_id`。
- 命中多个时用 `index` 或更精确的 `text` + `exact=true`；别猜第一个。

`ui_dump` 返回里先看三个字段再决定下一步：

- `empty_tree=true`（`nodeCount` 很小、根节点 bounds 全零）：树不可信，换截图走 `android_ocr` / `android_find_ocr_text`，或用模板图 `android_find_image`。
- `truncated=true`：树被截断，只信 `ref` 命中的部分，别假设「没找到就是不存在」。
- `tree_ok=false` 时不要继续按文字找节点，`find_nodes` 一定空。

**WebView / 自绘界面怎么办**

微信这类应用的前台页面经常 dump 出来只有 1 个节点：

```
android_screenshot()                      → screenshot_id + sha256
android_ocr(screenshot_id="s_…")          → 带 bbox/center 的文字行
android_click_at(x=…, y=…, screenshot_id="s_…")
```

图标类目标（首页金刚区、底部 tab）用模板图更稳：先截一张干净图，把图标裁成模板存下来，之后 `android_find_image(screenshot_id, template_path)` 拿 bbox/center，再 `click_at`。模板匹配的是像素，页面换肤/换分辨率就会失效，所以要配 `wait_stable` 或页面指纹做前置校验。

**等页面别用固定 sleep**

```
android_wait_stable(quiet_ms=800, timeout_ms=10000)
```

它连续要求「包名 + 节点数 + 可见文本」不变；返回 `stable=false` 时看 `reason`：`empty_tree` 是树不可信，`dump_failed` 是连 dump 都失败（视频/安全窗口），`timeout` 是还在动。

**判断「点完有没有到目标页」别只看某段文字在不在**。a11y 树只含当前可见节点，同一个页面停在不同的滚动位置，命中的节点集合就不同——目标文字在上方被滚出屏幕时，`find_nodes` 一定空，很容易误判成「没点动」。用这三样判断：包名/activity 变了、当前页的固定标题或首个 section 在、tab 的 `selected`/`checked` 态。拿不准就截图看一眼。

## 2. 通道怎么选

| 场景 | 通道 |
|---|---|
| 装/卸载、force-stop、logcat、`WRITE_SECURE_SETTINGS` 授权、`shell`（白名单） | 只能 `adb` |
| 中文输入、多指手势、读结构化通知 | `a11y`（adb 输入非 ASCII 会失败） |
| 截图、点击、滑动、dump、找节点、按 keycode | 两条都行，让 router 自己选 |

`android_device_use(device, channel)` 手动指定；不指定时按 profile 策略自动选。看到 `adb_forbidden_by_profile` / `a11y_forbidden_by_profile` 说明设备状态与 profile 冲突——**先修状态或改 profile，不要盲目重试**。

细节见 `references/channels.md`。

## 3. 权限：哪些能自动，哪些必须人点

- `accessibility` 是整个桥的开关，必须人工在系统设置里打开；`a11y` 通道所有能力都依赖它。
- `adb_wireless` / `adb_pairing` / `developer_options` 是引导类：`android_permission_request` 会在手机上弹审批窗，用户点「同意」后，APK 会自己跳页、代拨开关或代读一次性配对码。
- `adb_pairing` 的结果是 `state=pair_code`，带 `pair:{host,port,code}`；电脑侧据此执行 `adb pair`。配对码 5 分钟有效、每次随机，不要缓存复用。
- 敏感权限（悬浮窗、通知读取、电池优化）必须由用户自己勾选，不要替用户决定。

完整权限表与状态语义见 `references/permissions.md`。

## 4. 失败码处置

| `reason` | 含义 | 怎么办 |
|---|---|---|
| `stale_dump` | `dump_id` 过期 | 重新 `android_ui_dump` 再点 |
| `stale_observation` | 截图过期/被裁剪/屏幕尺寸或包名变了/坐标越界 | 重新截图，用新的 `screenshot_id` |
| `unknown_screenshot` | `screenshot_id` 不存在（重启后旧 id 全失效） | 重新 `android_screenshot` |
| `ocr_unavailable` | OCR 依赖没装或模型启动失败 | 本机 `uv sync`；或退回 `ui_dump`/模板图 |
| `template_not_found` | 模板图路径不存在或格式不支持 | 检查绝对路径，只收 png/jpg/webp |
| `permission_required` | 短信开关未开或 `READ_SMS` 未授予 | 手机「能力」页开开关，或走 `android_permission_request(["sms"])` |
| `ambiguous` | 选择器命中多个 | 加 `index` / `exact` / 更长的 `text` |
| `not_found` | 树里没有这个节点 | 先 `wait_for`，再 `scroll`，最后考虑坐标 |
| `timeout` | 等待条件未在时限内满足 | 看是慢还是没发生；必要时截图确认 |
| `locked` | 锁屏中 | `android_unlock`（无 PIN 时可用），有 PIN 只能请人 |
| `secure_window` | 当前页面禁止截屏 | 只能读节点树，不要反复要截图 |
| `unauthorized` | 桥 token 不对 | token 只在手机屏幕上，问用户要 |
| `adb_required` / `a11y_required` | 该操作需要另一条通道 | 换通道或补前提，别重试同一个调用 |
| `device_offline` | 两条通道都不可用 | 先 `android_device_list` / `android_bridge_discover` |
| `unsupported` | 参数或能力不支持 | 读 `detail`，换等价做法 |

更多现象级排查见 `references/troubleshooting.md`。

## 5. 常用配方

**打开一个应用并等首屏**

```
android_app_launch(package="com.example.app")
android_wait_for(package="com.example.app", timeout=8)
android_ui_dump()
```

小米/HyperOS 上首次用包名拉起别的 App，ROM 会叠一个「启动应用：AndroidMcpBridge 想要打开 X，是否允许」确认框，这一步自动化点不掉时：截图确认 → 点「始终允许」（约 `(768,2174)` @1080×2400）→ 白名单记住，同一次安装内不再弹。**桥 APK 重装后白名单失效，会再弹一次**。

**按文字点按钮（跨版本稳妥写法）**

```
android_find_nodes(text="确定", clickable_only=true)
android_tap(text="确定", exact=true)
```

**滚动找目标**

```
for _ in range(5):
    if android_find_nodes(text="设置项", limit=1).get("count"): break
    android_scroll(direction="down", fraction=0.6)
```

**批量步骤（一次调用内串行）**

```
android_batch(steps=[
  {"tool": "android_tap", "args": {"text": "搜索"}},
  {"tool": "android_input_text", "args": {"text": "咖啡"}},
  {"tool": "android_key", "args": {"key": "enter"}},
])
```

**截图**

`android_screenshot()` 返回图片 + 信封（`screenshot_id`、`sha256`、`size`、`rotation`、`package`、`artifact` 路径、`secure` 是否被禁）。`region=[left,top,right,bottom]` 可只截局部，但**局部图不能用于 `click_at`**；页面禁截时返回 `secure_window`，不要重试。

**短信（只读）**

`android_sms_list(since_id=…, limit=20, unread_only=false)` 需要手机上打开「能力 → 短信读取」且 `READ_SMS` 已授予，否则返回 `permission_required`。正文只回给调用方，不写进桥日志；不要用它做验证码自动填充，除非用户针对具体任务明确要求。

**点按时长**

`android_tap` / `android_click_at` 的 `duration_ms` 默认 100，范围 60–300。桥会把实际生效值夹到 60–300 再回传（传 10 会返回 `duration_ms=60`）。默认值已经在大多数 ROM 上能触发短按；底部手势区的单点仍可能被系统接管，这种情况优先 `node_action` 或 `swipe` 小位移。

**`node_action` 的成败要读 `used_ref`**

Compose 把文字标签暴露成独立节点，可点的是它外层容器，所以按文字 ref 点会 `performAction=false`。桥对 `click`/`long_click` 会自动上溯到最近的可点祖先（最多 6 层），成功时返回 `used_ref`（真正命中的那个 ref）与 `hops`（上溯层数）。看到 `used_ref` 与入参 `ref` 不一致是正常的，不要当成点错。

两种情况会失败，且都不该重试：

- `node_not_actionable` 且 `hops=0/…`：目标节点**没有任何可点祖先**（纯展示文字），改用 `tap` 坐标或 `click_at`。
- 目标本身是**已经选中的**底部 tab / 导航项：Compose 对已选项不暴露 click，直接 `node_not_actionable`，这是预期行为，说明你已经在那一页。

`stale_dump` 说明你拿旧 `dump_id` 去点新界面，重新 `ui_dump` 再解析 ref——ref 编号是同一次 dump 内有效的相对编号，跨 dump 复用一定错位。

## 6. 边界

- 不替用户同意高风险权限，不绕过应用自身的拒绝策略，不做反检测/隐藏。
- 不改系统设置里的安全项（锁屏密码、账号、设备管理），除非用户明确要求且步骤可见。
- 大范围遍历（几百次点击）先跑 3~5 步验证流程再放大，避免把手机点进未知状态。
- 手机是共享资源：任务结束前把改过的开关（无线调试、媒体静音、常亮）恢复原状，或明确告诉用户没恢复。

## 7. 参考文件

- `references/tools.md`：全部工具、参数、默认值（由 `scripts/gen_skill_docs.py` 从 `server.py` 生成，勿手改）
- `references/channels.md`：两条通道的能力矩阵、profile 策略、降级规则
- `references/permissions.md`：权限 id、审批流程、状态值
- `references/troubleshooting.md`：常见现象 → 原因 → 处理

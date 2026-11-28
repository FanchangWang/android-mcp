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
- 定位优先用 `ref`，其次 `text`/`desc`/`id`，最后才用坐标。坐标只适合「树里没有可点节点」的情况（如自绘容器、游戏画面）。
- 命中多个时用 `index` 或更精确的 `text` + `exact=true`；别猜第一个。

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

`android_screenshot()` 返回图片 + 信封（`artifact` 路径、`secure` 是否被禁、`blank` 是否全黑）。`region=[x,y,w,h]` 可只截局部；页面禁截时返回 `secure_window`，不要重试。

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

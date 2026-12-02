# 通道矩阵与故障处置

## 1. 两条通道

| | `adb` | `a11y`（桥） |
|---|---|---|
| 依赖 | 电脑上的 adb + 调试开启 | 手机装桥、无障碍已开、同局域网 |
| 传输 | `adb shell` / `exec-out` | HTTP（默认 8765）+ Bearer |
| 免 ADB | ❌ | ✅ |
| 受前台窗口限制 | 否 | 是 |

## 2. 能力矩阵

| 能力 | adb | a11y | 说明 |
|---|---|---|---|
| dump / find / tap / long_press / swipe / key / scroll | ✅ | ✅ | 都可用；a11y 树通常更全 |
| `node_action` | ❌ | ✅ | 原生 Action，不注入手势；要求 `dump_id` 与 `ref` 同源 |
| `wait_stable` | ✅ | ✅ | adb 的 uiautomator 在视频/安全窗口上可能十几秒或失败 |
| `screenshot` + `screenshot_id` | ✅ | ✅ | 信封带 `sha256` / `size` / `rotation` / `package`，`click_at` 会校验 |
| `screenshot_crop` / `find_image` / `ocr` | ✅ | ✅ | 纯本地，不需要设备 |
| `sms_list` | ❌ | ✅ | 需手机开关 + `READ_SMS` |
| 非 ASCII 输入 | ⚠️ | ✅ | adb 只吃 ASCII，router 自动改走 a11y |
| 多指手势 | ⚠️ 降级 | ✅ | adb 拆成线性 swipe 并在 `warnings` 说明 |
| 装 / 卸载 / force-stop / logcat / shell | ✅ | ❌ | 桥的 `/v1/appstop` 只是尽力清后台，Android 14 + MIUI 实测 pid 不变 |
| 应用清单 | ⚠️ 仅包名过滤 | ✅ label + 启动组件 | 带文字 `query` 且有桥时优先 a11y |
| 按包名启动 | ✅ | ✅ | 桥会自解析候选组件，快捷方式类 App 也能起 |
| 开关 `adb_enabled` | ⚠️ 只能关 | ✅ | 关掉后 adb 自己回不来 |
| 通知 | 纯文本 | 结构化 | 要字段走 a11y |
| 解锁 | ✅ | ❌ | 有 PIN 仍需人 |

## 3. 路由规则

`android_device_use` 不指定 `channel`：

1. 有 profile 且 `channel` 不是 `auto` → 按 profile。
2. 该操作只有一条通道能做 → 直接选；另一条缺失报 `adb_required` / `a11y_required`。
3. 两条都能做 → 优先 adb（延迟低），不可用降级 a11y。

例外：`android_app_list` 带文字 `query` 时走 a11y（adb 只能匹配包名，结果会带 `note`）。

## 4. profile 策略

`adb_policy` / `a11y_policy` 取 `allowed | forbidden | unknown`：

- `forbidden`：router 不再用该通道，命中即 `adb_forbidden_by_profile` / `a11y_forbidden_by_profile`。这是**状态冲突**，不是临时错误——改 profile 或把设备改成期望状态。
- `unknown`：允许试探，跑完建议 `android_profile_probe` 落结论。

`android_profile_probe(package)` 会实测两条通道并给建议值，但**推断不出「App 是否检测并拒绝」**，那条要人观察一次再手填。profile 存 `~/.android-mcp/profiles/`（`ANDROID_MCP_PROFILE_DIR` 可改）。

## 5. 连不上

| 现象 | 处理 |
|---|---|
| `android_device_list` 两边都空 | 是否同网段（访客网络隔离）；桥是否在跑；`android_bridge_discover(timeout=5)` 会退到 UDP 与 `adb forward` |
| 有桥但 `unauthorized` | `ANDROID_BRIDGE_TOKEN` 不对；token 只在手机屏幕，问用户要，不要猜 |
| adb 有设备但 a11y 不可用 | 无障碍没开或被 ROM 杀了；`android_permissions` 看 `gate` |
| 刚动过无线调试就断 | 预期；用 `android_set_adb_enabled(true)` 或申请 `adb_wireless` 恢复；都没有就请人按手机 |
| mDNS 看不到（模拟器/跨 VLAN） | `adb forward tcp:18765 tcp:8765` + `ANDROID_BRIDGE_HOST=127.0.0.1` / `ANDROID_BRIDGE_PORT=18765` |

## 6. 点不中

| 现象 | 处理 |
|---|---|
| `stale_dump` | 界面已变，重新 `ui_dump`。最常见是上一步点击触发了页面切换而你复用了旧 id |
| `ambiguous` | 加 `index` / `exact=true`，或换 `desc` / `id`；先看 `find_nodes` 的 `bounds` 再决定 |
| `not_found` | 先 `wait_for(text=…, timeout=5)`，再逐屏 `scroll`；长列表会记住上次滚动位置，必要时先上拉复位 |
| 点到标题或整页容器 | 筛行要求「可点击 + 子树含目标文字 + 高度 120~520px + 宽度不超屏宽」 |
| 自绘页（游戏、视频、Flutter/Unity、Lynx）树是空壳 | 截图 + 坐标；文字找不到不代表不存在 |

## 7. 屏幕与锁

| 现象 | 处理 |
|---|---|
| 息屏后调用都「成功但没效果」 | 先常亮再开跑；桥默认 `keepAwake` 开，别中途关 |
| 无线 adb 几分钟后掉线 | HyperOS 息屏即断，亮屏自动重连（同 guid，不用重新配对） |
| 有 PIN 锁屏 | `android_unlock` 只能 dismiss keyguard；PIN 必须人工，工具返回 `locked` + `next_action` |
| 截图全黑 | `FLAG_SECURE` 页面，只能读节点树，不要反复要图 |

## 8. 装包之后

| 现象 | 处理 |
|---|---|
| 无障碍勾选丢失 | 重设 `accessibility_enabled 1` + `enabled_accessibility_services com.androidmcp.bridge/com.androidmcp.bridge.BridgeAccessibilityService`，等 5 秒 |
| 首页显示「无障碍正在重连」 | 正常，几秒后自动恢复 |
| `/v1/apps` 只有 1 条 | 小米「获取应用列表」没给，去审批页同意一次 |
| 冷启动别的 App 弹「启动应用」 | 选「始终允许」；重装后白名单失效会再弹 |

# 通道矩阵与 profile 策略

## 两条通道

| | `adb` 通道 | `a11y` 通道 |
|---|---|---|
| 依赖 | 电脑上的 adb + USB/无线调试 | 手机装 `AndroidMcpBridge`、无障碍已开、与电脑同局域网 |
| 传输 | `adb shell` / `adb exec-out` | HTTP（默认 8765），Bearer token |
| 不需要电脑 | ❌ | ✅（可跨网段只要路由通） |
| 锁屏、应用切后台 | 仍可操作 | 受前台窗口限制 |

## 能力矩阵

| 能力 | adb | a11y | 说明 |
|---|---|---|---|
| dump / find / tap / long_press / swipe / key / scroll | ✅ | ✅ | 首选 adb，快且稳 |
| `node_action`（原生 Accessibility Action） | ❌ | ✅ | 不注入手势，底部手势区、长按判定、WebView 里比坐标点击可靠；要求 `dump_id` 与 `ref` 同源 |
| `wait_stable` | ✅ | ✅ | 界面指纹不变即稳定；adb 的 uiautomator 在视频/安全窗口上可能一次就要十几秒甚至失败 |
| `screenshot` + `screenshot_id` | ✅ | ✅ | 信封带 `sha256`/`size`/`rotation`/`package`；`click_at` 校验这些值 |
| `screenshot_crop` | ✅ | ✅ | 纯本地裁剪，不需要设备 |
| `find_image`（OpenCV 模板匹配） | ✅ | ✅ | 纯本地读图；坐标是原图像素，交给 `click_at` |
| `ocr` / `find_ocr_text`（RapidOCR） | ✅ | ✅ | 纯本地；树为空（WebView）时的兜底 |
| `sms_list`（只读收件箱） | ❌ | ✅ | 需手机开关 + `READ_SMS`；正文不写桥日志 |
| 输入中文等非 ASCII | ⚠️ | ✅ | adb 的 `input text` 只吃 ASCII，router 会自动改走 a11y |
| 多指手势 | ⚠️ 降级 | ✅ | adb 会拆成线性 swipe，并在 `warnings` 里说明 |
| 截图 | ✅ | ✅ | 禁截页（`secure_window`）两边都拿不到 |
| 装 / 卸载 / force-stop / logcat / shell（白名单） | ✅ | ❌ | a11y 只有 `/v1/appstop`（`KILL_BACKGROUND_PROCESSES`），Android 14 + MIUI 实测对目标进程无效（返回 `ok`，pid 不变）；真停必须走 adb `am force-stop` |
| 应用清单（`android_app_list`） | ⚠️ 只能按包名过滤 | ✅ label + 启动组件 | a11y 走 `/v1/apps`（`query` 支持中文名字，`all=1` 列全部包）；**带 `query` 且有桥时优先 a11y** |
| 按包名启动 | ✅ | ✅ | a11y 会自己解析候选组件，快捷方式类 App 也能起来；MIUI 首次会弹「启动应用」确认框，选「始终允许」后不再弹 |
| `WRITE_SECURE_SETTINGS` 授权 | ✅ | ❌ | `android_permission_grant` |
| 开关 USB 调试（`adb_enabled`） | ⚠️ 只能关 | ✅ | 桥可写 secure settings，关掉后 adb 自己回不来 |
| 通知列表 | 文本 | ✅ 结构化 | 要字段（包名、时间、标题）用 a11y |
| 唤起应用 / 唤醒屏幕 / 常亮 | ✅ | ✅ | |
| 解锁 | ✅ | ❌ | 有 PIN 仍需人 |

## 路由规则

`android_device_use` 不指定 `channel` 时：

1. 有 profile 且 profile 的 `channel` 不是 `auto` → 按 profile。
2. 该操作只有一条通道能做 → 直接选那条，另一条不可用时报 `adb_required` / `a11y_required`。
3. 两条都能做 → 优先 `adb`（延迟低），adb 不可用降级到 `a11y`。

例外：`android_app_list` 带 `query` 时不按上面的顺序——adb 只能匹配包名（返回里会带 `note`），标签匹配只有桥能做，所以有 `query` 且桥可用时走 a11y。按包名查用 adb 更快。

profile 里的 `adb_policy` / `a11y_policy` 取值 `allowed | forbidden | unknown`：

- `forbidden`：router 不会再用这条通道，命中即 `adb_forbidden_by_profile` / `a11y_forbidden_by_profile`。这是**状态冲突**信号，不是临时错误——要么改 profile，要么让设备变成 profile 期望的样子。
- `unknown`：还没验证过，允许试探，失败后建议 `android_profile_probe` 落一个结论。

## profile 的用途

有些应用会对无障碍或 adb 做检测、拒绝、或干脆黑屏。`android_profile_set` 把「这个包只能/不能走哪条通道、是否禁截屏、输入方式」记下来，后续 `android_preflight(package)` 先检查前提，避免跑到一半才发现不可行。

- `android_profile_probe(package)` 会实测两条通道并给出建议 profile；但**拒绝策略推断不出来**，那一条要人观察一次再手填。
- profile 存在 `~/.android-mcp/profiles/`（可用 `ANDROID_MCP_PROFILE_DIR` 改），是 JSON。

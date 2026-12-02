---
name: android-mcp
description: 通过 android-mcp MCP 服务操作一台真实 Android 手机——读界面树、按节点或坐标点击、输入、截图、装卸应用、跑 UI 流程、申请权限、看日志。当任务需要「在手机上点/看/装/跑」时使用；纯代码、纯接口设计问题不需要。
---

# android-mcp 使用手册

服务端在电脑（Python MCP），手机端是桥 APK，两条通道操作同一台手机：`adb` 与 `a11y`（局域网 HTTP）。

## 0. 开工前先看状态

1. `android_device_list`：有没有 adb 设备、局域网有没有发现桥。
2. `android_channel_state`：`adb` / `a11y` 各自可用性、`adb_enabled`、屏幕状态、前台包名。
3. `android_permissions`：只有 a11y 时先看 `gate`——`open` 才能操作；`locked` 先走 `android_permission_request(["accessibility"])`，让人去开。
4. `a11y` 不可用且 `android_bridge_discover` 能看到手机：`android_bridge_pair(host, port)`，手机上点「同意」即可，之后长期有效。不想阻塞 20 秒就传 `wait=0`，拿到 `request_id` 再调 `android_bridge_pair_status` 续查。已配对的可 `android_bridge_devices` 查、`android_bridge_revoke` 撤销。

不看状态就点，只会以 `adb_required` / `a11y_required` / `device_offline` 失败，白耗一轮。

## 1. 核心循环

```
android_ui_dump            → dump_id
android_find_nodes(text=…) → 命中的 ref
android_tap(ref="…", dump_id="…")
android_ui_dump            → 确认界面真的变了
```

三条铁律：

- **每次操作后重新 dump**。拿上一个 `dump_id` 连点两个控件一定 `stale_dump`。
- **定位优先级**：`node_action`（原生 Action，不注入手势）→ `ref` + `tap` → `text` / `desc` / `id` → 坐标。坐标必须用 `click_at` 并带上产生坐标的 `screenshot_id`。
- 命中多个用 `index` 或更精确的 `text` + `exact=true`，别猜第一个。

`ui_dump` 先看三个字段：

- `empty_tree=true`（`nodeCount` 很小、根 bounds 全零）：树不可信，换截图 + `ocr` / `find_image`。
- `truncated=true`：树被截断，只信 `ref` 命中的部分，别推断「没有就是不存在」。
- `tree_ok=false`：不要再按文字找，`find_nodes` 一定空。

**空树 / 自绘页（微信、汽水音乐）**

```
android_screenshot()                    → screenshot_id + sha256
android_ocr(screenshot_id="s_…")        → 带 bbox/center 的文字行
android_find_ocr_text(text="…", screenshot_id="s_…")  → 只要匹配的行，省掉手工过滤
android_click_at(x=…, y=…, screenshot_id="s_…")
```

图标类目标（金刚区、底部 tab）用模板图更稳：`android_find_image(screenshot_id, template_path)` 拿 bbox/center 再 `click_at`。模板匹配像素，换肤/换分辨率会失效，前置要配 `wait_stable` 或页面指纹。

**等页面不要固定 sleep**

```
android_wait_stable(quiet_ms=800, timeout_ms=10000)
```

连续要求「包名 + 节点数 + 可见文本」不变。返回 `stable=false` 看 `reason`：`empty_tree` 树不可信，`dump_failed` 连 dump 都失败（视频/安全窗口），`timeout` 还在动。

**判断「有没有到目标页」不要只看某段文字**。a11y 树只含当前可见节点，目标文字被滚出屏幕时 `find_nodes` 必空，容易误判成「没点动」。看三样：包名/activity 变了、当前页固定标题在、tab 的 `selected` / `checked` 态。

## 2. 通道怎么选

| 需求 | 只能走 |
|---|---|
| 装/卸载、`force-stop`、logcat、`pm grant`、`shell`（白名单） | `adb` |
| 中文等非 ASCII 输入、多指手势、结构化通知、`node_action` | `a11y` |
| 截图、点击、滑动、dump、找节点、keycode | 两条都行，让 router 选 |

`android_device_use(device, channel)` 可手动指定；不指定时按 profile。看到 `adb_forbidden_by_profile` / `a11y_forbidden_by_profile` 说明**设备状态与 profile 冲突**——改状态或改 profile，不要盲目重试。

能力矩阵、profile 字段、降级规则见 `references/playbook.md`。

## 3. 权限

- `accessibility` 是桥的总开关，必须人工在系统设置里打开，程序无法代开。
- `adb_wireless` / `developer_options` / `adb_pairing` 是引导类：用户在手机上点「同意」后，APK 自己跳页、代拨开关或代读一次性配对码。
- `adb_pairing` 返回 `state=pair_code` 带 `pair:{host,port,code}`，电脑侧据此 `adb pair`。码 5 分钟有效、每次随机，不要缓存。
- 悬浮窗、通知读取、电池优化这类敏感权限让用户自己勾，不要替他决定。

按 `scope` 区分：`local`（手机用户自己给）、`pc`（只能 PC 发起、手机确认）。完整表与状态语义见 `references/permissions.md`。

## 4. 失败码

| `reason` | 含义 | 处置 |
|---|---|---|
| `stale_dump` | `dump_id` 过期 | 重新 `ui_dump` 再点 |
| `stale_observation` | 截图过期/被裁剪/尺寸或包名变了/坐标越界 | 重新截图，用新 `screenshot_id` |
| `unknown_screenshot` | `screenshot_id` 不存在（重启后全失效） | 重新 `android_screenshot` |
| `ocr_unavailable` | OCR 依赖或模型未就绪 | `uv sync`；退回 `ui_dump` / 模板图 |
| `template_not_found` | 模板路径不存在或格式不支持 | 用绝对路径，只收 png/jpg/webp |
| `permission_required` | 短信开关未开或 `READ_SMS` 未授予 | 手机「设备」页开开关，或申请 `sms` |
| `ambiguous` | 选择器命中多个 | 加 `index` / `exact` / 更长的 `text` |
| `not_found` | 树里没有 | 先 `wait_for`，再 `scroll`，最后坐标 |
| `timeout` | 等待条件未满足 | 分辨「慢」还是「没发生」，必要时截图 |
| `locked` | 锁屏 | `android_unlock`（无 PIN）；有 PIN 只能请人 |
| `secure_window` | 页面禁止截屏 | 只读节点树，不要反复要图 |
| `unauthorized` | 桥令牌不对或被撤销 | 先 `android_bridge_pair` 重新配对；`paired_revoked` 说明手机侧撤销了这台电脑 |
| `adb_required` / `a11y_required` | 该操作需要另一条通道 | 换通道或补前提，别重试同一调用 |
| `device_offline` | 两条都不可用 | `android_device_list` / `android_bridge_discover` |
| `unsupported` | 参数或能力不支持 | 读 `detail`，换等价做法 |

现象级排查（连不上、点不中、屏与锁）见 `references/playbook.md`。

## 5. 常用配方

**打开应用并等首屏**

```
android_app_launch(package="com.example.app")
android_wait_for(package="com.example.app", timeout=8)
android_ui_dump()
```

小米/HyperOS 首次用包名冷启动别的 App 会弹「启动应用」确认框：截图确认 → 点「始终允许」→ 同一次安装内不再弹。**桥 APK 重装后白名单失效，会再弹一次。**

**按文字点按钮**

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
  {"tool": "tap", "args": {"text": "搜索"}},
  {"tool": "input_text", "args": {"text": "咖啡", "clear": true}},
  {"tool": "key", "args": {"key": "enter"}},
])
```

`tool` 写工具名（`android_tap`）或方法名（`tap`）都收，但只接受面向工具的方法：`device_use`、`bridge_pair` 这类会改全局通道的不进批次，私有方法一律 `unsupported`。

`android_input_text(clear=true)` 的语义分通道：a11y 的 `setText` 是整体替换，天然清空；adb 的 `input text` 是追加，会先按焦点输入框的长度退格，长度读不到时退固定 32 次并在 `warnings` 里说明——不要假设一定清干净了。

**截图**

`android_screenshot()` 返回图片 + 信封（`screenshot_id`、`sha256`、`size`、`rotation`、`package`、`artifact`、`secure`）。`region=[l,t,r,b]` 只截局部，但**局部图不能用于 `click_at`**；禁截页返回 `secure_window`，不要重试。

要放大局部再 OCR / 模板匹配，用 `android_screenshot_crop(screenshot_id, bbox)` 裁成小图（返回 `crop_id`）；裁过的图和 `region` 局部图一样，不能拿来 `click_at`。

**短信（只读）**

`android_sms_list(since_id=…, limit=20, unread_only=false)` 需要手机上「设备 → 短信读取」开关 + `READ_SMS`。正文只回给调用方、不写桥日志；不要做验证码自动填充，除非用户针对具体任务明确要求。

**点按时长**

`android_tap` / `android_click_at` 的 `duration_ms` 默认 100，范围 60–300，桥会把实际值夹到区间再回传。底部手势区的单点可能被系统接管，这种情况优先 `node_action` 或小位移 `swipe`。

**`node_action` 要读 `used_ref`**

Compose 把文字标签暴露成独立节点，可点的是外层容器，按文字 ref 点会 `performAction=false`。桥会自动上溯到最近可点祖先（最多 6 层），成功时返回 `used_ref` 与 `hops`；`used_ref` 与入参不同是正常现象。

两种情况失败且不该重试：`node_not_actionable` 且无可点祖先（纯展示文字，改用坐标）；目标本身是已选中的底部 tab（说明你已经在那一页）。

## 6. 边界

- 不替用户同意高风险权限，不绕过应用的拒绝策略，不做反检测/隐藏。
- 不改锁屏密码、账号、设备管理等安全项，除非用户明确要求且步骤可见。
- 大范围遍历先跑 3~5 步验证再放大，避免把手机点进未知状态。
- 手机是共享资源：任务结束前恢复改过的开关（无线调试、媒体静音、常亮），或明确告诉用户没恢复。

## 7. 参考文件

- `references/tools.md` — 全部工具、参数、默认值（由 `scripts/gen_skill_docs.py` 生成，勿手改）
- `references/permissions.md` — 权限 id、审批流程、状态值
- `references/playbook.md` — 通道矩阵、profile 策略、常见故障处置

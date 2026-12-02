# 通道与路由代码审计（1.4 收尾）

范围：`src/android_mcp/router.py`、`channels/adb.py`、`channels/a11y.py`、`uimodel.py`、`vision.py`、`ocr.py`，外加 `server.py` 的 48 个工具与 Router 方法签名的一致性核对。
方法：逐段读实现 + 针对可疑分支写回归用例（[`tests/test_guards.py`](../../../tests/test_guards.py)），不碰真机。
结论：签名面 48/48 对齐、无缺失参数；发现 9 处静默出错或语义缺口，已全部修复并补测。

## 主要发现（按风险排序）

1. **`android_input_text(clear=True)` 从未清空**。`Router.input_text` 只把 `clear` 原样回显，adb 通道的 `input text` 本就是追加，于是「清空再输入」实际变成「接在原文字后面」。a11y 通道的 `ACTION_SET_TEXT` 是整体替换，天然满足 clear，所以只有 adb 通道受影响——恰恰是最常见的纯 ADB 场景。
2. **`AdbChannel.state()` 的 0/1 错位**。旧实现把 `settings get global adb_enabled` 与 `development_settings_enabled` 的返回值按「第几个 0/1」认领；HyperOS 上 `adb_enabled` 返回 `null`，第二行的 `1` 就被认成 `adb_enabled=1`。后果是 `adb_policy=forbidden` 的 profile 在 adb 已经关掉时仍报 `adb_forbidden_by_profile`，或者反过来把「开发者选项还开着」当成 adb 还开着。
3. **节点索引越界被静默夹取**。`_resolve_target` 用 `matches[min(index, len-1)]`，传 `index=5` 而只有 3 个候选时点的是最后一个，调用方完全不知道点错了。
4. **`android_batch` 的方法白名单缺失，且示例写法对不上**。原来 `getattr(self, name)` 能命中任何 Router 方法，包括 `_dump_via`、`_select` 这类私有方法和 `batch` 自身（可递归）；同时 skill 示例写的是工具名 `android_tap`，路由层只认 `tap`，照抄示例每一步都返回 `unsupported`。
5. **adb 启动带 action/data 却无组件时把包名当 URI**。`am start -W -a VIEW <package>` 会把包名当成 URI 目标，结果不是报错就是起错应用。
6. **桥的非 JSON 响应直接抛 `ValueError`**。`/v1/sms` 与 `/v1/permission/status` 绕过了 `_json()` 的统一保护，200 但返回 HTML/空体时会漏出未捕获异常。
7. **`screenshot` 的元数据合并方向反了**。桥的 `X-Width/X-Height` 为 0 时 PNG 自己解析出的尺寸无法覆盖，留下 0×0 快照，后续 `click_at` 一律以 `stale_observation` 拒绝。
8. **重复执行策略检查**。`ui_dump` / `screenshot` / `input_text` / `app_launch` 先 `_guard()` 再 `_select()`，而 `_select()` 内部已经做了一次 `_guard()`，每次多一次设备状态读取。

## 判定为「不是 bug」的两处

- `tap(x, y)` 坐标分支不校验快照：这是有意的坐标直点逃生口，需要保护的调用方走 `android_click_at`（它有 `screenshot_id`、时效、尺寸、旋转、包名五重校验）。文档已写明。
- `screenshot` 把全黑图当 `secure`：桥的 `X-Secure` 目前恒为 `false`，禁截窗口在 `screencap` 下就是全黑图，所以 blank 兜底是必要的；本次只把告警文案改成「blank 或 secure」，不改变判定。

## 修复反馈区

| 编号 | 级别 | 复核结果 | 原因 | 修复说明 |
|---|---|---|---|---|
| F-36 | 高 | ✅ 已修 | `input_text(clear=True)` 只回显参数，adb 通道仍是追加输入 | 新增 `Router._clear_adb_field()`：从当前焦点可编辑节点读长度，`input keyevent 123` + 批量 `67` 退格，长度未知时退 32 次并回 warning；a11y 通道由 `ACTION_SET_TEXT` 整体替换，无需额外动作 |
| F-37 | 高 | ✅ 已修 | `AdbChannel.state()` 按「第几个 0/1」解析，`settings get` 返回 `null` 时 adb/开发者选项两项互相错位 | 命令输出改为 `ADB=` / `DEV=` / `WAKE=` / `LOCK=` 前缀协议，按前缀取值；非 `0/1` 一律记 `None`，不再猜 |
| F-38 | 中 | ✅ 已修 | `_resolve_target` 用 `min(index, len-1)` 夹取，越界索引静默点到最后一个候选 | 越界与负索引直接抛 `NOT_FOUND`（`index N is out of range (M matches)`），附候选与 `dump_id`；合法索引按原样取 |
| F-39 | 中 | ✅ 已修 | `android_batch` 用 `getattr` 命中任意 Router 方法，含私有方法与 `batch` 自身 | 新增模块级 `BATCH_TOOLS` 白名单（45 个面向工具的方法）；`_` 前缀、`state`、`device_use`、`bridge_pair` 与 `batch` 自身不可串；非白名单项记 `unsupported` 并按 `stop_on_error` 处理 |
| F-44 | 高 | ✅ 已修 | skill 里的 `android_batch` 示例写 `{"tool": "android_tap"}`，而路由层方法名是 `tap`，照抄示例每一步都会 `unsupported` | `batch` 接受 `android_` 前缀并剥离后再查白名单，两种写法都可用；`steps[].tool` 仍回显调用方原样写的名字便于对账 |
| F-40 | 中 | ✅ 已修 | adb `launch()` 在 action/data 且无 component 时把包名当 Intent URI | 该组合改为抛 `NOT_FOUND`，`next_action` 指向「补 `activity=` 或去掉 action/data」；组件可解析时行为不变 |
| F-41 | 低 | ✅ 已修 | `/v1/sms`、`/v1/permission/status` 未包 `response.json()`，非 JSON 响应漏出 `ValueError` | 两处补 try/except，统一转成 `INTERNAL: bridge returned non-JSON ...`，与 `_json()` 口径一致 |
| F-42 | 低 | ✅ 已修 | 桥 `X-Width/X-Height=0` 时 PNG 尺寸无法覆盖，留下 0×0 快照；blank 与 secure 在告警里混称 | 合并顺序改为「描述先落地、非零的桥值才覆盖」；`width/height/bytes <= 0` 时用 PNG 值；告警文案改为「blank or flagged secure」 |
| F-43 | 低 | ✅ 已修 | `ui_dump` / `screenshot` / `input_text` / `app_launch` 重复调用 `_guard()`（`_select()` 内部已调用） | 删除四处冗余调用，每次操作少一次设备状态读取；策略判定仍由 `_select()` 内的 `_guard()` 承担 |

## 回归

- `python -m unittest discover -s tests -t tests`：37 项全绿（含新增 8 项守卫用例）。
- `python scripts/gen_skill_docs.py --check`：`ok: skills/android-mcp/references/tools.md`。
- `server.py` 48 个工具与 Router 签名核对：0 处不匹配。

## 已知限制（未改）

- 桥的 `X-Secure` 恒为 `false`，禁截窗口只能靠「全黑图」间接判断；要真正报告 `secure` 需要 APK 侧检测 `FLAG_SECURE`，属下一轮 APK 改动。
- adb 通道 clear 依赖无障碍树读到焦点输入框的文本长度；读不到时只能退固定 32 次退格并明示 warning，不做「假装清空」。

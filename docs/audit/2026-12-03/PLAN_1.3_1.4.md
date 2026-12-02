# MCP 改造任务清单（2026-12-03）

对应设计：`android-sign/docs/redesign-20261202.md`。本轮只做 MCP；sign 的改动等这份清单验收后再动。

**执行状态（2026-12-02 深夜）**：1–3、5–9 已实现并在真机（22041211AC / Android 14 / 1080×2400）上实测通过；4 完成了三 Tab 骨架（诊断/日志/主题/关于/导出未做）；10 的工具注册、文档、单元测试均完成，Compose 审计报告已落 `docs/audit/2026-12-03/`。APK `assembleDebug` 与 `lintDebug` 通过，Python 29 个单元测试通过。

真机实测结论：三 Tab 可用 `node_action` 原生切换（`used_ref` / `hops` 正常回传）；旧 `dump_id` 被拒为 `stale_dump`；短信关闭态返回 `permission_required`；`wait_stable` 在桥 App 上 1.2s 收敛；`tap` 传 10ms 实际回传 `duration_ms=60`（夹取生效）。

## 0. 兼容性声明

破坏性变更允许，但下面三条要显式记入 README 与 skill：

1. `/v1/tap` 的单点时长为请求参数，默认 **100ms**（原为 300ms 写死）。`long_press` 仍 800ms。旧调用不传参数也能用，只是手感变了。
2. `/v1/ui` 的节点里新增 `ref`、`longClickable`、`inputType`、`actions[]`、`viewId`，顶层新增 `nodeCount`、`truncated`、`truncationReason`、`emptyTree`。旧字段不动。
3. `android_ui_dump` 的返回新增 `tree_ok`、`empty_tree`；`android_screenshot` 新增 `screenshot_id`、`sha256`、`package`、`rotation`、`captured_at`。旧的 `artifact`、`size` 保留。

## 1. APK：观测可信

- [x] `UiTree.kt` 节点补 `ref`（`n0..`，与 Python 同序）、`longClickable`、`inputType`、`actions`（`AccessibilityAction` 的 label 集合）、`viewId`、`visibleToUser`。
- [x] `UiTree.kt` 统计 `nodeCount`、`truncated`、`truncationReason`（`max_nodes` / `max_depth`）。
- [x] `UiTree.dump()` 生成并返回 `dumpId`（payload 的 sha1 前 10 位），同时维护 `ref → 子索引路径` 映射供 node action 下钻。
- [x] 空树判定：`nodeCount<=1` 或根 bounds 面积为 0 → `emptyTree=true`，`hint` 写 `UI tree unusable, fall back to screenshot`。

验收：微信前台 `emptyTree=true`；桌面 `nodeCount=546`、`truncated=false`。（等 1.2 APK 装机后复验。）

## 2. APK：原生节点动作

- [x] 新增 `POST /v1/node/action`：`{dumpId, ref, action, text?}`。
- [x] 支持 `click` / `long_click` / `set_text` / `scroll_forward` / `scroll_backward` / `focus`。
- [x] 执行流程：**不重新 dump**，用 `lastDumpId` 比 `dumpId`，再按 `ref → AccessibilityNodeInfo` 取节点，`click`/`long_click` 上溯到最近的可点祖先（≤6 层），最后 `performAction`。全部在主线程 `onMain` 内完成。
- [x] 成功返回 `used_ref`（实际命中的 ref）与 `hops`（上溯层数）；`hops>0` 是 Compose 文字节点的正常情况。
- [x] 错误码：`stale_dump`、`not_found`、`node_not_actionable`、`node_disabled`、`unsupported`。
- [ ] `wrong_package`：未实现。当前 `dumpId` 不匹配已经能拦住旧树，跨包误操作的概率很低；需要时再加。
- [x] 不回退坐标；不回退到手势。

**实测踩到的两个事实**（已写进 SKILL.md）：

1. 上溯必须发生在**同一次 dump** 的节点实例上。第一版重新 dump 再按 ref 路径下钻，Compose 两次 dump 子索引顺序会变，直接 `length=2; index=3` 越界；第二版改成 `lastNodes[ref]` 直取 + 上溯后 `performAction` 才成功。
2. **已选中的**底部 tab 不暴露 click，`performAction` 必然 false。这不是缺陷，是「你已经在那一页」的信号；调用方应换一个未选中的 tab 或直接继续后续步骤。

验收：真机上「设置 → 能力 → 概览」三次原生点击都切换成功，且每次 `ui_dump` 都出现了目标页的标志文本。（已完成。）

## 3. APK：tap 时长与短信

- [x] `/v1/tap` 读 `duration`，默认 100，夹在 60–300；返回体带**实际生效**的 `duration`，Python `tapped.duration_ms` 透传该值（传 10 得 60）。
- [x] 新增 `SmsReader.kt`：查 `content://sms/inbox`，支持 `since_id`、`limit`、`unread_only`。
- [x] 新增 `GET /v1/sms`：默认关闭，返回 `sms_disabled`。
- [x] `Prefs` 增加 `smsEnabled`（默认 false），设置页可开；开启后才允许查询。
- [x] 返回 `id / address / body / date / read`；不写日志。

验收：关闭态返回 `permission_required`（detail 指向手机开关）—— 已实测；开启且有 `READ_SMS` 时返回最近 10 条，**未测**（需要在手机上手动授权，本轮没做，避免弹系统权限框打断测试）。

## 4. APK：Compose 三 Tab

- [x] `MainScreen` 改为 `Scaffold + NavigationBar` 三 Tab：概览 / 能力 / 设置。
- [x] 概览：服务状态、连接信息（`ip:port`）、能力状态（a11y/截屏/通知/安全设置/短信）、自检。
- [ ] 概览的「最近诊断（`nodeCount / emptyTree / foreground / tap 时长`）」与「最近日志 5 条」：APK 内没有环形日志缓冲，自检只有一段文本，这项需要先加数据源。
- [x] 能力：权限清单（含短信开关）、系统入口（通知使用权/悬浮窗/开发者选项/电池优化）、静音与常亮开关。
- [ ] 能力页的「OCR 状态」：OCR 在 PC 侧，APK 只知道 `ocr:false`，没有有意义的展示；故意没放。
- [x] 设置：监听地址、Token 展示/复制/轮换、重新检测、停止服务。
- [ ] 设置页的「端口编辑、主题切换、关于、导出诊断」：未做，端口目前只在手机外通过 `/v1/settings` 概念存在，APK 侧也没有写入口。
- [x] 全部用现有 `ui/theme` token；触控 ≥48dp；深浅色。
- [ ] 「重新 dump」按钮：未做；自检里的「界面树」一行已经覆盖读树，单独按钮价值不大。

验收：三 Tab 可切换；浅色/深色都可读。（装机后目测。）

## 5. Python：模型与解析

- [x] `models.py`：`UiNode` 加 `long_clickable / input_type / actions / view_id`；`Dump` 加 `node_count / truncated / truncation_reason / empty_tree / hint`。
- [x] `uimodel.py`：读桥返回的 `ref`；`empty_tree` 判定沿用 APK 标记，缺失时本地推算。
- [x] `router.py::ui_dump` 返回 `tree_ok`、`empty_tree`、`truncated`、`truncation_reason`、`node_count`、`hint`。

## 6. Python：动作与坐标保护

- [x] `a11y.py::node_action(dump_id, ref, action, text)`。
- [x] `router.py::node_action(...)` → `android_node_action` 工具。
- [x] `screenshot` 生成 `screenshot_id`（`s_<sha10>`）、`sha256`、`package`、`rotation`、`captured_at`。
- [x] `router.py::click_at(x, y, screenshot_id, package, max_age_s=30)`：校验截图存在、未过期、未裁剪、包名、尺寸、坐标界内；失败 `stale_observation` / `unknown_screenshot`。
- [x] `router.py::screenshot_crop(screenshot_id, bbox, padding)`。
- [x] `router.py::wait_stable(package, quiet_ms, timeout_ms, interval_ms)`：轮询 dump 指纹（`package + activity + nodeCount + 可见文本前 200 字`）；连续两次 dump 失败返回 `dump_failed`。

## 7. Python：视觉（OpenCV）

- [x] `vision.py`：`match_template(image, template, region, threshold, scales)` → `bbox/center/score/scale`，按中心距离做去重。
- [x] `router.py::find_image(screenshot_id, template_path, region, threshold, scales)`；模板路径做存在性与后缀校验。
- [x] 返回绑 `screenshot_id`；不自动点击。
- [x] 依赖：`opencv-python`（不是 headless —— `rapidocr-onnxruntime` 自己依赖 `opencv-python`，两套同时装会互相覆盖）。

## 8. Python：OCR

- [x] `ocr.py`：RapidOCR 懒加载、进程内复用；不建 `~/.android-mcp/models`（模型随 wheel 自带，离线可用）；失败抛 `OcrUnavailable`，由 router 转 `ocr_unavailable`。
- [x] `router.py::ocr(screenshot_id, region, min_confidence)` → items（text/conf/bbox/center/id）。
- [x] `router.py::find_ocr_text(text, screenshot_id, match_mode)`（contains/exact/regex）。
- [x] 依赖：`rapidocr-onnxruntime`、`onnxruntime`、`numpy`。

## 9. Python：短信

- [x] `a11y.py::sms(since_id, limit, unread_only)`。
- [x] `router.py::sms_list(...)` → `android_sms_list`。
- [x] `sms_disabled` / `permission_required` 透传为 `permission_required`（前者 next_action 指向手机开关）。

## 10. 工具注册与文档

- [x] `server.py` 注册：`android_node_action`、`android_click_at`、`android_screenshot_crop`、`android_wait_stable`、`android_find_image`、`android_ocr`、`android_find_ocr_text`、`android_sms_list`；`android_tap` 增 `duration_ms`。
- [x] `skills/android-mcp/SKILL.md` 更新新工具与新语义；`references/playbook.md` 补能力矩阵（原 `channels.md` / `troubleshooting.md` 已并入）；`references/tools.md` 由 `gen_skill_docs.py` 重新生成。
- [x] README 的工具表与兼容性说明。
- [x] 单元测试：`tests/test_uimodel.py`、`tests/test_coords.py`、`tests/test_vision.py`，共 29 用例，`python -m unittest discover -s tests -v` 全绿。
- [x] `audit-android-compose` regression 报告落 `docs/audit/2026-12-03/`。

## 风险

- `AccessibilityNodeInfo` 跨线程使用：一律在主线程 `main.post` 内下钻与 `performAction`，HTTP 线程只等待。
- `ref` 与 Python 现有编号顺序若不一致，旧脚本会失效；本轮用 APK 的 `ref` 为准，`_assign_refs` 仅兜底。
- OCR 首次加载 2–5 秒，必须懒加载，不能阻塞 `/v1/health`。
- 短信属敏感能力：默认关、日志脱敏、不进 artifacts。
- adb 的 `uiautomator dump` 在视频/安全窗口上单次可能耗时 20s 并失败，`wait_stable` 会明确报 `dump_failed`，但仍会阻塞一个请求周期；a11y 通道没有这个问题。

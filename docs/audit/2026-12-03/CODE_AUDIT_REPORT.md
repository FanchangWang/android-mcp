# Code Audit Report — 2026-12-03（regression + targeted）

- **模式**：`regression`（复查本轮改动）叠加 `targeted`（Kotlin 桥层 action 链路 + Python 观察/坐标链路）。
- **范围**：`android/app/src/main/kotlin/com/androidmcp/bridge/**`（UiTree、BridgeAccessibilityService、HttpBridge、SmsReader、Prefs、MainActivity、ui/**）与 `src/android_mcp/**`（models、uimodel、router、channels/a11y、errors、vision、ocr、server）。
- **不在范围**：签名/发布流程、CI、`android-sign` 仓库（用户明确要求 MCP 验收后再动）。
- **基线**：HEAD `4a5f932`，工作区含本轮未提交改动；对比方式为逐个读改动实现与其调用者，不依赖 diff 摘要。
- **结论**：`COMPLETE_WITH_LIMITATIONS`。范围内缺陷已列出，未见阻塞验收的问题；限制见第 4 节。

六份交付物中本轮只产出 `CODE_AUDIT_REPORT.md`、`REGRESSION_TEST_REPORT.md`。`PROJECT_INVENTORY.md` / `CODE_AUDIT_TRACKER.md` / `SECURITY_AUDIT_REPORT.md` / `FINAL_AUDIT_REPORT.md` 省略，理由：仓库单人维护、模块边界已稳定（APK 桥 + Python 服务端两块），本轮为改动回归而非全工程审计；安全面只有「短信只读」一项新增，已在第 3 节 F-4 覆盖。

## 1. UI Audit（Compose 三 Tab）

| 检查 | 结果 | 证据 / 说明 |
|---|---|---|
| U1 无裸 dp/sp/Color | FAIL（仅历史文件） | 本轮新增/改写的 `ui/MainScreen.kt` 无裸值；既有 `ui/Components.kt:75,83,130`、`ui/PromptScreen.kt:73,77,89,192,228,237,244,260` 仍用裸 dp（见 F-1） |
| U2 触控 ≥48dp | PASS | Tab 用 `NavigationBarItem`，开关用 `Switch`+整行 `Row.clickable`，均走 M3 最小触控尺寸 |
| U3 edge-to-edge | PASS | `MainActivity.kt:66` `enableEdgeToEdge()`；内容区 `Scaffold` 承载 inset |
| U4 图标 contentDescription | PASS | `ui/MainScreen.kt:100` `contentDescription = null`，同节点有 `label` 文本 |
| U5 异步三态 | N/A | 全部状态来自 Activity 字段同步读取，无 Flow/suspend/ViewModel |
| U6 禁用模式 | PASS | 未见禁用 API（`shadow()`、small FAB、M2 scaffold、无限装饰动画） |
| U7 真实文案 | PASS | 逐行读三 Tab 文案，全为真实说明句，无 lorem/通用 CTA |
| U8 组件解剖 | PASS | 单 Card 变体、≤5 NavigationBarItems（3 个）、无 FAB |
| U9 深浅色 parity | PASS | `artifacts/ui-1.2-*.png` 四条截图（概览/能力/设置/深色）均核过 |
| U10 图标族统一 | PASS | 仅 `Icons.Filled`（Build/Home/Settings） |
| U11 预测式返回 | N/A | 无 sheet/dialog/自定义导航 |
| U12 detekt | N/A | 项目未配置 detekt |
| U13 lint | PASS | `:app:lintDebug` BUILD SUCCESSFUL |
| U14 禁用词 | PASS | Grep `clean/modern/professional/sleek/premium/beautiful/elegant` 无命中 |

Token Audit 未重跑：`ui/theme/**` 本轮未改，`Color.kt` 仍在 `docs` 记录过的 M3 角色集合内；`Shape.kt` 5 档、`Spacing.kt` 6 档与规范一致。

## 2. 改动链路追踪

**A. 点一个 Compose 底部 tab**

`android_node_action(ref)` → `Router.node_action`（router.py:1029-1072）
→ `BridgeChannel.node_action`（channels/a11y.py:103-116，不再 `_post` 以免把桥的业务码翻译成 `unsupported`）
→ `HttpBridge.nodeAction`（HttpBridge.kt:247-258，`deviceLock` 内串行）
→ `BridgeAccessibilityService.nodeAction`（BridgeAccessibilityService.kt:249-285，`onMain`）
→ 比 `lastDumpId` → `lastNodes[ref]` → 上溯可点祖先（≤6）→ `UiTree.performAction`（UiTree.kt:70-101）
→ 回传 `usedRef/hops`，Router 组装 `ok(used_ref, hops)`。

**B. 截图坐标点击**

`android_click_at(x,y,screenshot_id)` → `Router.click_at`（router.py:1084-1149）：查 `_shots` → 过期/裁剪/旋转/越界/包名 → `_screen_for(channel)` 拿当前分辨率 → 比例换算 → `Router.tap` → 桥 `duration` 夹 60–300 → `tapped.duration_ms` 回填**实际生效值**。

**C. 短信只读**

`android_sms_list` → `Router.sms_list` → `BridgeChannel.sms`（保留桥的 `code`）→ `SmsReader`（`content://sms/inbox`）→ 双层开关：`Prefs.smsEnabled` + `READ_SMS`，任一不满足返回 `permission_required`，正文不入日志。

**D. 视觉兜底**

`android_find_image` → `Router.find_image` → `vision.match_template`（OpenCV，region 只做优化不改坐标系）；`android_ocr` / `android_find_ocr_text` → `ocr.recognise`（RapidOCR 懒加载，进程内复用）。两条都不自动点击，返回的坐标必须配 `click_at`。

## 3. Findings

| ID | 级别 | 置信度 | 位置 | 失败条件 | 说明 |
|---|---|---|---|---|---|
| F-1 | 低（建议） | 高 | `ui/Components.kt:75,83,130`、`ui/PromptScreen.kt:73,77,89,192,228,237,244,260` | 换主题/密度时这些间距不跟随 token，深浅色或字体放大后局部拥挤 | 既有代码，本轮未改；违反 U1。建议后续把这些 `2/6/8/132/460.dp` 收进 `Spacing` 或 `dimensionResource` |
| F-2 | 中（风险） | 中 | `BridgeAccessibilityService.kt:270-277` | 某些 ROM 的 `node.parent` 每次调用返回新实例，`lastNodes.entries.firstOrNull { it.value === target }` 反查失败，`used_ref` 退化成入参 ref | 真机 22041211AC 上实测 `used_ref=n66` 正确，说明当前 ROM 复用实例；换 ROM 时 AI 会误读「实际命中了哪个节点」。缓解方式：上溯时同步记录「第 N 层祖先」的 ref，而不是靠实例同一性反查 |
| F-3 | 中（风险） | 高 | `router.py:108-112`（`wait_stable` 指纹用可见文本前 200 字） | 目标页面含毫秒级变化文本（倒计时、下载进度、视频时间轴）时，指纹永远在变，`wait_stable` 会一直等到 `timeout` 返回 `stable=false` | 属设计取舍：宁可超时也不提前点。调用方应传 `quiet_ms` 更大或改用 `wait_for(package)`。建议后续加 `ignore_text` 参数 |
| F-4 | 低（安全） | 高 | `SmsReader.kt`、`HttpBridge.kt` `/v1/sms` | 若用户开启开关且授予 `READ_SMS`，任何持 token 的客户端都能读全量收件箱 | 双层开关（手机侧 UI + 系统权限）为既定设计；正文不写日志、不进 artifacts。未做按发件人/关键字过滤属已知边界 |
| F-5 | 低（建议） | 高 | `router.py:48-50`（`_shots` 只增不减） | 长会话反复截图，进程内注册表持续增长；每张仅存元数据（无像素），实测影响可忽略 | 未设上限；建议后续按数量/时间做 LRU |
| F-6 | 低（建议） | 高 | `channels/a11y.py:103-116` | 桥返回非 200 且 body 非 JSON 时抛 `internal`，丢失 HTTP 状态 | 现状可接受：桥的错误都是 200 + `{ok:false, code}`；仅当代理层插入错误页才会命中 |

已修复（本轮内，不留在报告作为 open finding）：

- `channels/a11y.py` 旧版 `node_action` 走 `_post`，把桥的 `stale_dump` 翻成 `unsupported`，上层无法给出「重新 dump」的 next_action → 改为直接读 body，业务码交由 `Router.node_action` 映射。
- `UiTree.performAction` 旧版内部上溯，导致「实际命中节点」对上层不可见 → 上溯移到 `nodeAction`，新增 `used_ref` / `hops`。
- `models.py` / `uimodel.py` 漏解析 `actionIds` → 补上，`compact()` 同步暴露，AI 可据此判断节点是否真支持 `ACTION_CLICK`。

## 4. 限制与未验证

1. **短信开启态未测**：需要在手机「能力 → 短信读取」打开并授予 `READ_SMS`，会弹系统权限框；本轮为避免打断真机测试矩阵未做，只验证了关闭态的 `permission_required`。
2. **`wrong_package` 未实现**：跨包误点靠 `dumpId` 不匹配兜底，未做显式包名校验。
3. **多设备并发**：`deviceLock` 只保护单台手机上的操作串行，未验证两台设备同时打同一桥（桥本身绑定单机，暂不构成场景）。
4. **OCR 首次加载耗时**：懒加载，实测本机 1.2s 左右，未在低端机上量；若真机上首次 OCR 超过请求超时，调用方会收到 `timeout` 而非 `ocr_unavailable`。
5. **UI 部分未覆盖的项**（概览诊断、最近日志、端口编辑、主题切换、关于、导出诊断、重新 dump 按钮）不是缺陷，是主动裁剪，理由记在 `docs/audit/2026-12-03/PLAN_1.3_1.4.md` 第 4 节。

## 5. 命令与结果

| 命令 | 退出码 | 结果 |
|---|---|---|
| `./gradlew :app:assembleDebug` | 0 | BUILD SUCCESSFUL（versionName 1.2 / versionCode 3） |
| `./gradlew :app:lintDebug` | 0 | BUILD SUCCESSFUL，报告写入 `app/build/reports/lint-results-debug.html` |
| `python -m compileall -q src tests` | 0 | 无语法错误 |
| `python -c "import android_mcp.server, router, vision, ocr"` | 0 | `import ok` |
| `python -m unittest discover -s tests -v` | 0 | 29 用例全过（见 `REGRESSION_TEST_REPORT.md`） |

## 6. 修复反馈区

| 编号 | 级别 | 复核结果 | 原因 | 修复说明 |
|---|---|---|---|---|
| F-1 | 低 | ✅ 已修（1.3） | `ui/Components.kt` 与 `PromptScreen.kt` 里的裸 `2/6/8/132/460.dp` 不跟随 token，换密度或放大字体后局部拥挤 | 组件层全量重写：`SettingRow`/`KeyValueRow` 只用 `MaterialTheme.spacing`，边框改 `Dp.Hairline`；`PromptScreen` 的 6 处 `2.dp` 收进 `spacing.xs`。`460.dp`（卡片最大宽度）与 `8.dp`（elevation）属尺寸约束，保留 |
| F-2 | 中 | ⏭️ 已知边界 | 上溯后靠节点实例同一性反查 `used_ref`，换 ROM 若 `parent` 每次返回新实例会退化 | 真机 22041211AC 实测正常（`used_ref=n66`）；换机型时按「第 N 层祖先」记 ref 的方案待后续 |
| F-3 | 中 | ⏭️ 设计取舍 | `wait_stable` 用可见文本指纹，页面有毫秒级变化文本时会等到超时 | 保持「宁可超时也不提前点」；需要时调用方调大 `quiet_ms` 或 `wait_for(package)` |
| F-4 | 低 | ⏭️ 既定设计 | 开启开关且授予 `READ_SMS` 后，持 token 的客户端可读全量收件箱 | 双层开关 + 正文不落日志；本轮补了 UI 侧「只读」提示，避免被系统「发送和查看」提示误导 |
| F-5 | 低 | ⏭️ 未改 | `_shots` 注册表只增不减 | 只存元数据，实测影响可忽略；后续可加 LRU |
| F-6 | 低 | ⏭️ 未改 | 桥返回非 JSON 错误页时 `a11y` 通道抛 `internal` | 桥自身错误都是 200 + `{ok:false, code}`，仅代理层插页才命中 |


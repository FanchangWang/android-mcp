# Regression Test Report — 2026-12-03（1.2 改造）

范围：本轮 1.2 改造的自动化回归与真机/模拟器实测。构建命令与撤回方式见 `CODE_AUDIT_REPORT.md` 第 5 节。

## 1. 自动化用例（29）

`cd android-mcp; .\.venv\Scripts\python.exe -m unittest discover -s tests -v` → 全部 ok。

| 文件 | 用例 | 断言要点 |
|---|---|---|
| `tests/test_uimodel.py` | `keeps_bridge_refs`、`action_ids_are_parsed`、`compact_exposes_action_ids`、`children_list_payload`、`substring_match`、`exact_rejects_partial`、`clickable_only_stays_on_the_container`、`zero_size_node_is_still_a_match_but_has_no_tap_area`、`clickable_container_wraps_label`、`same_tree_same_id`、`text_change_changes_id`、`visible_text_is_deduped_and_ordered` | 桥下发的 `ref` 不被重排；`actionIds` 进模型与 `compact()`；`exact` 与 `clickable_only` 语义；零尺寸节点可命中但无可点区域；`dumpId` 稳定且随文本变化；可见文本去重按 (y,x) 排序 |
| `tests/test_coords.py` | `unknown_screenshot`、`expired_screenshot`、`cropped_screenshot_is_rejected`、`out_of_bounds`、`rotation_is_detected`、`same_size_taps_as_is`、`scaled_screen_is_mapped_not_rejected`、`foreground_package_mismatch`、`duration_is_forwarded` | 9 条坐标保护分支；比例换算而非拒绝；`duration_ms` 透传到 tap |
| `tests/test_vision.py` | `finds_exact_copy_with_full_score`、`region_excludes_the_pattern`、`region_keeps_coordinates_in_scene_space`、`region_is_clamped_and_coordinates_real`、`large_template_returns_nothing`、`scaled_template_needs_scales`、`missing_file_raises`、`empty_region_raises` | 命中 center/bbox 精确；region 只做搜索优化、坐标仍是原图系；负坐标 region 被 clamp；模板大于搜索区返回空；半尺寸模板必须显式给 `scales` 才能命中；坏路径/空 region 抛 ValueError |

**测试数据注意**：模板必须是带内部结构的图案。纯色块做模板时 `TM_CCOEFF_NORMED` 方差为 0，会退化成「处处 1.0」——`test_vision.py` 里方块内部画了一条白线正是为此。

## 2. 模拟器（emulator-5554，2560×1440）

| 项 | 结果 |
|---|---|
| APK 1.2 安装与三 Tab 渲染 | 通过；浅色/深色截图 `artifacts/ui-1.2-*.png` |
| `/v1/ui` dump | 57–62 节点，`emptyTree=false` |
| `node_action` 切 Tab | 通过：点「能力」后页面切到能力页（权限清单可见、tab 高亮），`used_ref=n48`、`hops=2`，`n48` bounds `[858,1280,1701,1440]`（单 tab，宽 843=屏宽 1/3，上溯没有跨过头）；坐标 `tap` 对照组同样生效 |
| Router：`screenshot_id`/`sha256`、`screenshot_crop`、`find_image`、`ocr` | 通过；`wait_stable` 在无前台包时正确报 `dump_failed` |
| `click_at` | 拒绝 unknown id 与越界坐标，逻辑正确 |
| OpenCV 模板 | 命中 `center[130,90] score 1.0`；region 排除生效 |
| OCR | 识别 `LOGIN NOW`，置信度 0.9649 |

**断言陷阱（已复现）**：用「页面出现某段文本」判断切换成功不可靠。a11y 树只含当前可见节点，页面若停在滚动位置，目标文本不在树里就会被误判成"没切"。判页面请用「当前 package + 选中态节点（`checked`/`selected`）+ 该页固定标题」，或直接看截图。`wait_stable` 的可见文本指纹同样受滚动影响。

## 3. 真机（`<LAN_IP>:<PORT>` / 22041211AC / Android 14 / 1080×2400）

桥地址与端口已脱敏（`<LAN_IP>:8765`），`health` = `version:1.2 a11y:true gate:open tapDurationMs:100 smsEnabled:false`。

| 项 | 命令/工具 | 结果 |
|---|---|---|
| 三 Tab 原生点击 | `android_node_action`（设置 → 能力 → 概览） | 三次都切换成功，每次 `ui_dump` 都出现目标页标志文本（`访问令牌` / `设备开关` / `连接`） |
| `used_ref` / `hops` | 同上 | `设置` 文字节点 n66 → `used_ref=n66`、`hops=2`；说明上溯到可点祖先并如实回传 |
| 已选中 tab | `android_node_action` 点当前页 tab | `node_not_actionable`，`performAction returned false for click`——预期行为，是「已在那一页」的信号 |
| 纯展示文字 | 点 `"本机 MCP 桥 · 端口 8765"`（n7） | `node_not_actionable`，无可点祖先；应改用坐标点击 |
| 旧 dump_id | `node_action(dump_id="d0000000000")` | `stale_dump`，detail 给出新旧 id，next_action 指向重新 dump |
| 短信关闭态 | `android_sms_list` | `permission_required`，detail `SMS reading is switched off on the phone` |
| 短信开启态 | — | **未测**（需手机侧手动开开关 + 授权 `READ_SMS`） |
| `wait_stable` | `wait_stable(package=com.androidmcp.bridge, quiet_ms=500)` | `stable=true, waited_ms≈1.2s, changed_times=1, tree_ok=true` |
| tap 时长夹取 | `tap(duration_ms=10/100/200/400)` | 回传 `duration_ms=60/100/200/300`，夹取与回填均正确 |
| `screenshot` + `click_at` | 真机截图 → 坐标点击 | 通过（见 `artifacts/real-after-nodeaction.png` 的切换结果核对） |

关键结构事实（供后续复用）：该机型 Compose `NavigationBar` 的文字节点不 clickable；可点祖先在 `n56`（bounds `[367,2148,713,2358]`，`actionIds` 含 16=`ACTION_CLICK`）。**ref 是同一次 dump 内的相对编号，跨 dump 复用一定错位**。

## 4. 未覆盖 / 已知缺口

- 微信等 WebView 应用上没有重跑整套 `node_action`（本轮只验证桥自身页面）。
- `set_text` 与 `scroll_*` 未在真机验证（只有 `click` 全链路实测）。
- OCR/模板在真机的耗时未测（PC 侧执行，与手机无关，模拟器数据可代表）。

## 5. 修复反馈区

| 编号 | 级别 | 复核结果 | 原因 | 修复说明 |
|---|---|---|---|---|
| T-1 | 中 | ⏭️ 未覆盖 | WebView 页面的节点树与原生差异大，本轮只验桥自身 Compose 页面 | 记为下一轮：微信/抖音前台各跑一次 `android_node_action`，观察 `used_ref` 与 `hops` |
| T-2 | 中 | ⏭️ 未覆盖 | `set_text` / `scroll_*` 未纳入本轮矩阵 | 下一轮补：短信输入框 `set_text` + 长列表 `scroll_forward` 各 1 例 |
| T-3 | 低 | ✅ 已说明 | 真机 OCR 耗时未测，但 OCR 在 PC 侧执行 | 不影响 APK 验收；模拟器数据可代表，低端机另行量 |
| T-4 | 中 | ✅ 已修 | 首轮用「页面出现某段文本」判断 Tab 切换，a11y 树只含可见节点，滚动位置会误判成「没切」 | 改用 `package/activity` + 截图双重判定，并把陷阱写进 `skills/android-mcp/SKILL.md` |


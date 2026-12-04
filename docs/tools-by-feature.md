# android-mcp 工具地图（按功能分组）

共 **51 个 MCP 工具**，与 `src/android_mcp/server.py` 导出一致（`skills/android-mcp/references/tools.md` 由 `scripts/gen_skill_docs.py` 生成，`--check` 通过）。

**两列新增口径**

- **通道**：`adb` 只有 adb 能做；`a11y` 只有桥能做；`两者` 两条都能做、由 router 选路（默认优先 adb，不可用降级 a11y）；`本地` 不直接触达设备（读写截图文件、profile、编排）；`a11y(HTTP)` 指配对系列走桥的局域网 HTTP。
- **返回**：除特别标注外都是 `dict`（JSON 信封）。成功 `ok=true`，失败 `ok=false` 带 `reason / detail / next_action`；多数成功响应带 `channel` 说明实际走的通道。括号里是该工具的核心字段。
- 参数：`*` 必填，`=` 后为默认值。

## 1. 设备与连接（9 个）

| 方法 | 通道 | 返回 | 参数 | 作用 |
|---|---|---|---|---|
| `android_device_list` | 两者 | `dict`（`adb[]`、`bridges[]`、`adb_error`） | （无） | 列出已连接的 adb 设备与局域网内发现的桥 |
| `android_device_use` | 本地 | `dict`（`channel`、`device`） | `device=None`、`channel=None` | 选定当前设备：adb 序列号（`channel='adb'`）或桥 id/别名（`channel='a11y'`） |
| `android_bridge_discover` | 两者 | `dict`（`count`、`candidates[]`，每个含 `hello` 与 `paired`） | `timeout=3.0`、`verify=True` | 用 mDNS、UDP 广播、adb forward 三路扫描局域网桥 |
| `android_bridge_pair` | a11y(HTTP) | `dict`（`paired`、`state`、`request_id`、`already_paired`、`note`） | `host`*、`port=8765`、`token=None`、`client_id=None`、`wait=20.0` | 让电脑申请配对：手机弹「拒绝 / 同意」，同意后令牌落到 `~/.config/android-mcp/bridge.json`；`wait=0` 立即返回 `pending_user` |
| `android_bridge_pair_status` | a11y(HTTP) | `dict`（`state`、`entry_id`、`token` 仅首次） | `host`*、`port`*、`request_id`* | 异步配对续查：轮询 `request_id`，`approved` 时取令牌并激活桥 |
| `android_bridge_devices` | a11y(HTTP) | `dict`（`count`、`devices[]`，含 `entry_id`） | （无） | 列手机上已配对的电脑 |
| `android_bridge_revoke` | a11y(HTTP) | `dict`（`removed`、`entry_id`、`all`） | `entry_id=None`、`all_devices=False` | 按 `entry_id` 撤销一台，或 `all_devices=true` 全部撤销 |
| `android_channel_state` | 两者 | `dict`（`adb`、`a11y`、`adb_enabled`、`foreground`、`screen`） | （无） | 报告 adb 可用性、桥可用性、`adb_enabled`、屏幕与前台应用 |
| `android_set_adb_enabled` | 两者（优先 a11y） | `dict`（`channel`、`applied`、`detail`） | `enabled`* | 开关调试：走桥时同时写 `adb_enabled` 与 `adb_wifi_enabled`（需 WRITE_SECURE_SETTINGS）；无线 adbd 是否真起来还要看「无线调试」开关 |

## 2. 权限与授权（4 个）

| 方法 | 通道 | 返回 | 参数 | 作用 |
|---|---|---|---|---|
| `android_permissions` | a11y | `dict`（`gate`、`items[]`） | （无） | 手机侧权限快照：无障碍门禁状态、必需/可选/引导项及获取方式 |
| `android_permission_request` | a11y | `dict`（`request_id`） | `permissions`*、`reason=''`、`client_id=None` | 一次性申请一批权限：手机弹一张勾选表，用户勾选后自动走运行时弹窗与设置页 |
| `android_permission_status` | a11y | `dict`（`state`、`results`、`summary`） | `request_id`* | 轮询权限申请：`pending_user / finished / aborted` + 每项结果 |
| `android_permission_grant` | adb | `dict` | `package`*、`permission`* | 直接授予运行时权限（如 `WRITE_SECURE_SETTINGS`） |

## 3. 屏幕理解（10 个）

| 方法 | 通道 | 返回 | 参数 | 作用 |
|---|---|---|---|---|
| `android_screenshot` | 两者 | **图片（PNG）+ JSON**（`screenshot_id`、`sha256`、`size`、`rotation`、`package`、`artifact`、`secure`、`blank`） | `package=None`、`region=None` | 截 PNG；`region` 只截局部，局部图不能用于 `click_at` |
| `android_screenshot_crop` | 本地 | `dict`（`crop_id`、`artifact`） | `screenshot_id`*、`bbox`*（`[l,t,r,b]`）、`padding=0` | 按区域裁切已保存截图 |
| `android_find_image` | 本地 | `dict`（`matches[]`（`bbox`/`center`）） | `screenshot_id`*、`template_path`*、`region=None`、`threshold=0.85`、`scales=None` | OpenCV 多尺度模板匹配，全部命中按相似度排序 |
| `android_ocr` | 本地 | `dict`（`items[]`，每项含 `text`/`bbox`/`center`/`confidence`；`image_size`、`count`） | `screenshot_id`*、`region=None`、`min_confidence=0.5` | RapidOCR 识别文字行；WebView 无障碍树为空时的兜底 |
| `android_find_ocr_text` | 本地 | `dict`（`items[]`、`count`） | `text`*、`screenshot_id`*、`match_mode='contains'`（`contains/exact/regex`）、`region=None`、`min_confidence=0.5` | OCR 后只留匹配的行 |
| `android_ui_dump` | 两者 | `dict`（`dump_id`、`nodes[]`、`empty_tree`、`truncated`、`tree_ok`、`warnings`） | `package=None`、`save=False` | 导出规范化 UI 树（两种通道同一模型），带 ref、bounds、可见文本 |
| `android_find_nodes` | 两者 | `dict`（`nodes[]`、`dump_id`、`count`） | `text=None`、`desc=None`、`id=None`、`cls=None`、`regex=False`、`exact=False`、`clickable_only=False`、`limit=20`、`package=None` | 按文本/描述/id/类名找节点，可正则、可只留可点击 |
| `android_wait_for` | 两者 | `dict`（`appeared`、`waited`、`nodes[]`、`dump_id`） | `text=None`、`any_text=None`、`desc=None`、`id=None`、`disappear=False`、`timeout=10.0`、`interval=0.5`、`exact=False`、`package=None` | 等到文本出现（或消失）、包名变化或超时 |
| `android_wait_stable` | 两者 | `dict`（`stable`、`reason`、`dump_id`） | `package=None`、`quiet_ms=800`、`timeout_ms=10000`、`interval_ms=200` | 等屏幕不再变化（包名、节点数、可见文本不变），替代固定 sleep |
| `android_screen_info` | 两者 | `dict`（`screen`、`adb`、`a11y`、`version`、`sdk`、`model`） | （无） | 屏幕尺寸、密度、旋转、前台包名与通道可用性 |

## 4. 交互操作（9 个）

| 方法 | 通道 | 返回 | 参数 | 作用 |
|---|---|---|---|---|
| `android_tap` | 两者 | `dict`（`channel`、`tapped`（`x`/`y`/`node`/`bounds`）、`dump_id`） | `x=None`、`y=None`、`ref=None`、`text=None`、`desc=None`、`node_id=None`、`dump_id=None`、`index=0`、`exact=False`、`package=None`、`duration_ms=100` | 按坐标或节点选择器点击；节点点击会先重导，拒绝过期 `dump_id` |
| `android_node_action` | a11y | `dict`（`channel`、`used_ref`、`hops`） | `ref`*、`action`*、`dump_id=''`、`text=None`、`package=None` | 节点原生无障碍动作（`click/long_click/focus/set_text/scroll_*`）；`click` 向上找最近可点击祖先，无祖先报 `node_not_actionable` |
| `android_click_at` | 两者 | `dict`（`channel`、`screenshot_id`） | `x`*、`y`*、`screenshot_id`*、`package=None`、`max_age_s=30.0`、`duration_ms=100` | 按截图像素点击，由 `screenshot_id` 担保；过期、裁切、尺寸变化、包不符直接拒 |
| `android_long_press` | 两者 | `dict`（`channel`、`detail`） | `x=None`、`y=None`、`ref=None`、`text=None`、`duration_ms=600`、`dump_id=None`、`exact=False`、`package=None` | 按坐标或节点选择器长按 |
| `android_swipe` | 两者 | `dict`（`channel`、`detail`） | `x1`*、`y1`*、`x2`*、`y2`*、`duration_ms=300`、`package=None` | 两点滑动 |
| `android_gesture` | 两者（adb 降级） | `dict`（`channel`、`strokes`、`warnings`） | `strokes`*（`[{points:[[x,y],...], duration:ms}]`）、`package=None` | 多笔画手势；adb 通道拆成线性 swipe 并在 `warnings` 说明 |
| `android_input_text` | 两者（非 ASCII 走 a11y） | `dict`（`channel`、`length`、`clear`、`warnings`） | `text`*、`clear=False`、`package=None` | 向焦点输入框打字；`clear` 语义分通道（a11y 整体替换，adb 退格） |
| `android_key` | 两者 | `dict`（`channel`、`detail`） | `key`*（`back/home/recents/enter/delete/tab/power/wakeup` 或原始 keycode）、`package=None` | 发送按键 |
| `android_scroll` | 两者 | `dict`（`channel`、`detail`） | `direction='up'`、`fraction=0.6`、`package=None` | 当前屏幕滚动（内容向前/向后） |

## 5. 应用管理（6 个）

| 方法 | 通道 | 返回 | 参数 | 作用 |
|---|---|---|---|---|
| `android_app_list` | 两者（`query` 优先 a11y） | `dict`（`apps[]`、`count`、`channel`、`note`） | `include_system=False`、`query=None` | 列应用：adb 只给包名，桥给标签与可启动组件（默认桌面应用，`query` 按标签/包名过滤） |
| `android_app_info` | adb | `dict`（`info`） | `package`* | 版本、target SDK、安装来源、代码路径、已授权限 |
| `android_app_launch` | 两者 | `dict`（`channel`、`detail`） | `package`*、`activity=None`、`action=None`、`data=None`、`component=None`、`clear_top=False` | 把应用带到前台；裸包名自动解析启动器 Activity，`action/data` 走深链，`component` 为 `<pkg>/<activity>`；`clear_top=True` 清掉栈里压在目标 Activity 之上的页面（停在 H5/详情页时用它回到入口页） |
| `android_app_stop` | 两者 | `dict`（`channel`、`package`、`detail`） | `package`* | 停止应用；adb 强停，桥只杀后台进程（先发 `key=home`） |
| `android_app_install` | adb | `dict` | `apk_path`* | 从宿主机安装 APK |
| `android_app_uninstall` | adb | `dict` | `package`* | 卸载包 |

## 6. 系统与设备控制（8 个）

| 方法 | 通道 | 返回 | 参数 | 作用 |
|---|---|---|---|---|
| `android_wake` | 两者（优先 adb） | `dict`（`channel`、`woke`） | （无） | 点亮屏幕 |
| `android_keep_awake` | a11y | `dict`（`channel`、`keep_awake`、`detail`） | `enabled=True` | 屏幕常亮：只开桥的无障碍悬浮窗，进程结束即恢复自动锁屏；不改系统设置 |
| `android_unlock` | adb | `dict` | （无） | 解除锁屏；PIN 仍需人工 |
| `android_notifications` | 两者（优先 a11y） | `dict`（`channel`、`items[]`） | `limit=20` | 最近通知：桥给结构化字段，adb 给纯文本 |
| `android_logcat` | adb | `dict`（`artifact`、`lines`） | `lines=200`、`contains=None` | 取最近日志，可按子串过滤 |
| `android_shell` | adb | `dict`（`output`） | `command`* | 执行允许清单内的命令；需 `ANDROID_MCP_ALLOW_SHELL=1` |
| `android_audio` | a11y | `dict`（`channel`、`muted`、`detail`） | `mute=True` | 静音/取消静音媒体音量（铃声与闹钟不动） |
| `android_sms_list` | a11y | `dict`（`items[]`、`count`、`note`） | `since_id=0`、`limit=20`、`unread_only=False`、`package=None` | 只读短信收件箱；需手机侧短信开关与 READ_SMS；正文不回写桥日志 |

## 7. 编排与策略（5 个）

| 方法 | 通道 | 返回 | 参数 | 作用 |
|---|---|---|---|---|
| `android_batch` | 本地（按步骤转） | `dict` | `steps`*、`stop_on_error=True` | 一次调用跑多个 router 步骤，默认首个失败即停 |
| `android_profile_get` | 本地 | `dict`（`profile`） | `package`* | 读取包的通道能力档案（通道、策略、`secure_window`、探测结果） |
| `android_profile_set` | 本地 | `dict`（`profile`） | `package`*、`title=None`、`channel=None`（`auto/adb/a11y/hybrid/manual`）、`adb_policy=None`、`a11y_policy=None`、`secure_window=None`、`input=None`、`notes=None` | 写入/更新包档案；策略取 `allowed/forbidden/unknown` |
| `android_profile_probe` | 两者 | `dict` | `package`*、`save=True` | 双通道实测：UI 可读？截图可用？然后存建议档案；拒绝策略需人工确认一次 |
| `android_preflight` | 本地 | `dict` | `package`* | 按包档案检查任务前置条件 |

## 核对：有没有遗漏的方法

1. **数量**：9 + 4 + 10 + 9 + 6 + 8 + 5 = **51**，与 `server.py` 一致。
2. **APK 端点都有工具入口**：`/v1/hello`、`/v1/health` 无独立工具，被 `android_bridge_discover`、`android_channel_state`、`android_bridge_pair` 内部使用；`/v1/pair/request`、`/v1/pair/status`、`/v1/pair/devices`、`/v1/pair/revoke` 分别由 4 个配对工具封装；其余读屏、截图、点击、权限、音频、短信端点都有同名工具。
3. **只有 adb 能做**：`app_info`、`app_install`、`app_uninstall`、`permission_grant`、`unlock`、`logcat`、`shell`。
4. **只有 a11y 能做**：`permissions`、`permission_request`、`permission_status`、`audio`、`sms_list`、`node_action`，以及 4 个配对工具。
5. **两条通道语义有差**：`app_list` 的 `query`、`gesture` 的多指、`input_text` 的非 ASCII、`app_stop` 的强停、`set_adb_enabled` 的打开、`notifications` 的字段，都会因通道不同而降级或改走另一条（详见 `references/playbook.md` 能力矩阵）。
6. **没有的能力**：剪贴板、文件推拉、录屏目前没有对应工具，需要新增 router 方法 + server 包装。
</content>

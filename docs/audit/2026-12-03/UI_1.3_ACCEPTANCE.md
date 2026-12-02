# UI 1.3 验收记录（左右结构 + 权限双分类）

日期：2026-12-02　对象：`android-mcp` APK `1.3`（`versionCode 4`）
提交：`138f120 feat(app): 权限页统一左右结构，权限拆成本机/PC 两组 (1.3)`

## 1. 需求映射

| 需求 | 落点 | 做法 |
|---|---|---|
| ① 全站 UI 改左右结构：左标题、右状态或「去设置」类按钮 | `ui/Components.kt` 的 `SettingRow(title, description?, trailing)` | 左 `Column(weight=1f)` + 右 `trailing`，`Arrangement.spacedBy(spacing.md)`；开发者选项、电池优化这类入口在右侧给「去设置」按钮，已授予的给 pill；`KeyValueRow`（局域网地址/端口）同为左标签右值；三 Tab（概览/能力/设置）全部改用这一套，删除重复的「系统入口」「调试入口」卡片 |
| ② 权限分两类：本机权限可自助授予；桥给 PC 的能力只能 PC 申请 | `Permissions.scope()` + 能力页两张卡 | `ADB_WIRELESS / ADB_PAIRING / DEVELOPER_OPTIONS` → `scope=pc`，其余 → `local`；本机权限未授予时按 `how` 给「申请」（`system_dialog`，弹系统框）或「去设置」（`manual`，跳对应设置页）；PC 可用能力只显示「已开放/未开放」pill，无按钮，说明文字写明「只能由 PC 发 `/v1/permission/request`」 |

## 2. 实机验证

模拟器 `emulator-5554`（2560×1440，density 320）：

| 场景 | 结果 | 证据 |
|---|---|---|
| 权限页左右结构 | 通过：设备开关右侧 Switch、本机权限右侧 pill/按钮、PC 可用能力右侧 pill | `artifacts/ui-1.3-capabilities-emulator.png`、`ui-1.3-perms-emulator.png` |
| 点「读取短信 → 申请」 | 通过：弹 `GrantPermissionsActivity`，文案「允许AndroM…发送和查看短信吗？」 | `artifacts/ui-1.3-sms-dialog.png` |
| 点「文件存储访问 → 去设置」 | 通过：跳「所有文件访问权限」，显示包名与 1.3 | `artifacts/ui-1.3-jump-file-access.png` |
| 点「悬浮窗 → 去设置」 | 通过：跳「显示在其他应用的上层」列表 | `artifacts/ui-1.3-jump-notification-listener.png`（此图实为 OVERLAY 页，见 R-5） |
| PC 可用能力区块 | 通过：无线调试「未开放」、开发者选项「已开放」、配对码「未开放」，均无按钮 | `artifacts/ui-1.3-perms-emulator2.png` |
| 深色模式 | 通过：无硬编码颜色，pill/按钮对比度正常 | `artifacts/ui-1.3-capabilities-dark.png` |
| 授权后状态刷新 | 通过：无障碍重连后 2 秒内「去设置」变「已授予」，无需手动刷新 | 见 R-4 |

真机 `192.168.31.61:36063`（22041211AC / Android 14 / 1080×2400）：概览、能力（含本机权限与 PC 可用能力）均左右结构正常；短信行新文案生效。证据 `artifacts/ui-1.3-real-overview.png`、`ui-1.3-real-perms.png`、`ui-1.3-real-pc.png`。

构建：`./gradlew :app:assembleDebug :app:lintDebug` → BUILD SUCCESSFUL，lint 无 error。文件格式：本轮 10 个改动文件 UTF-8 无 BOM、CR=0。

## 3. 未验证 / 已知边界

- 其余「去设置」入口（勿扰、使用情况、安装应用、通知使用权、电池优化）未逐个点，代码路径与已验证的三条同构（`openSettings(action)` + `package:` uri，或 `ACTION_*_SETTINGS`）。
- 「申请」只验证了 `READ_SMS`；`POST_NOTIFICATIONS` / MIUI「获取应用列表」走同一个 `runtimeLauncher`，未单独点。
- PC 可用能力项均由 PC 侧 `/v1/permission/request` 驱动，本轮未回归审批链路（属 1.2 已验收范围）。

## 4. 修复反馈区

| 编号 | 级别 | 复核结果 | 原因 | 修复说明 |
|---|---|---|---|---|
| R-1 | 中 | ✅ 已修 | 行内按钮 `contentPadding` 竖直只有 `spacing.sm`，实测按钮高 40px（20dp），远低于 48dp 触控下限，点偏一格就点到相邻行 | `rowButtonPadding()` 竖直改 `spacing.md`，实测按钮高 100px（50dp）；截图 `ui-1.3-perms-emulator.png` |
| R-2 | 低 | ✅ 已修 | `Permissions.risk(DEVELOPER_OPTIONS)` 返回空串，「开发者选项」行没有说明，行高与邻近不一致 | 补「开发者总开关；关掉后无线调试与配对都用不了」 |
| R-3 | 低 | ✅ 已修 | 短信行只写「同意后弹系统框」，系统按权限组提示成「发送和查看短信」，与「只读」定位冲突，用户会以为 App 能发短信 | `howLabel(SMS)` 改「同意后弹系统框（提示会写成「发送和查看」，实际只读）」；README 与 skill 的 permissions.md 同步；manifest 只声明 `READ_SMS` |
| R-4 | 中 | ✅ 非缺陷 | 无障碍已开却仍显示「去设置」：测试时 `force-stop` 把服务踢掉而 `accessibility_enabled` 为 0，系统不再自动重绑 | 按正确顺序重绑（先 `accessibility_enabled 1` 再写 `enabled_accessibility_services`）后，2 秒轮询内变「已授予」；`refresh()` 的 2s 循环本身正常 |
| R-5 | 低 | ⏭️ 不改 | 验证脚本按屏幕 y 坐标点「去设置」，y=340 实际落在「悬浮窗」按钮（通知使用权按钮中心是 y=236），导致跳转归属判断错位 | 属测试手法问题，不是产品缺陷；后续脚本改为按 a11y 节点 bounds 定位 |

## 5. 命令与结果

| 命令 | 退出码 | 结果 |
|---|---|---|
| `./gradlew :app:assembleDebug` | 0 | BUILD SUCCESSFUL（versionName 1.3 / versionCode 4） |
| `./gradlew :app:lintDebug` | 0 | BUILD SUCCESSFUL，报告 `app/build/reports/lint-results-debug.html` |
| `adb -s emulator-5554 install -r app-debug.apk` | 0 | Success |
| `adb -s 192.168.31.61:36063 install -r app-debug.apk` | 0 | Success |

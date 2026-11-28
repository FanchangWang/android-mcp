# 排查：现象 → 原因 → 处理

## 连不上

**`android_device_list` 里 adb 为空、bridges 也为空**

1. 手机和电脑是否同一局域网（很多路由器开了「访客网络隔离」）。
2. 桥是否在跑：手机上打开 `AndroidMcpBridge`，看主界面「运行中」。
3. `android_bridge_discover(timeout=5)`：mDNS 失败时它会退到 UDP beacon 与 `adb forward` 探测。
4. 有桥但 `unauthorized`：`ANDROID_BRIDGE_TOKEN` 不对。token 只在手机屏幕上，问用户要，不要猜。

**adb 有设备但 `a11y` 不可用**：手机端无障碍服务没开，或系统把服务杀了（部分 ROM 会）。`android_permissions` 看 `gate`。

**adb 走的是无线，刚才动过无线调试就断了**：这是预期。桥仍在时用 `android_set_adb_enabled(true)` 或 `android_permission_request(["adb_wireless"])` 恢复；两者都没有就只能请人按手机。

## 点不中

**`stale_dump`**：`dump_id` 对应的界面已经变了。重新 `android_ui_dump`。最常见原因是上一步点击触发了页面切换，而你复用了旧 id。

**`ambiguous`**：选择器命中多个。加 `index`、`exact=true`，或换成 `desc`/`id` 定位；列表项建议先 `find_nodes` 看命中的 `bounds` 再决定。

**`not_found`**：树里真没有。
- 先 `android_wait_for(text=…, timeout=5)`——可能只是慢。
- 再 `android_scroll(direction="down")` 逐屏找；长列表要注意「上次滚动位置会被记住」，必要时先往上拉几次复位。
- 页面是自绘（游戏、视频、部分 Flutter/Unity 界面）时树是空的，改用 `android_screenshot` 看画面 + 坐标点击。

**点到了标题/容器而不是列表行**：无障碍树里可点节点常包含整页容器和大标题。筛行时要求「可点击 + 子树含目标文字 + 高度在合理范围（约 120~520px）+ 宽度不超过屏宽」。

## 屏与锁

- `locked`：`android_unlock()` 只能去掉无密码的锁屏，有 PIN/图案必须人工。
- `secure_window`：银行、支付、部分视频应用禁止截屏。此时只能读节点树；反复要截图没有意义。
- 截图全黑 / `blank=true`：可能是屏幕已关（先 `android_wake()`），也可能是 DRM 保护页。
- 屏幕自动熄灭打断流程：`android_keep_awake(true)` 开常亮，任务结束记得关掉。

## 输入

- 中文、emoji 输入失败 → 换 `a11y` 通道（adb 的 `input text` 只支持 ASCII）。
- 输入后内容没清空 → `android_input_text(text=…, clear=true)`；个别输入框要先点一下聚焦。
- 搜狗/讯飞等第三方输入法弹广告或联想词挡住按钮 → 让用户切回系统输入法，或用 `android_key(key="enter")` 绕开。

## 无线调试与配对

- 开关打开但 `adb devices` 连不上：无线调试端口每次开启都会变，靠 mDNS 自动发现；手动连要 `adb connect <ip>:<新端口>`，端口在「无线调试」页上。
- mDNS 出现两条同名 `_adb-tls-connect._tcp`：旧端口残留，用 guid 同名那条；必要时 `adb disconnect` 旧的。
- `adb pair` 报 `failed to authenticate`：码过期（5 分钟）或端口抄错。重新申请 `adb_pairing` 拿新码。
- HyperOS/MIUI 上「无线调试」入口在开发者选项列表里位置会漂移，树里可能是「无线调试」也可能是「连接到 WLAN 后启用调试模式」。

## 应用

- `app_install` 报 `INSTALL_FAILED_UPDATE_INCOMPATIBLE`：签名不同。先卸载旧包（会丢数据，需用户同意）。
- `INSTALL_FAILED_USER_RESTRICTED`：MIUI/HyperOS 需要在开发者选项里关掉「USB 安装」限制，或打开「USB 调试（安全设置）」。
- `app_launch` 成功但界面没变：目标 Activity 需要特定 action/data（深链），传 `action` + `data`；或者应用被杀后首启慢，`android_wait_for(package=…)` 等一下。

## MCP 服务本身

- 客户端里工具列表为空：`command`/`args` 写错，或 Python 依赖没装。用 `uv run android-mcp` 先手动跑一次看报错。
- 服务启动了但每次调用都 `device_offline`：`.env` 里的 `ANDROID_BRIDGE_HOST` 是旧 IP（DHCP 换过），改成本次发现到的地址。
- 想看工具到底怎么被调的：`android-mcp` 的 stderr 会打每次请求；MCP 客户端一般把 stderr 收在日志面板里。

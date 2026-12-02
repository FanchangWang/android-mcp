# 安装、配置与运维

从零到「能在真机上点一下」的全部操作，外加发布签名与常见故障处置。设计背景见 [`architecture.md`](architecture.md)。

## 1. 环境

- Python 3.11+，仓库用 `uv` 管理
- `adb` 在 PATH 里，或设 `ANDROID_ADB_PATH`
- 桥需要 Android 8.0+（截图需 11+）

## 2. 安装服务端

只从源码安装，不发 PyPI / npm：

```bash
git clone https://github.com/FanchangWang/android-mcp.git
cd android-mcp
uv sync
```

三种用法按需挑一种：

```bash
uv run android-mcp                                   # 临时跑一次
uv tool install --editable .                         # 装成全局命令，git pull 后自动生效
uv run --directory /path/to/android-mcp android-mcp   # 在别处调用这份代码
```

`uv tool install` 的二进制落在 `~/.local/bin`（Windows 为 `%USERPROFILE%\.local\bin`），需在 PATH 里。升级：`git pull`；非可编辑安装则 `uv tool install --force .`。

MCP 客户端配置（stdio 直通，中间不要套 `| tee` 或缓冲层）：

```json
{
  "mcpServers": {
    "android": {
      "command": "uv",
      "args": ["run", "--directory", "C:/Users/me/code/android-mcp", "android-mcp"],
      "env": {
        "ANDROID_BRIDGE_HOST": "192.168.1.20",
        "ANDROID_BRIDGE_PORT": "8765",
        "ANDROID_BRIDGE_TOKEN": "<手机屏幕上的那串>"
      }
    }
  }
}
```

## 3. 配置项

复制 `.env.example` 为 `.env`。APK 不读 `.env` 里的任何东西。

| 变量 | 含义 |
|---|---|
| `ANDROID_ADB_PATH` | `adb` 不在 PATH 时的完整路径 |
| `ANDROID_SERIAL` | 多设备时的默认设备 |
| `ANDROID_BRIDGE_HOST` / `_PORT` / `_TOKEN` | 固定指定一个桥，跳过自动发现；配对成功后地址与令牌会自动写进 `bridge.json`，这三项可留空 |
| `ANDROID_BRIDGE_CLIENT_ID` | 这台电脑在白名单里的名字（默认 `android-mcp`） |
| `ANDROID_MCP_CONFIG_DIR` | 配对结果存放目录（默认 `~/.config/android-mcp`） |
| `ANDROID_MCP_ARTIFACTS` | 截图与 dump 输出目录（默认 `./artifacts`） |
| `ANDROID_MCP_ALLOW_SHELL` | 设 `1` 才暴露 `android_shell`，且只放行白名单前缀 |
| `ANDROID_MCP_PROFILE_DIR` | profile 目录（默认 `~/.android-mcp/profiles`） |
| `ANDROID_AUTO_WAKE` | 设 `0` 关闭「触屏前自动唤醒」 |

配对不需要手工令牌：`android_bridge_pair` 会让手机弹一次确认，同意后令牌写进 `bridge.json`（权限 `0600`），下次启动直接读。手工令牌方式仍然保留，用于脚本或没有配对界面的旧包。

## 4. 装桥 APK

```bash
pwsh scripts/build_apk.ps1
pwsh scripts/install_bridge.ps1 -Serial <serial>    # 装包 + 授权 + 重设无障碍 + 打开 App
```

手动等价步骤：

```bash
adb install -r android/app/build/outputs/apk/debug/app-debug.apk
adb shell pm grant com.androidmcp.bridge android.permission.WRITE_SECURE_SETTINGS
# 手机上：设置 > 无障碍 > AndroidMcpBridge > 打开（Android 13+ 可能还要「允许受限设置」）
```

令牌只存在应用私有目录，没有 root 时 `adb` 读不到，必须看手机屏幕「连接」页的令牌卡。填进 `ANDROID_BRIDGE_TOKEN` 后即可走局域网。

**重装之后必须重设无障碍**，否则桥不重绑：

```bash
adb shell settings put secure accessibility_enabled 1
adb shell settings put secure enabled_accessibility_services com.androidmcp.bridge/com.androidmcp.bridge.BridgeAccessibilityService
```

## 5. 发布与签名

### 版本口径

tag 与 Android 版本同名同格式（`X.Y.Z`，tag 带 `v` 前缀），**Android 版本只会等于或小于 tag**。

版本怎么涨（tag）：

| 变更性质 | 怎么涨 | 例子 |
|---|---|---|
| 修 bug | Z +1 | `1.1.0` → `1.1.1` |
| 功能变更 | Y +1，Z 归 0 | `1.1.0` → `1.2.0` |
| 大功能升级 | X +1，Y、Z 归 0 | `1.1.0` → `2.0.0` |

Android 版本只有两种情况：

- 本次**没动** `android/` → 保持原值，APK 复用上一版，只是 tag 前进；
- 本次**动了** `android/` → 一次性改成该 tag 的值（不改 Android 时它不动，所以不会出现「Android 涨了但 tag 没涨」）。

Android 版本的记录位置是仓库根的 `android-version.properties`（当前 `versionName=1.1.0`）。它在 `android/` 之外，所以只改 Python 或文档不会碰它，也不会触发 APK 重编译。

改 Android 代码的发布：

1. 改完 `android/` 代码先合并，`android-version.properties` 保持原值；
2. 决定发 `vX.Y.Z` 时，把 `android-version.properties` 改成 `versionName=X.Y.Z` 并提交；
3. 打 tag 并推送。

`release.yml` 会拦住两种错：Android 版本大于 tag 直接失败；`android/` 子树有变化但 `android-version.properties` 与 tag 不一致也失败，并提示该改成什么。所以不会发出一个版本号错乱的包。

打 tag 触发 CI，不用本地打包分发：

```bash
git tag v1.0.0 && git push origin v1.0.0
```

`release.yml` 的动作：

1. 算 `android/` 子树哈希（`git rev-parse HEAD:android`），与上一个 `v*` release 的 `android-tree.sha` 比对；
2. 相同且上一个 release 有 APK → 复用那个 APK，不重复编译（release 正文写明复用自哪个 tag、APK 版本仍是哪个）；
3. 不同 → 用 CI 的 keystore 编译签名版，`apksigner verify` 通过才上传；
4. `versionCode = major*10000 + minor*100 + patch`。编译时用 tag 的版本；复用 APK 时保留上一版的版本号，不按新 tag 重算。

签名材料：`android/app/release.keystore` 随仓库公开（同签名才能覆盖安装），**口令不入库**——本地 `android/keystore.properties`（已忽略），CI 用 Secrets：`ANDROID_KEYSTORE_BASE64`、`ANDROID_KEYSTORE_PASSWORD`、`ANDROID_KEY_PASSWORD`、`ANDROID_KEY_ALIAS`。

> keystore 公开不等于可签名；但口令泄露就能签出「看起来是同一发布者」的包，所以口令只留本地与 Secrets。

本地 debug 复用 release 签名，两种包可互相覆盖：

```bash
cd android
.\gradlew.bat assembleDebug assembleRelease
adb install -r app\build\outputs\apk\debug\app-debug.apk
```

例外：历史上用 debug 密钥签的旧装机，最后一次仍需 `pm uninstall`，会重置 token、授权与「启动应用」白名单。

## 6. 故障处置

### 连不上

| 现象 | 处理 |
|---|---|
| `android_device_list` 两边都空 | 查是否同网段（访客网络会隔离）；桥是否在跑；`android_bridge_discover(timeout=5)` 会退到 UDP 与 `adb forward` |
| 有桥但 `unauthorized` | token 不对，只看手机屏幕，不要猜 |
| adb 有设备但 a11y 不可用 | 无障碍没开，或被 ROM 杀了；`android_permissions` 看 `gate` |
| 动过无线调试后 adb 断了 | 预期行为；用 `android_set_adb_enabled(true)` 或申请 `adb_wireless` 恢复 |
| mDNS 看不到（模拟器/跨 VLAN） | `adb forward tcp:18765 tcp:8765` + `ANDROID_BRIDGE_HOST=127.0.0.1`、`ANDROID_BRIDGE_PORT=18765` |

### 点不中

| 现象 | 处理 |
|---|---|
| `stale_dump` | 界面已变，重新 `android_ui_dump`；最常见是用旧 `dump_id` 连点 |
| `ambiguous` | 加 `index` / `exact=true`，或换 `desc` / `id` 定位 |
| `not_found` | 先 `wait_for`，再逐屏 `scroll`；自绘页改用截图 + OCR/模板图 + 坐标 |
| 点到标题/整页容器 | 筛行要求：可点击 + 子树含目标文字 + 高度 120~520px + 宽度不超屏宽 |
| 树是空的（微信、汽水音乐） | `empty_tree=true` 时不要按文字找；走 `screenshot` + `ocr` / `find_image` + `click_at` |

### 屏幕与锁

| 现象 | 处理 |
|---|---|
| 息屏后所有调用「成功但没效果」 | 先常亮再开跑；桥默认 `keepAwake` 已开，别在跑批中途关 |
| 无线 adb 几分钟后掉线 | HyperOS 息屏即断，亮屏会自动重连（同一 guid，不用重新配对） |
| 有 PIN 锁屏 | `android_unlock` 只能 dismiss keyguard，PIN 必须人工；工具会返回 `locked` + `next_action` |
| 截图为黑 | `FLAG_SECURE` 页面，只能读节点树，不要反复要截图 |

### 装包之后

| 现象 | 处理 |
|---|---|
| 装完无障碍勾选丢失 | 重设两条 `settings put secure`，等 5 秒 |
| 首页显示「无障碍正在重连」 | 正常，几秒后自动恢复 |
| `/v1/apps` 只有 1 条 | 小米的「获取应用列表」没给，去审批页同意一次 |
| 冷启动别的 App 弹「启动应用」 | 选「始终允许」；重装后会再弹一次 |

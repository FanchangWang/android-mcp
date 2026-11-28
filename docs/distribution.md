# 分发与发布需求（待确认）

> 状态：需求整理稿，等确认后再动手。涉及三块：AI 配套 skill、npx 安装、公开仓库 + 自动 release。

## 0. 先回答：`adb_wireless` 和 `adb_pairing` 的跳转行为不一样

看代码事实（`PermissionRequestActivity.kt`）：

| 权限 | 实际行为 |
|---|---|
| `developer_options` | `waitForManual` → `ACTION_APPLICATION_DEVELOPMENT_SETTINGS`，停在开发者选项总列表，只回读 `development_settings_enabled` |
| `adb_wireless` | 同上，也只到开发者选项总列表；只轮询 `adb_enabled` 与 `adb_wifi_enabled`，**不滚动、不代点** |
| `adb_pairing` | `startPairFlow()`：跳开发者选项后自己滚到「无线调试」、代点进入详情页、再代点「使用配对码配对设备」，读码 |

也就是说：只有 `adb_pairing` 会自己进「无线调试」页；`adb_wireless` 是让用户自己在开发者选项里找「无线调试」开关。

可以改（待确认）：让 `adb_wireless` 也先导航到「无线调试」详情页，只把开关留给用户拨，回读 `adb_wifi_enabled`。好处是省掉用户在长列表里翻找、也不会误拨到别的开关；代价是复用 `adb_pairing` 的滚动逻辑（已实测可用），并与「只读不代点」的边界要对齐——代点滚动算不算越界，需要你拍板。

## 1. 配套 Skill（给其它 AI Agent 用）

### 1.1 目的

别的 AI（Claude Code / Cursor / Codex / 自建 agent）接入本 MCP 后，光有工具名不够：它不知道「先 dump 再 tap」「adb 通道和 a11y 通道什么时候选哪个」「哪些权限必须让人来点」「失败码怎么处理」。Skill 就是把这些经验固化成一份该 agent 会主动加载的说明。

### 1.2 交付形态

```
skills/android-mcp/
├─ SKILL.md              # 入口：frontmatter(name/description) + 核心工作流
└─ references/
   ├─ tools.md           # 全部工具、参数、返回信封（从 server.py 生成，避免手抄漂移）
   ├─ permissions.md     # 权限模型、审批流程、哪些能自动哪些必须人工
   ├─ channels.md        # adb / a11y / hybrid / manual 的选路与失败码
   └─ troubleshooting.md # 常见现象→原因→处理（锁屏、FLAG_SECURE、无线调试掉线、配对码）
```

`SKILL.md` 的 `description` 要写成「什么时候该用我」的触发语句（例如：需要操作一台 Android 手机、要读写屏幕/点按/装应用/批量跑 UI 流程时），否则 agent 不会主动加载。

### 1.3 内容大纲

1. **能做什么**：读屏、点击/长按/滑动/手势、输入、截图、应用管理、通知、日志、批量、profile 策略。
2. **标准套路**：`android_device_list` → `android_permissions` 看 gate → `android_ui_dump` 拿 `dump_id` → `android_find_nodes` 定位 → `android_tap(ref=…)` → 再 dump 验证。强调「每次操作后重新 dump」，不要拿旧 `dump_id` 硬点。
3. **通道选择**：默认让 router 选；profile 里 `adb_policy=forbidden` 时不要绕；`hybrid` 的含义。
4. **权限与人工**：`accessibility` 必须人工开；`adb_pairing` 会回传一次性配对码；不允许用 adb 代授权（会破坏审批测试/绕过用户确认）。
5. **失败码处置表**：`stale_dump`→重新 dump；`ambiguous`→用 `ref`/`index`；`locked`→`android_unlock` 或要求人工；`secure_window`→只读节点树，别要截图；`unauthorized`→检查 token。
6. **安全边界**：不隐藏无障碍、不规避应用检测、不代用户同意高风险权限。
7. **环境假设**：PC 上要有 adb；桥需要同一局域网；token 只在手机屏幕可见。

### 1.4 一致性保障

`references/tools.md` 由 `scripts/gen_skill_docs.py` 从 `server.py` 的工具注册表生成，CI 里跑 `--check`，工具增删但文档没更新就让构建失败——避免 skill 教 AI 调用不存在的工具。

### 1.5 安装方式

`npx` 复制目录到 agent 的 skill 根（见 2.4），支持 `--target`：`claude`（`~/.claude/skills`）、`agents`（`~/.agents/skills`，本机豆包/Codex 系用这个）、`project`（当前目录 `.claude/skills`）、`print`（只打印路径，不落盘）。

## 2. npx 安装：先把流程讲清楚

### 2.1 `npx` 到底做了什么

`npx <包名>` 不是「安装器」，而是：**去 npm 仓库找这个包 → 下载到本地 npm 缓存 → 执行它 `package.json` 里 `bin` 指向的脚本 → 结束**。它不改全局环境，除非加 `-g`。

所以「支持 npx 安装」的本意是：**我们要发布一个 npm 包，包里的 bin 脚本负责把真正的东西（Python 服务端 / skill 文件）装到该去的地方，然后正常启动**。

三个关键点：
- npm 包必须能被 npm 找到：要么发布到 registry，要么用 `npx github:<owner>/<repo>` 直接从 GitHub 拉（后者不需要 npm 账号）。
- `bin` 脚本只能是 JS/Node（Windows 上用 `cmd` shim 调 `node`）。
- npm 包本身可以很小（几 KB），真正的负载（Python 包、APK）在首次运行时下载。

### 2.2 本项目的现实约束

服务端是 Python（`pyproject.toml`，入口 `android-mcp = android_mcp.server:main`），不是 Node。因此 `npx` 只能做**壳**：壳负责保证 Python 运行时就绪，再把 stdio 交给 `android_mcp.server`。

两种壳的做法：

| 做法 | 流程 | 优点 | 缺点 |
|---|---|---|---|
| 薄壳 + uvx | 壳检测本机 `uv`；有则 `uvx android-mcp@<version>`；没有则提示装 uv 或回退到 `python -m venv` 自建 | 启动快、依赖解析交给 uv；PyPI 一份包同时服务 `uvx` 用户 | 需要本机有 uv 或 Python 3.11+ |
| 自带运行时 | 包内附 Python/venv | 用户零依赖 | 包体积几十 MB、跨平台矩阵爆炸，不现实 |

结论：**npx 只是入口糖，底层必须依赖本机 Python（≥3.11）；真正的原生分发渠道是 `uvx android-mcp`**。这一点必须写进 README，否则用户会以为 npx 能免 Python。

### 2.3 npm 包结构（示意）

```
packages/npm/
├─ package.json        # name: android-mcp, bin: { "android-mcp": "bin/android-mcp.js" }, files: ["bin"]
└─ bin/android-mcp.js  # 找 uv → spawn uvx android-mcp；参数/环境变量原样透传；stdio 继承
```

要点：
- `bin` 里用 `child_process.spawn(..., { stdio: 'inherit' })`，MCP 的 stdio 才能直通，不能缓冲。
- 所有参数（`--transport`、`--port`）与环境变量（`ANDROID_BRIDGE_*`、`ANDROID_ADB_PATH`）不做解析，直接透传。
- 版本对齐：npm 包版本 = Python 包版本，壳里 `uvx android-mcp==<同版本>`，避免「壳新、服务端旧」。
- 失败要给出可执行的下一步（如「未找到 uv，请 `pip install uv` 或改用 `uvx android-mcp`」），退出码非 0，别假装启动成功。

### 2.4 MCP 客户端怎么配

```json
{
  "mcpServers": {
    "android": {
      "command": "npx",
      "args": ["-y", "android-mcp"],
      "env": {
        "ANDROID_BRIDGE_HOST": "192.168.1.20",
        "ANDROID_BRIDGE_PORT": "8765",
        "ANDROID_BRIDGE_TOKEN": "<手机屏幕上那个>"
      }
    }
  }
}
```

等价的 Python 原生写法：`"command": "uvx", "args": ["android-mcp"]`。两种配法在 README 里并列给，别只给一种。

### 2.5 三种发布路径（需要你选）

| 方案 | 需要什么 | 用户怎么装 | 风险 |
|---|---|---|---|
| A. 正式发 npm + PyPI | npm 账号/token（当前 `npm whoami` 未登录）+ PyPI token | `npx -y android-mcp` / `npx -y android-mcp-skill install` | 要维护两套发布流程；包名可能被占 |
| B. 不发 npm，走 GitHub | 仓库公开即可 | `npx -y github:FanchangWang/android-mcp` | 每次执行都拉整仓（慢、依赖 GitHub 可达）；包名带分支写法略丑 |
| C. 只发 PyPI（`uvx`），npm 以后再说 | PyPI token | `uvx android-mcp` | 没有 npx 体验，但最干净 |

我的建议：**先 C 保底（`uvx` 立刻可用），同时按 A 准备两个 npm 包，等你提供 npm 账号后再发；B 只作为临时验证手段**。这样不会因为 npm 认证卡住整个任务。

### 2.6 skill 的 npx 安装

skill 不是「可执行程序」，所以包里的 bin 做三件事：把 `skills/android-mcp/` 复制到 `--target` 指定目录、打印安装后路径、可选 `--check` 校验版本。发布形态可以是同一个 npm 包的第二条 bin（`android-mcp-skill`），也可以独立包 `android-mcp-skill`。

## 3. 公开仓库与签名（任务 4）

- `git init` → 首次提交 → `gh repo create android-mcp --public --source=. --push`（当前 `gh` 已登录 FanchangWang，scope 含 `repo`、`workflow`）。
- 当前目录**还没有 `.git`**，`.gitignore`/`.gitattributes` 已就位，首次提交后生效。
- 签名文件按你的要求入库：`android/app/release.keystore` 提交；口令放 `android/keystore.properties`（本地文件，进 `.gitignore`，同时新增 `*.keystore.properties` 规则）。
- 风险要写明：keystore 公开意味着**任何人都能用它签出同一签名的 APK**，只有口令是门槛；一旦口令泄露，等同于他人可发布「看起来是同一位开发者」的更新。CI 里用 Base64 secret 还原，不落盘到仓库。
- `build.gradle.kts` 增加 `signingConfigs.release`，读 `keystore.properties` 或环境变量（CI 用环境变量），两者都没有时 release 构建直接失败（不产出未签名包）。

## 4. Release workflow（任务 5）

### 4.1 触发与产物

- 触发：push tag `v*`（如 `v1.2.0`）。
- 产物：`AndroidMcpBridge-<tag>-release.apk` + `SHA256SUMS` + `android-tree.sha`，挂到对应 GitHub Release。

### 4.2 「Android 代码没变就不重编」的机制

用 **git tree hash** 做指纹，比文件时间戳可靠：

1. 构建前算 `git rev-parse HEAD:android`，得到 `android/` 子树的哈希（任何 Android 侧文件改动都会变，文档/PC 侧改动不会）。
2. 把它写进 release 资产 `android-tree.sha`（同时写进 release 正文，方便人看）。
3. 打新 tag 时，先找**上一个 `v*` release**，下载它的 `android-tree.sha` 比对：
   - 相同且上一 release 有 APK 资产 → 直接下载该 APK，原样挂到新 release，跳编译（日志里标注 `reused from v1.1.0`）。
   - 不同 → 正常签名编译，上传新 APK 与新 `android-tree.sha`。
4. 找不到上一个 release / 资产缺失 → 视为变更，正常编译（保守策略，不会产出空 release）。

补充约束：
- tag 必须指向包含 `android/` 的提交；`fetch-depth: 0` 才能取到历史 tag。
- `versionCode` 从 tag 计算（`major*10000 + minor*100 + patch`），避免每次手改。
- 复用 APK 时，release 正文要明确写「APK 复用自 vX」，不能让用户以为重新构建过。

### 4.3 Secrets

| Secret | 用途 |
|---|---|
| `ANDROID_KEYSTORE_BASE64` | keystore 文件的 Base64 |
| `ANDROID_KEYSTORE_PASSWORD` | store 口令 |
| `ANDROID_KEY_PASSWORD` | key 口令 |
| `ANDROID_KEY_ALIAS` | key 别名 |

CI 步骤：解码到 `android/app/release.keystore` → 生成 `android/keystore.properties` → `./gradlew assembleRelease` → `apksigner verify` 校验签名 → 上传。

### 4.4 另一个 workflow

`ci.yml`：push/PR 时跑 `uv run pytest`（若有）+ `assembleDebug` + `gen_skill_docs.py --check`，不碰签名，保证主干可构建。

### 4.5 已知风险

- `compileSdk 37` 比较新，GitHub runner 的 SDK 镜像未必自带 `platforms;android-37`；方案里加一步 `sdkmanager "platforms;android-37" "build-tools;37.0.0"`，失败则回退到 runner 自带版本并记录。
- Gradle 首次构建要下 AGP/Compose 依赖，给 `gradle/actions/setup-gradle` 缓存。
- 复用的 APK 与源码不一致的风险由 tree hash 兜住；但**不要把 `versionCode` 打进 tree hash**（它在 gradle 里由 tag 注入），否则每次 tag 都会「看起来变了」。

## 5. 需要你拍板的事

1. `adb_wireless` 要不要也自动进「无线调试」详情页（只读、不代拨开关）？
2. npm 走哪条：A 正式发布（需要你给 npm token/账号）、B 先用 `npx github:` 过渡、C 只发 PyPI 的 `uvx`。
3. skill 默认装到哪个目录：`~/.claude/skills`、`~/.agents/skills`，还是让 `--target` 必填？
4. 公开仓库提交 keystore 这件事，是否确认（口令只留本地 + GitHub secrets）？
5. Release 复用策略是否就按「`android/` tree hash 相同即复用上一 tag 的 APK」执行？

## 6. 里程碑建议

| 里程碑 | 内容 | 依赖 |
|---|---|---|
| M1 | 写 `skills/android-mcp/`（SKILL.md + 4 个 references）+ 生成校验脚本 | 无 |
| M2 | npm 薄壳（server / skill 两个 bin）+ `uvx`/`npx` 两种README 配置 | npm 账号（方案 A）或先用 B 验证 |
| M3 | `git init` + 首次提交 + `gh repo create --public` | 你的 keystore 确认 |
| M4 | `release.yml`（tree hash 复用 + 签名 + apk 校验）与 `ci.yml` | M3 完成，secrets 就位 |
| M5 | 打第一个 tag 验证：改 Android → 编译；不改 → 复用 | M4 |

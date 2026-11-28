# 分发与发布（已定稿并落地）

> 2026-11-28。四项决策已拍板：只从源码用 `uv` 安装（不发 PyPI、不发 npm、不做 `npx`）；skill 默认装到 `~/.agents/skills`；keystore 随公开仓库提交、口令只留本地与 CI Secrets；release 按 `android/` 子树哈希复用历史 APK。

## 1. 安装：clone + uv，没有包管理器

服务端是 Python，用户拿到的是源码。三类用法：

```bash
git clone https://github.com/FanchangWang/android-mcp.git
cd android-mcp && uv sync

uv run android-mcp                        # 临时跑（推荐给 MCP 客户端直接配）
uv tool install --editable .              # 装成全局 android-mcp，git pull 即生效
uv run --directory /path/to/repo android-mcp   # 在别处调用这份代码
```

MCP 客户端配置里 `command=uv`、`args=["run","--directory","<clone 路径>","android-mcp"]`，stdio 直通。

**必须让用户知道的三个前提**（README 里已写）：

1. 需要 `uv` 和 Python 3.11+，这是唯一硬依赖。
2. 没有 PyPI/npm，所以 `uvx android-mcp`、`npx android-mcp` 都不存在，文档里不出现这类命令，避免用户照抄失败。
3. `uv tool install` 的可执行文件在 `~/.local/bin`（Windows `%USERPROFILE%\.local\bin`），要进 PATH。

## 2. Skill

`skills/android-mcp/` 随仓库分发，装到 agent 的 skill 目录：

```bash
uv run python scripts/install_skill.py              # 默认 ~/.agents/skills/android-mcp
uv run python scripts/install_skill.py --target claude   # ~/.claude/skills
uv run python scripts/install_skill.py --target project  # ./.claude/skills
uv run python scripts/install_skill.py --dest <dir>
uv run python scripts/install_skill.py --link --force    # 软链回仓库，改文档即时生效
```

内容：`SKILL.md`（何时用、状态检查、dump→find→act 循环、通道选择、失败码表、配方、边界）+ `references/tools.md`（40 个工具的说明与参数，由 `scripts/gen_skill_docs.py` 从 `server.py` 生成）、`channels.md`、`permissions.md`、`troubleshooting.md`。

一致性靠 CI：`gen_skill_docs.py --check` 比对生成结果，工具改了文档没改就红。

## 3. 仓库与签名

- 公开仓库：<https://github.com/FanchangWang/android-mcp>（`main`，首次提交 `5103b7f`）。
- `android/app/release.keystore` 入库；`android/keystore.properties`（store/key 口令、别名）在本机，已被 `.gitignore` 忽略；根与 `android/` 两处都写了 `!app/release.keystore` 例外。
- `build.gradle.kts` 的 `signingConfigs.release` 先读 `android/keystore.properties`，再读环境变量（CI 用后者）：`ANDROID_KEYSTORE_FILE`（默认 `app/release.keystore`）、`ANDROID_KEYSTORE_PASSWORD`、`ANDROID_KEY_ALIAS`、`ANDROID_KEY_PASSWORD`。
- `versionCode`/`versionName` 支持 `-PversionCode` 或 `ANDROID_VERSION_CODE`/`ANDROID_VERSION_NAME` 注入，本地缺省仍是 `2 / 1.1`。
- GitHub Secrets 已写入四项：`ANDROID_KEYSTORE_BASE64`、`ANDROID_KEYSTORE_PASSWORD`、`ANDROID_KEY_PASSWORD`、`ANDROID_KEY_ALIAS`。

## 4. Release workflow 与实测

`.github/workflows/release.yml`，push `v*` tag 触发：

1. 算 `git rev-parse HEAD:android`；从 tag 算 `versionCode = major*10000 + minor*100 + patch`。
2. 找最近一个已发布的 `v*` release，下载它的 `android-tree.sha` 比对；相同且它有 `AndroidMcpBridge-*.apk` 就下载复用它，跳过全部编译步骤。
3. 不同/不存在 → 还原 keystore、`assembleRelease`、`apksigner verify`、上传。
4. 产物：`AndroidMcpBridge-<tag>-release.apk`、`android-tree.sha`、`SHA256SUMS`，正文注明是复用还是本次编译。

实测两条路径都跑通：

| 版本 | 路径 | 耗时 | 结果 |
|---|---|---|---|
| `v1.0.0` | 首版，签名编译 | 2 分 28 秒 | 8,374,361 字节，证书 SHA-256 `e958a487…dbf4b`，与本地 keystore 一致 |
| `v1.0.1` | 只改 README，复用 v1.0.0 | 15 秒 | 资产名仍是 `AndroidMcpBridge-v1.0.0-release.apk`，正文写明「复用自 v1.0.0、内部版本号仍是 v1.0.0」 |
| `v1.0.2` | `android/` 有改动（`build.gradle.kts`），签名编译 | 1 分 45 秒 | versionCode `10002`，`AndroidMcpBridge-v1.0.2-release.apk` 8,374,841 字节；同 tag 的 ci（python 9s / android 36s）也通过 |
| `v1.0.3` | 只改 `.github/workflows/`（升级 actions），复用 v1.0.2 | 9 秒 | 资产名仍是 `AndroidMcpBridge-v1.0.2-release.apk`，正文写明复用；同 tag 的 ci（python 10s / android 32s）通过，弃用告警清零 |

`.github/workflows/ci.yml`：只在打 `v*` tag（或手动 `workflow_dispatch`）时跑 `uv sync --frozen` + `gen_skill_docs.py --check` + 服务端导入 + `assembleDebug`；push 到 `main` 不再触发。首跑 2 分 5 秒通过（runner 上 platform 37 可用）。

**2026-11-28 修的一处 CI 崩溃**：`android` job 在 `:app:validateSigningDebug` 失败，报 `Keystore file not set for signing config release`。原因是 debug buildType 绑定了 release 签名，而 CI 没有 `ANDROID_KEYSTORE_PASSWORD` / `ANDROID_KEY_PASSWORD`（这两个只在 release workflow 里注入），AGP 便认为签名配置不完整。现在 `build.gradle.kts` 先算 `hasReleaseSigning`：口令齐全（本机 `keystore.properties` 或 CI secrets）才让 debug 用 release 签名，否则回落到 Gradle 默认 debug 签名。两条路径已在本地各跑一次 `assembleDebug` 验证：无口令能编译、有口令产物证书仍是 `e958a487…dbf4b`。

**Action 版本（2026-11-28 升级）**

| Action | 用的版本 | 为什么停在这里 |
|---|---|---|
| `actions/checkout` | `v7` | 最新主版本；v6/v7 只改了凭据落盘方式与 fork PR 防护，默认用法不受影响。要求 runner ≥ 2.327.1（Node 24），GitHub 托管 runner 已满足 |
| `actions/setup-java` | `v6` | 最新主版本；v6 移除了 Adopt 系旧分发，我们用 `temurin` 不受影响，`distribution` / `java-version` 入参未变 |
| `gradle/actions/setup-gradle` | `v5` | **没有上 v6**：v6 把缓存拆成专有的 `gradle-actions-caching`，升级即视为接受 Gradle 商业 ToU，还移除了 configuration-cache 支持。v5 仍是 MIT + 内置缓存，且已完成 Node 24 迁移 |
| `astral-sh/setup-uv` | `v10.4.0` | v8 起不再发布 `v10` 这类主版本 tag，只能写全版本号；v10 在 `release` / `pull_request_target` / `workflow_run` 事件下默认关缓存，我们 tag 触发属于 `push`，缓存照常，另显式 `prune-cache: true` 控制配额 |

若以后决定接受 Gradle 的 ToU，可以把 `setup-gradle` 升到 `v6`，同时给 release/ci 两个 job 显式设置 `cache-disabled: true` 以绕开专有缓存组件。

## 5. 需要提醒用户的点

1. **没有自动更新**。本地安装意味着用户要自己 `git pull`；可编辑安装拉完即生效，不可编辑安装要重跑 `uv tool install --force .`。
2. **`--editable` 依赖 clone 目录还在原处**，挪动或删除仓库会让全局命令失效。
3. **keystore 公开的边界**：没有口令签不了，但口令泄露等于别人能发「同一位开发者」的更新，且更换 keystore 会导致老用户无法覆盖安装（签名变了）。口令只在本机 `android/keystore.properties` 与 Secrets 里各一份，别贴进聊天/issue/日志。
4. **复用 APK 时内部版本号是旧的**：release 正文已如实标注；若用户要求「tag 版本号必须与 APK 内一致」，就得放弃复用、每次重编（约 2.5 分钟），两者不可兼得。
5. **每个 tag 只推一次**：workflow 只监听 tag push，同一 tag 重推或删了重打不会再触发（需要手动 `workflow_dispatch` 才能补）。
6. **GitHub Actions 跑在 ubuntu 上**：本地 Windows 打包的 `gradlew.bat` 不影响，但 `chmod +x android/gradlew` 已在 workflow 里处理；如果以后把 `gradlew` 的可执行位换了，记得保留。

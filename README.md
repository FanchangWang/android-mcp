# android-mcp

让任意 MCP 客户端（Claude Desktop、Cursor、自研 Agent）驱动一台真实 Android 手机：读界面树、按节点或坐标点击、输入、截图、装卸应用、跑批量流程。

两条可互换的通道：

| 通道 | 前提 | 强项 |
|---|---|---|
| `adb` | 电脑上有 adb，调试已开 | 装包、授权、logcat、快 |
| `a11y` | 手机装 `AndroidMcpBridge`，无障碍已开，同局域网 | **不需要 ADB**、节点树更全、中文输入 |

保留两条是因为任何一条都不通吃：部分 App 检测到调试开启就拒绝运行，另一部分检测到无障碍就禁用功能。路由按「每个包一份 profile」选通道，并如实回报本次用了哪条。

> 仓库不含任何个人数据：无账号、设备序列号、令牌或应用清单，示例全部是占位符。

## 快速开始

```bash
git clone https://github.com/FanchangWang/android-mcp.git
cd android-mcp
uv sync
```

```bash
uv run android-mcp                                    # 纯 ADB 模式，stdio MCP 服务端
pwsh scripts/build_apk.ps1                            # 构建桥
pwsh scripts/install_bridge.ps1 -Serial <serial>      # 装包 + 授权 + 重设无障碍 + 打开 App
```

然后在手机上打开 `AndroidMcpBridge` → 「连接」页确认「运行中」→ 抄下令牌卡里的那串，填进 `.env` 的 `ANDROID_BRIDGE_TOKEN`。

完整环境、配置项、装包细节见 [`docs/operations.md`](docs/operations.md)。

## 文档

| 文档 | 读它来了解 |
|---|---|
| [`docs/architecture.md`](docs/architecture.md) | 为什么双通道、能力矩阵、选路与 profile、节点模型、安全边界、限制 |
| [`docs/bridge.md`](docs/bridge.md) | 手机端 APK：权限门、四页界面、审批流程与状态值、亮屏机制、重装后果 |
| [`docs/pairing.md`](docs/pairing.md) | PC 主动配对、手机单次确认、白名单与按机器撤销 |
| [`docs/permissions.md`](docs/permissions.md) | 16 项权限的唯一权威表：谁授、怎么获得、能做什么、验证状态 |
| [`docs/operations.md`](docs/operations.md) | 安装、配置、装桥、发布签名、版本口径、故障处置 |
| [`skills/android-mcp/`](skills/android-mcp/SKILL.md) | 给其它 AI Agent 的操作手册（随仓库分发） |

## 配套 Skill

光有工具名，别的 AI 仍不知道「先 dump 再 tap」「两条通道何时选哪条」「哪些权限必须人点」。`skills/android-mcp/` 把这些固化成可加载的 skill：

```bash
uv run python scripts/install_skill.py                    # 默认 ~/.agents/skills
uv run python scripts/install_skill.py --target claude     # ~/.claude/skills
uv run python scripts/install_skill.py --link --force      # 软链到仓库，改文档即时生效
```

结构：`SKILL.md`（入口 + 核心循环 + 失败码处置）+ `references/tools.md` + `references/permissions.md` + `references/playbook.md`。

`tools.md` 由 `scripts/gen_skill_docs.py` 从 `server.py` 的工具注册表生成，CI 的 `--check` 会在工具改了文档没改时让构建失败，避免 skill 教 AI 调不存在的工具。

## 用 MCP 客户端连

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

stdio 必须直通，不要中间套 `| tee` 或缓冲层。只连 ADB 时可留空 `ANDROID_BRIDGE_*`。

## 许可

MIT

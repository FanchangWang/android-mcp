# 修复台账

跨版本的问题索引。每条给「现象 / 原因 / 处置」，用于回溯「某个行为为什么是这样」。界面结构相关的条目见 [UI_1.4_STRUCTURE_REWRITE.md](UI_1.4_STRUCTURE_REWRITE.md) 的 S 系列。

## 修复反馈区

| 编号 | 级别 | 复核结果 | 原因 | 修复说明 |
|---|---|---|---|---|
| F-01 | 高 | ✅ 已修 | 审批队列只在 `onResume` 回检，用户从设置页直接回主界面时 Activity 不被 resume，请求永久 `pending_user` | 改为 Handler 每 1.2s 轮询目标权限，与前后台状态解耦；授权后若窗口无焦点用 `REORDER_TO_FRONT` 拉回；90s 超时记 `pending_manual` / `denied_user` 后继续下一项 |
| F-02 | 中 | ✅ 已修 | 批次内全部已授予时 checkbox 全为禁用态，点「同意所选」只报「没有勾选任何权限」，界面空转 | 服务端预判全已授予直接返回 `finished` + `results` + `summary`，不拉起界面；Activity 侧再加 `finishIfNothingToAsk` 兜底 |
| F-03 | 低 | ✅ 已修 | 审批页副标题重复客户端名 | 文案改为「来自 <client_id> 的请求，请逐项确认：」 |
| F-04 | 低 | ✅ 已修 | 文档未记录 HyperOS 把电池优化换成厂商「耗电详情」页、悬浮窗为两级列表 | 权限表与操作路径补进 [`../../permissions.md`](../../permissions.md)、[`../../operations.md`](../../operations.md) |
| F-05 | 低 | ⏭️ 不改 | 审批结果只存内存，重装/重启后旧 `request_id` 变 `not_found` | 列为已知限制：PC 对 `not_found` 重发即可，避免落盘敏感请求历史 |
| F-06 | 中 | ✅ 已测 | `adb_wireless` 引导跳转未实测 | 实测：adb 关闭时点同意直接落到开发者选项页，90 秒未开开关记 `pending_manual`；期间发现 F-07 |
| F-07 | 高 | ✅ 已修 | `adb_wireless` 只用 `adb_wifi_enabled` 单条件判定，`adb_enabled=0` 时仍报已授予 | 改为 `adb_enabled==1 && adb_wifi_enabled==1`；实测关 adb 后立刻变 false，桥再开后电脑自动重连 |
| F-08 | 中 | ✅ 已修 | `/v1/health.package` 取最后一个无障碍事件包名，设置页打开后仍返回 `com.android.systemui` | 改为优先取活动窗口根节点包名；`activity` 仅在类名以 `Activity` 结尾时输出 |
| F-09 | 中 | ✅ 已修 | 审批页被返回键关闭时 `state=aborted` 但 `results=[]`，PC 不知哪项未处理 | `onDestroy` 对未处理项补 `{permission, state:"aborted", note:"审批界面被关闭，未处理"}` |
| F-10 | 低 | ⏭️ 记录 | 无悬浮窗且 App 在后台时，HyperOS 仍能拉起审批页，`failed_launch` 在本机复现不出 | 保留该分支作为其它 ROM 的兜底，文档标注为未复现 |
| F-11 | 中 | ✅ 已测 | 从设置页直接返回时审批页停在 `pending_user`，不判定也不往下走 | 跳转后每 700ms 轮询：先查真实授权态，再用前台包名判「设置页 → 回到本 App 连续 2 tick」；未授权即 `denied_user`（引导类 `pending_manual`）并进入下一项。实测约 1.5~2 秒判定并关页 |
| F-12 | 中 | ✅ 已修 | 批量默认勾选所有未授予项，含高风险权限，用户可能不看就整批同意 | 默认只勾无风险说明的项，高风险项必须自己勾；一项未勾时「同意所选」置灰 |
| F-13 | 低 | ✅ 已修 | 单条审批底部统一写「同意后跳到系统设置」，对系统弹框类与自动生效类是误导 | 按 `Permissions.how()` 分四种提示；`adb_pairing` 单独说明 |
| F-14 | 低 | ✅ 已修 | 界面中英文混排、旧 View 页无统一风格 | 全量迁 Compose + 统一主题 token；文案统一中文，只保留 MCP / ADB / Token 等专业词 |
| F-15 | 低 | ⏭️ 记录 | 权限申请原先内嵌在主界面，App 在后台时看不到审批 | 改为独立的半透明对话框式 Activity，配合悬浮窗可后台浮屏；无悬浮窗设备保留 `failed_launch` 兜底 |
| F-16 | 低 | ✅ 已修 | 升级后无障碍重绑要几秒，界面这期间显示「已锁定」，看起来像授权丢了 | 增加「系统已勾选但服务未连上」判定，显示「无障碍正在重连」，几秒后自动恢复 |
| F-17 | 中 | ✅ 已修 | 批量「只勾无风险项」太保守，多项批次还要手动补勾 | 改为未授予项默认全勾、用户手动取消；全取消时按钮置灰（本条推翻 F-12 的默认策略，风险文案仍逐项展示） |
| F-18 | 低 | ✅ 已测 | `adb_pairing` 长期标 `unsupported`，不确定能否自动拿码 | 实测无障碍树可读到「WLAN 配对码」与「IP 地址与端口」，用该码 `adb pair` 成功且原连接未断，不需要先删已有配对 |
| F-19 | 中 | ✅ 已测 | 需确认 APK 自己的无障碍服务能否读到 `AdbWirelessDialog` | 实测 `GET /v1/ui` 抓到该对话框，明文含 6 位码与端口，配对成功、原连接未断 |
| F-20 | 高 | ✅ 已修 | 自动配对连续三次停在 `pending_user`：把页面**大标题**当成列表行去点，标题无反应，`pairClickedWireless` 永不置位 | ①先判「已在无线调试页」则直接点配对入口；②行筛选加 `height ≥ 120px` 排除标题；③入口与配对项加副标题备用匹配；④加 `PairFlow` 日志 |
| F-21 | 中 | ✅ 已测 | 前端读码跑通后，PC 侧仍手工 `adb pair`，`permission_status` 不消费 `pair` 字段 | 完成端到端验证；PC 侧自动配对（`AdbChannel.pair()` + 按 `request_id` 去重）列为下一步 |
| F-22 | 中 | ✅ 已修 | APK 源码 Java 与 Kotlin 混用（11 + 11 个文件），源码还在 `src/main/java` 下 | 11 个 Java 类全部改写 Kotlin（无状态用 `object`，组件静态入口用 `companion object`），源码迁 `src/main/kotlin`；`HttpBridge.token` 收敛为 `private set` + `rotateToken()`；`clean assembleDebug` 与真机接口复测一致 |
| F-23 | 低 | ✅ 已修 | 仓库无 `.gitattributes`，换行符不受控；多个应为 LF 的文件实为 CRLF；`.gitignore` 覆盖不全 | 根 `.gitattributes` 设 `* text=auto eol=lf` 并逐类固定，二进制单列；根 `.gitignore` 补齐 Python/Android/编辑器规则；`android/` 下独立配置；CRLF 文件统一转 LF 并全仓扫描 |
| F-24 | 中 | ✅ 已修 | `adb_wireless` 只把用户送到开发者选项列表，还需人工滚到「无线调试」并手拨 | 新增自动流程：进「无线调试」页并代点开关，3 秒冷却防二次点击关回去；`adb_enabled=0` 时不代拨直接 `pending_manual`。实测 4 秒 `granted`，adb 自动重连 |
| F-25 | 高 | ✅ 已测 | adb 断开后 `android_app_list` 完全失效：桥没有列应用端点，快捷方式类 App 的 `getLaunchIntentForPackage` 又返回 null | 新增 `Apps.kt` 与 `GET /v1/apps`（`QUERY_ALL_PACKAGES` + `<queries>`，安装即得），默认列桌面应用，`all=1` 列全部，`q=` 过滤；a11y 通道改走该端点 |
| F-26 | 中 | ✅ 已测 | `/v1/launch` 只给包名时只有一条路径，快捷方式类 App 直接 `unsupported` | 改走候选链：launcher intent → LAUNCHER 组件 → MAIN 组件 → 已导出活动（优先 Main/Home/Launcher/Splash），返回 `component` / `attempts` / `rescued` |
| F-27 | 中 | ✅ 已修 | 权限模型只覆盖七类，文件存储、装 APK、使用情况、勿扰、短信既没声明也没纳入审批 | Manifest 补 9 项声明；`Permissions` 增加 6 项；审批页补 `READ_SMS` 运行时弹框；逐项评估后不加的见 [`../../permissions.md` §4](../../permissions.md) |
| F-28 | 高 | ✅ 已修 | 新包装机后 `/v1/apps` 只返回 1 条，`QUERY_ALL_PACKAGES` 却是 granted；MIUI 在之上又叠了厂商运行时权限 | 声明 `com.android.permission.GET_INSTALLED_APPS`，`appListGranted()` 动态判定；审批页走系统弹框。实测弹框后清单从 1 条变 185 条 |
| F-29 | 中 | ✅ 已修 | `/v1/apps?q=抖音` 恒返回 0 条，中文查询拿到的是 `%E6%8A%96%E9%9F%B3` 原文 | `HttpBridge.parseQuery` 统一 `URLDecoder.decode(..., "UTF-8")`，失败回落原文 |
| F-30 | 中 | ✅ 已测 | `/v1/appstop` 在 a11y 通道返回 `ok` 但进程没死，PC 会误以为停成功 | 端点保留为「尽力而为」并返回 `scope:background`，`android_app_stop` 在 a11y 通道的 `detail` 明确标注；真停走 adb `am force-stop` |
| F-31 | 低 | ✅ 已测 | 包名冷启动时 MIUI 叠「启动应用」确认框，自动化卡住 | 不改代码（ROM 管控）；选「始终允许」后进白名单；**卸载/重装会清掉白名单**，文档三处写明 |
| F-32 | 低 | ✅ 已测 | MIUI 敏感权限还有「危险」说明页，`ACTION_MANAGE_UNKNOWN_APP_SOURCES` 带 `package:` 仍落到应用列表 | 跳转链不改；审批页给 `install_packages` / `usage_stats` 各加一条 MIUI 路径提示 |
| F-33 | 高 | ✅ 已修 | debug 与 release 用不同密钥，`install -r` 互相覆盖失败，联调要卸载重装、丢全部状态 | debug 复用 `signingConfigs.release`，两包指纹一致；实测双向覆盖成功且数据保留，仅历史 debug 旧包需最后一次卸载 |
| F-34 | 中 | ✅ 已测 | `/v1/audio` 返回 `restore:3` 表示静音几分钟后自动解除，长流程中途会重新出声 | 不改行为（自动恢复是保护）；文档与 skill 写明「长流程每段操作前补发一次 `mute`」 |
| F-35 | 低 | ✅ 已测 | Lynx/Canvas 类 App 节点树 text 全空，文本查找与断言全部空跑 | 不改代码（宿主无文本节点）；口径写入架构篇：这类应用仍可 `channel=a11y` 点击，但定位必须截图 + 坐标 |

F-36 ~ F-43 是 1.4 收尾的通道与路由代码审计条目，含现象、原因与修复说明，见 [`CODE_AUDIT_ROUTER.md`](CODE_AUDIT_ROUTER.md#修复反馈区)。

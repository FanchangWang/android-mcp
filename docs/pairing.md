# 配对：让 PC 连上一台手机

桥默认要一串令牌。这串令牌只在手机屏幕上，换一台电脑就得抄一次，也很难按机器撤销。配对把这件事改成一次确认：**电脑发起请求、手机弹窗、点一次同意，之后长期可用，随时可按机器撤销**。

只保留「同意 / 拒绝」两种结果，没有「仅这一次」。清空名单或撤销单条都会让对应电脑立刻失去访问权。

## 1. 流程

1. PC 扫描到设备（mDNS / UDP 广播 / adb forward，见 [`bridge.md`](bridge.md)）。
2. `android_bridge_pair(host, port)` 向手机发 `POST /v1/pair/request`，带 `client_id` 与主机名。
3. 手机校验限流后生成请求（30 秒有效），弹出确认页：电脑名、`client_id`、来源 IP，两个按钮「拒绝 · 30s」「同意」；倒计时显示在拒绝按钮上，归零即自动拒绝。
4. 点「同意」→ 手机为此电脑生成一条白名单记录与独立令牌；点「拒绝」或倒计时归零 → `denied`（`reason` 分别为 `denied by user` / `no answer within 30 s`），不留记录。
5. PC 轮询 `GET /v1/pair/status?request_id=`（2 秒一次）：`approved` 时拿到令牌并写入本地配置，之后直接连。

## 2. 接口

| 方法 | 路径 | 鉴权 | 说明 |
|---|---|---|---|
| GET | `/v1/hello` | 免令牌 | 只返回 id、别名、版本、`pairing` 与已配对数量 |
| POST | `/v1/pair/request` | 免令牌（限同网段） | 建待审请求；同一 `client_id` 已配对时直接返回 `approved`，不重发令牌 |
| GET | `/v1/pair/status` | `request_id` 即凭证（限创建请求的同一 IP） | `pending_user` / `approved` / `denied` / `expired` / `failed_launch`；换了来源 IP 返回 `wrong_peer` |
| GET | `/v1/pair/devices` | 需令牌 | 白名单列表，不含令牌哈希 |
| POST | `/v1/pair/revoke` | 需令牌 | `entry_id` 单条撤销，或 `all=true` 清空 |

除这三个免令牌端点外，读屏、截图、点击、短信等一律需要 `Authorization: Bearer`。免令牌端点不吐任何屏幕内容或凭证。

## 3. 白名单

每条记录：`entry_id`、`client_id`、`client_name`、`ip_first`、`ip_last`、`created`、`last_seen`、`token_hash`。

- 鉴权：Bearer 命中手机全局令牌，或命中任一 `token_hash`。明文令牌不落盘，只存 SHA-256。
- 撤销后该电脑下一次调用得到 `401` + `code: paired_revoked`，PC 侧提示重新配对；其它电脑不受影响。
- 上限 8 台。满额时新请求直接拒绝，提示先在手机上撤销。
- 「轮换令牌」只作用于手工抄令牌通道，不连带清空白名单；两套凭证分开管。
- 列表按最近使用排序，主界面显示 `电脑名 / client_id / 最近来源 IP / 最近使用时间`，每条右侧「撤销」。

## 4. 防滥用

- 同 IP 60 秒只能发起一次；全局同时只允许一条待审请求，重复请求复用同一条。
- `request_id` 30 秒过期；令牌只在第一次查询时下发一次，再查只报状态。查询还要求来源 IP 与发起请求的 IP 一致，同网段第三者猜中 id 也拿不到令牌。
- 请求体上限 4 MB，超长直接断开。
- 白名单**不靠 `client_id` 免令牌**：`client_id` 是电脑自己填的字符串，谁都能冒充。永久凭证必须是手机签发的随机令牌。
- IP 只记录、不参与鉴权（DHCP 会变），避免正常换地址就被锁在门外。
- 撤销过的令牌哈希保留最近 20 条，用来把 `401` 报成 `paired_revoked` 而不是「令牌抄错」。

## 5. 弹窗失败

Android 10 起后台启动 Activity 会被系统静默拦掉。配对请求会**同时**尝试弹页并发一条高优先级通知（有通知权限时）；从通知点进来是可靠入口。若两者都不可用，状态记 `failed_launch`，PC 侧提示「请在手机上打开 App 完成配对」，不会静默挂起。

## 6. PC 侧

- `android_bridge_pair(host, port, client_id, wait)`：默认阻塞 20 秒等确认；`wait=0` 立即返回 `pending_user`，再用 `android_bridge_pair_status(host, port, request_id)` 续查。
- `android_bridge_devices()` 列白名单，`android_bridge_revoke(entry_id / all_devices)` 撤销。
- 配对成功后令牌写入 `~/.config/android-mcp/bridge.json`（可用 `ANDROID_MCP_CONFIG_DIR` 改目录），权限 `0600`；下次启动自动读取。环境变量 `ANDROID_BRIDGE_TOKEN` 仍然优先。
- `android_bridge_discover` 的候选会附 `hello` 与 `paired`，AI 能先看清哪台已配对再决定。

## 7. 验收

1. 干净手机 + 新电脑，`android_bridge_pair` 走到 `approved`，全程不抄令牌。
2. 点「拒绝」→ PC 收到 `denied`；60 秒后可再次发起。
3. 30 秒不点 → 倒计时归零后页面自动拒绝，PC 收到 `denied` + `reason=no answer within 30 s`，手机无残留记录。
4. 已配对电脑重启后免配对直连。
5. 手机上撤销某条 → 该电脑 `401 paired_revoked`，另一台正常。
6. 非白名单且无全局令牌的设备访问 `/v1/ui` 仍 `401`。
7. 后台弹不出时走通知；PC 拿到明确状态而不是卡死。

# 架构与协议

## 数据流

```
HighClaws 沙盒                      手机 App
  hc sshd (127.0.0.1:2022)  ◀──VLESS+Reality(443)──  Go: sing-box vless outbound
        ▲                                                   │
        │ tcpip-forward 127.0.0.1:<port>                    │ SSH client (tunnel<port>@sandbox)
        │                                                   ▼
  127.0.0.1:<port>  ◀─────────── forwarded-tcpip ────  Go: ssh.Client.Listen
        │                                                   │
   ssh -p <port> user@localhost                             ▼
                                                    Go: in-process SSH server
                                                         │ exec / shell
                                                         ▼
                                                    Kotlin Executor (AIDL / ProcessBuilder)
                                                    ├─ Root:        su -c
                                                    ├─ Shizuku:     UserService (uid 2000) → /system/bin/sh
                                                    └─ Accessibility: 手势 / 节点树 / 截图
```

## Endpoint

`hc sandbox get-endpoint <id> <name>` 输出 base64url（无填充）JSON：

```json
{
  "server": "...", "destination": "10.x.x.x", "uuid": "...",
  "pbk": "...", "sid": "...", "sni": "...",
  "key": "-----BEGIN OPENSSH PRIVATE KEY-----...",
  "host_key": "ssh-ed25519 AAAA...",
  "port": 2222
}
```

- 前 6 个字段来自沙盒的 `mapped_ports.reverse_ssh`；`key`/`host_key`/`port` 来自
  `POST /mgr/api/v1/ssh/clients {name}`。
- 传输：VLESS 连 `server:443`，flow `xtls-rprx-vision`，TLS SNI = `sni`，uTLS = `chrome`，
  Reality publicKey = `pbk`、shortId = `sid`，目标 `destination:2022`。
- SSH：用户 `tunnel<port>`，私钥 = `key`，严格校验 `host_key`。
- 反向转发：请求沙盒监听 `127.0.0.1:<port>`，端口范围 2222–2231，最多 10 台设备。
- keepalive 30s，断线退避 1s → 10min。

参考实现：`hc-cli/src/commands/safe-expose.ts`、`hc-cli/proxy-helper/ssh_tunnel.go`。

## 出网代理（hc-proxy）

把 `hc-cli/proxy-helper`（`hc-proxy serve` / `keygen`）搬到 `node/proxy.go`，让沙盒的浏览器经手机的网络出网：

```
沙盒浏览器 ──SOCKS5(10.8.255.254:1080)──▶ WireGuard 10.8.0.0/16 ──▶ 手机上的 WireGuard 设备
                                                                       │ netstack TUN
                                                                       ▼
                                                          go-socks5 → 手机自身网络 → 目标站
```

- 常量与 cli 一致：客户端虚拟地址 `10.8.255.254`，SOCKS5 监听 `10.8.255.254:1080`，MTU 1420，
  `persistent_keepalive_interval=25`，`allowed_ip=10.8.0.0/16`，`preshared_key` 可选。
- 配置四字段同 `hc-proxy serve` 的 stdin JSON：`endpoint`（Server WireGuard Endpoint，host:port）、
  `serverPublicKey`、`presharedKey`、`privateKey`；客户端密钥对由 `ProxyKeygen` 生成（`hc-proxy keygen`）。
- gomobile 导出：`ProxyKeygen() (string, error)`、`StartProxy(*ProxyConfig, Callback)`、`StopProxy()`；
  状态复用 `Callback`（`connecting` / `connected` / `disconnected` / `error`），另有 `log` 状态只记日志不改状态。
- 状态语义：listener 起来后先报 `connecting`（等待 WireGuard 握手）；轮询 `device.IpcGet()` 的
  `last_handshake_time_sec`，握手成功后才报 `connected`，15s 内没握手报 `error`（超时），握手超过 4 分钟未刷新
  再报 `error` 并在恢复后回到 `connected`。旧实例被替换后不再上报状态（避免慢停止覆盖新状态）。
- 来源限制：SOCKS5 监听只接受来源 IP `10.8.255.1`（WireGuard 对端）的连接，其它来源立即关闭并以 `log`
  状态限速记录（5s 一条）。Socks5 本身保持 `hc-proxy` 的无用户密码协议（cli/沙盒侧客户端不支持鉴权）。
- 生命周期：代理由 `HcNodeService` 前台服务托管（`ACTION_START_PROXY` / `ACTION_STOP_PROXY`），与隧道共享
  `specialUse` 通知和 `PARTIAL_WAKE_LOCK`；`disconnect`、`onDestroy`、`onTaskRemoved`、隧道启动失败都会停止代理；
  Kotlin 侧用递增的代次号防 start/stop 竞态，且所有 `GoBridge.stop*` 都在 IO 线程执行。
- 校验：`endpoint` 必须能通过 `net.SplitHostPort` 且端口 1–65535、不含换行；空白 `presharedKey` 视为未设置。
- 客户端公钥填进网页控制台后，沙盒侧才把 10.8.0.0/16 路由到这台手机。
- 传输层（VLESS + Reality）与 `hc-proxy ssh-tunnel` 等价的部分已由 `node/transport.go` 的
  `newTunnelDialer` 提供，不重复实现；`forward <port>` 是给 `ssh -o ProxyCommand` 用的本地端口转发，
  手机上由 `newTunnelDialer` 直接拨号，没有对应入口。

## 三档控制通道

| 通道 | 权限 | 能做什么 | 限制 |
|---|---|---|---|
| Root | uid 0 | 任意 shell | 需已 root |
| Shizuku | uid 2000（ADB shell） | `input`、`uiautomator dump`、`screencap`、`am`、`pm`、`dumpsys` 等 | 重启后需手动重启 Shizuku；`input text` 不支持中文 |
| 无障碍 | App 自身权限 | 手势点击/滑动、设置文本（含中文）、读节点树、截图、启动 Activity | 不能执行 shell；命令由 App 翻译 |

Auto 模式按 Shizuku → 无障碍 顺序选择可用的一档；Root 只在手动选择时使用。

- 命令策略：`CommandPolicy` 在 `Dispatcher` 里先于任何通道执行。默认白名单（`input`/`screencap`/`uiautomator dump`/
  `am start|force-stop`/`pm list|path|dump`/`dumpsys window`/`settings get|list`/`getprop`/`wm`/`ls`/`cat`/`pwd`/`id`/
  `echo`/`date`），拒绝 shell 操作符与重定向、破坏性命令与受保护路径；App 内「允许任意 shell」开关默认关。
- 无障碍：默认禁用，需 App 内「允许无障碍控制」开关（带风险确认弹窗）授权，且只在隧道 `CONNECTED` 时执行。
- 凭据存储：`Prefs` 用 Android Keystore AES-256-GCM 加密 endpoint / SSH 密码 / WireGuard 私钥与 PSK，
  旧明文首读迁移；`AndroidManifest` 关闭 `allowBackup` 并配 `dataExtractionRules` / `fullBackupContent`。

## 构建

1. `node/`（先 `cd node` 再 bind，必须带 `-tags with_utls`）：
   ```sh
   cd node && gomobile bind -target=android/arm64 -androidapi 30 -tags with_utls \
     -ldflags "-s -w" -trimpath -o ../android/app/libs/hcnode.aar .
   ```
2. `android/`：`cd android && gradle assembleRelease`（release 需先有 `libs/hcnode.aar`）
3. CI：`.github/workflows/ci.yml` 在 PR / main 上跑 Go 侧 `go mod tidy -diff`、`go vet -tags with_utls ./...`、
   `go build -tags with_utls ./...`、`go test ./...`；`.github/workflows/release.yml` 只在 `v*` tag 或手动触发时
   构建 APK（tag 构建校验 `versionName` 与 tag 一致）。

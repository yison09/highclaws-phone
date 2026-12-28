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
  状态复用 `Callback`（`connecting` / `connected` / `disconnected` / `error`）。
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

Auto 模式按 Root → Shizuku → 无障碍 顺序选择可用的一档。

## 构建

1. `node/`：`gomobile bind -target=android/arm64 -androidapi 30 -o android/app/libs/hcnode.aar ./node`
2. `android/`：`gradle assembleDebug`

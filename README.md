# HighClaws Phone

把一台 Android 手机接入 [HighClaws](https://highclaws.com) 沙盒：手机作为 Safe Connect 的「一台电脑」反连沙盒，
沙盒里的 AI 用 `ssh -p <端口> user@localhost` 连进来后，直接拿到手机的 adb 级控制能力
（Root / Shizuku / 无障碍三档，按可用性自动降级）——点击、滑动、输入、截图、读界面、启动 App。

> **English**: An Android app that turns a phone into a HighClaws sandbox device over the `hc` CLI Safe Connect
> tunnel (VLESS + Reality → reverse SSH). The sandbox agent SSHes into the phone and gets adb-level control via
> Shizuku, Root, or an AccessibilityService fallback.

> **English README**: [README.en.md](README.en.md)

## 功能

- **Safe Connect 设备端**：内置 VLESS + Reality 隧道客户端 + SSH 反向转发，与 `hc safe-expose` 同协议
- **三档控制通道**：Shizuku（ADB 级 uid 2000）→ 无障碍服务自动降级；Root（`su`）需手动选择
- **App 内 SSH 服务端**：沙盒直接 `ssh -p <端口> user@localhost 'screencap -p'`，不需要在手机上跑 Termux
- **出网代理（`hc-proxy`）**：内置 WireGuard 客户端 + SOCKS5（`10.8.255.254:1080`），手机即可充当沙盒浏览器的出口代理（与 `hc proxy` / `hc-proxy serve` 同协议），客户端密钥对由 App 生成；由前台服务托管、WireGuard 握手成功后才显示「运行中」，SOCKS5 只接受 WireGuard 对端 `10.8.255.1` 接入
- **无障碍翻译层**：把 `input tap/swipe/text`、`screencap -p`、`uiautomator dump`、`am start`、`pm list packages`、`dumpsys window` 等命令翻译成无障碍 API（支持中文输入）
- **常驻前台服务**：`specialUse` 前台服务 + WakeLock + 开机自启，断线自动重连
- **小巧**：release APK ≈ 7.8 MB（R8 + 资源收缩 + Go `-s -w` + 字体子集，仅 arm64）
- **界面**：Jetpack Compose，HighClaws 官网风格（天蓝渐变 + 橙色强调 + Inter 字体）；支持应用内切换 English / 简体中文（跟随系统）

## 工作原理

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
                                                    Kotlin Executor
                                                    ├─ Root:        su -c
                                                    ├─ Shizuku:     UserService (uid 2000) → /system/bin/sh
                                                    └─ Accessibility: 手势 / 节点树 / 截图
```

协议细节见 [docs/architecture.md](docs/architecture.md)。

## 安装

1. 从 [Releases](../../releases) 下载 `highclaws-phone.apk`（仅 arm64-v8a，Android 11 / API 30 及以上）
2. 安装 APK（个人构建，用 debug 证书签名）
3. 可选：安装 [Shizuku](https://github.com/RikkaApps/Shizuku)，在无线调试里启动并给本 App 授权

## 使用

1. 在 HighClaws 控制台 → 沙盒 → Connect Computer → Safe Connect 添加一个设备名（例如 `my-phone`）
2. 在沙盒里取 endpoint（Base64 字符串，含隧道地址、密钥、端口）：
   ```sh
   hc sandbox get-endpoint <sandbox-id> my-phone
   ```
3. 打开首页「连接配置」，粘贴 endpoint 和密码（支持从链接导入端点），选好档位后点「保存并连接」。下次可直接在首页连接或断开。点「权限管理」检查授权，点右上角设置查看连接详情。
4. 在沙盒里确认设备在线并拿到端口：
   ```sh
   hc sandbox ls-clients <sandbox-id>
   ```
5. 从沙盒 SSH 进手机：
   ```sh
   sshpass -p '<密码>' ssh -o PubkeyAuthentication=no -p <PORT> highclaws@localhost 'screencap -p > /tmp/s.png'
   ```

### 出网代理（让沙盒浏览器经手机出网）

1. 在 HighClaws 控制台 → 沙盒 → 浏览器出口代理（Egress Proxy）里记下「服务端 WireGuard 端点」（`ip:port`）和「服务端 WireGuard 公钥」；或者用 CLI：
   ```sh
   hc sandbox inspect <sandbox-id>   # provision.ProvisionProxy_result.upstream_ip + mapped_ports.wireguard
   hc sandbox egress get <host>      # wg_local_public_key
   ```
2. 点击首页「出网代理」卡片的文字进入配置页（右侧开关可直接启停已配置的代理），填写 **Server WireGuard Endpoint**、**Sandbox WireGuard Public Key**，
   **Preshared Key** 按需填写（可留空），点「启动代理」；首次启动会自动生成客户端密钥对。
3. 配置页出现 **Client WireGuard Public Key** → 点「复制公钥」，填回网页的「客户端 WireGuard 公钥」并打开「出口代理开关」
   （或 `hc sandbox egress set <host> on --public-key <客户端公钥>`；要 psk 再加 `--preshared-key`，会提示输入）。
   连接（`hc sandbox egress get <host>` 里 `healthy` 为 true）和开关（`--switch-status` 里 `enabled` 为 true）两样都开才会生效。
4. 代理状态从「启动中」变成「运行中」需要先完成 WireGuard 握手（超时/握手丢失会显示明确错误）；之后沙盒里走 `10.8.255.254:1080` SOCKS5 的流量就会从手机自身的网络出去。
   代理运行在 `HcNodeService` 前台服务里（常驻通知 + PARTIAL_WAKE_LOCK），断开隧道、服务销毁或从最近任务划掉 App 时都会自动停止。SOCKS5 仍按 `hc-proxy` 协议不设用户名密码，但只接受 WireGuard 对端 `10.8.255.1` 的连接，其它来源会被直接关闭并写入日志。

## 控制通道

| 通道 | 权限 | 能做什么 | 限制 |
|---|---|---|---|
| Root | uid 0 | 任意 shell（受命令策略约束） | 需已 root，且只能在档位里手动选择 |
| Shizuku | uid 2000（ADB shell） | `input`、`uiautomator dump`、`screencap`、`am`、`pm`、`dumpsys` 等 | 重启后需手动重启 Shizuku；`input text` 不支持中文 |
| 无障碍 | App 自身权限 | 手势点击/滑动、设置文本（含中文）、读节点树、截图、启动 Activity | 不能执行 shell；命令由 App 翻译；需用户开启「允许无障碍控制」且仅在隧道连接时可用 |

### 命令策略

沙盒通过 SSH 发来的命令默认走**白名单策略**（`CommandPolicy`）：

- 默认只放行 `input tap/swipe/text/keyevent/drag`、`screencap`、`uiautomator dump`（路径限 `/sdcard/`）、`am start/force-stop`、`pm list/path/dump`、`dumpsys window`、`settings get/list` 以及 `getprop`/`wm`/`ls`/`cat`/`pwd`/`id`/`echo`/`date` 等只读命令；
- 含 shell 操作符/重定向（`;`、`|`、`&`、`` ` ``、`$(`、`>`、`<`、换行）的命令一律拒绝；
- `rm`、`dd`、`mkfs`、`chmod`、`chown`、`mount`、`reboot`、`su` 等破坏性命令，以及 `/system`、`/vendor`、`/data/system`、`/proc`、`/sys` 等受保护路径一律拒绝；
- 需要执行其它命令时，在 App 里打开「允许任意 shell」开关（默认关，开启前会弹出风险确认）。

Auto 模式按 Shizuku → 无障碍 顺序选择可用的一档；Root 只在手动选择 ROOT 档位时使用。无障碍通道默认关闭，需在 App 内打开「允许无障碍控制」开关，且仅在隧道已连接时可用。

## 构建

### GitHub Actions（推荐）

推送 `v*` tag（或手动 `workflow_dispatch`）会触发 `.github/workflows/release.yml`：
安装 JDK 17 / Android SDK / NDK 28.2 / Go 1.26 / gomobile → 构建 Go AAR → `gradle assembleRelease` → 创建 GitHub Release 并上传 APK。

### 本地（Windows）

`scripts/build.ps1` **不会自动安装工具链**：它假定工具链已就位（仓库下 `.tools\jdk`、`.tools\android-sdk`（含 NDK 28.2）、
`.tools\go`、`.tools\gradle`，以及 `%USERPROFILE%\go\bin\gomobile.exe`），只设置 `JAVA_HOME`/`ANDROID_HOME`/`PATH`
后执行 `gomobile bind` + `gradle assembleRelease`。缺少 `.tools/` 时脚本会直接失败；请先按「手动」小节准备好工具链。
注意 AGP 在 Windows 上不接受非 ASCII 项目路径，脚本会自动建 `C:\hcphone` 目录联接并从那里构建。

```powershell
powershell -ExecutionPolicy Bypass -File scripts\build.ps1
```

产物：`android/app/build/outputs/apk/release/app-release.apk`

### 手动

```sh
# Go AAR（需要 Go 1.26+、gomobile/gobind、NDK r28）
cd node && gomobile bind -target=android/arm64 -androidapi 30 -tags with_utls \
  -ldflags "-s -w" -trimpath -o ../android/app/libs/hcnode.aar .

# APK（需要 JDK 17、Android SDK 35）
cd ../android && gradle assembleRelease
```

> `-tags with_utls` 是 VLESS + Reality 的硬性要求（sing-box 编译标签）。

## 项目结构

```
node/       Go 模块 hcnode（gomobile AAR）：隧道 + SSH 反向转发 + 进程内 SSH 服务端 + 出网代理（WireGuard + SOCKS5）
  cmd/hcnoded/  Linux 测试程序：同一份代码 + 本地 shell 执行器，不用手机即可验证整条链路
android/    Android 工程（Kotlin + Compose）
docs/       架构与协议说明
scripts/    构建脚本（Windows）与 APK 体积度量脚本
```

## 安全设计

- **凭据加密与防备份**：endpoint（含 SSH 私钥）、SSH 密码、WireGuard 私钥/Preshared Key 用 Android Keystore 的 AES-256-GCM 加密后才写入 `SharedPreferences`；旧版本留下的明文值在首次读取时自动迁移成密文。`allowBackup=false` 并提供 `dataExtractionRules`/`fullBackupContent`，云备份与设备间迁移都不会带走 `hcphone.xml`。因此卸载/换机后需要重新填写 endpoint、密码并重新生成 WireGuard 密钥；清空 Keystore 或从旧备份恢复出的密文无法解密时会被丢弃而不是崩溃。
- **命令策略**：见上文「命令策略」，默认白名单 + 破坏性命令拦截，「允许任意 shell」默认关闭。
- **无障碍确认**：无障碍后端默认禁用，需用户在 App 内打开「允许无障碍控制」并阅读风险弹窗；关闭开关即刻失效；且只在隧道已连接时执行命令。
- **出网代理**：SOCKS5 无用户名密码（与 `hc-proxy` 协议保持兼容），但只接受 WireGuard 对端 `10.8.255.1` 的连接，其它来源关闭并限速记日志；「运行中」以 WireGuard 握手成功为准。
- **CI 门禁**：`.github/workflows/ci.yml` 在 PR 与 main 推送时跑 `go mod tidy -diff`、`go vet -tags with_utls ./...`、`go build -tags with_utls ./...`、`go test ./...`（不发布任何产物）；`release.yml` 仅在 `v*` tag / 手动触发时打包，并在 tag 构建时校验 tag 与 `versionName` 一致。

## 已知限制

- 仅支持 Android 11+、arm64-v8a
- 手机重启后 Shizuku 需要用户手动重新启动（Android 无线调试限制）；无障碍授权重启后保留，但仍需 App 内开关开启
- 连接期间持有 PARTIAL_WAKE_LOCK，息屏待机大约 1–3%/小时
- 只支持粘贴/导入 endpoint，没有内置 HighClaws 账号登录
- `input text` 在 Shizuku/Root 通道不支持中文，无障碍通道支持
- **发布包仍用 debug 证书签名**（个人侧载构建，口令是 Android SDK 公开的 debug 默认值）：任何拿到 SDK debug key 的人都能签出同签名、可覆盖安装的包。正式分发前需换成专用 release keystore（口令放 GitHub Secrets）并在 CI 里比对证书指纹；当前 workflow 的签名口令已改为从 `HC_KEYSTORE_PASS` / `HC_KEY_ALIAS` / `HC_KEY_PASS` secret 读取（未配置时回落到 debug 默认值保证 CI 可跑）。
- SOCKS5 无用户名密码：虽然已限定只接受 WireGuard 对端 `10.8.255.1`，但隧道内的沙盒仍可借它访问手机所在局域网/回环地址；如不信任沙盒请勿开启出网代理
- 出网代理由前台服务托管；手机重启后不会自动恢复代理，需要重新点「启动代理」
- 应用数据不参与系统备份（`allowBackup=false`），换机需重新配置

## 协议与致谢

- 隧道与反向 SSH 协议来自 [highclaws-com/cli](https://github.com/highclaws-com/cli)（MIT），VLESS/Reality 传输使用 [sing-box](https://github.com/SagerNet/sing-box)（GPL-3.0）
- 出网代理（`hc-proxy`）来自 cli 的 `proxy-helper`，使用 [wireguard-go](https://github.com/WireGuard/wireguard-go)（MIT）与 [go-socks5](https://github.com/armon/go-socks5)（MIT）
- Shizuku 集成使用 [Shizuku-API](https://github.com/RikkaApps/Shizuku-API)（MIT）
- 双龙虾插画取自 [HighClaws 官网](https://highclaws.com/)（landing-1-resized.png 与 landing-2-resized.png），界面配色与字体参考官网，Inter 字体（SIL OFL 1.1）

## 许可证

[GPL-3.0](LICENSE)

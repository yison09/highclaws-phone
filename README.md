# HighClaws Phone

把一台 Android 手机接入 [HighClaws](https://highclaws.com) 沙盒：手机作为 Safe Connect 的「一台电脑」反连沙盒，
沙盒里的 AI 用 `ssh -p <端口> user@localhost` 连进来后，直接拿到手机的 adb 级控制能力
（Root / Shizuku / 无障碍三档，按可用性自动降级）——点击、滑动、输入、截图、读界面、启动 App。

> **English**: An Android app that turns a phone into a HighClaws sandbox device over the `hc` CLI Safe Connect
> tunnel (VLESS + Reality → reverse SSH). The sandbox agent SSHes into the phone and gets adb-level control via
> Shizuku, Root, or an AccessibilityService fallback.

## 功能

- **Safe Connect 设备端**：内置 VLESS + Reality 隧道客户端 + SSH 反向转发，与 `hc safe-expose` 同协议
- **三档控制通道**：Root（`su`）→ Shizuku（ADB 级 uid 2000）→ 无障碍服务，自动/手动选择
- **App 内 SSH 服务端**：沙盒直接 `ssh -p <端口> user@localhost 'screencap -p'`，不需要在手机上跑 Termux
- **无障碍翻译层**：把 `input tap/swipe/text`、`screencap -p`、`uiautomator dump`、`am start`、`pm list packages`、`dumpsys window` 等命令翻译成无障碍 API（支持中文输入）
- **常驻前台服务**：`specialUse` 前台服务 + WakeLock + 开机自启，断线自动重连
- **小巧**：release APK ≈ 6.7 MB（R8 + 资源收缩 + Go `-s -w` + 字体子集，仅 arm64）
- **界面**：Jetpack Compose，HighClaws 官网风格（天蓝渐变 + 橙色强调 + Inter 字体）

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
3. 把 endpoint 和密码粘进 App（支持「从链接导入」），选档位，点「连接」
4. 在沙盒里确认设备在线并拿到端口：
   ```sh
   hc sandbox ls-clients <sandbox-id>
   ```
5. 从沙盒 SSH 进手机：
   ```sh
   sshpass -p '<密码>' ssh -o PubkeyAuthentication=no -p <PORT> highclaws@localhost 'screencap -p > /tmp/s.png'
   ```

## 控制通道

| 通道 | 权限 | 能做什么 | 限制 |
|---|---|---|---|
| Root | uid 0 | 任意 shell | 需已 root |
| Shizuku | uid 2000（ADB shell） | `input`、`uiautomator dump`、`screencap`、`am`、`pm`、`dumpsys` 等 | 重启后需手动重启 Shizuku；`input text` 不支持中文 |
| 无障碍 | App 自身权限 | 手势点击/滑动、设置文本（含中文）、读节点树、截图、启动 Activity | 不能执行 shell；命令由 App 翻译 |

Auto 模式按 Root → Shizuku → 无障碍 顺序选择可用的一档。

## 构建

### GitHub Actions（推荐）

推送 `v*` tag（或手动 `workflow_dispatch`）会触发 `.github/workflows/release.yml`：
安装 JDK 17 / Android SDK / NDK 28.2 / Go 1.26 / gomobile → 构建 Go AAR → `gradle assembleRelease` → 创建 GitHub Release 并上传 APK。

### 本地（Windows）

`scripts/build.ps1` 会自动把工具链装到仓库目录下 `.tools/`（JDK 17、Go 1.26、Gradle 8.14、Android SDK 35、NDK 28.2、gomobile），
然后 `gomobile bind` + `gradle assembleRelease`。注意 AGP 在 Windows 上不接受非 ASCII 项目路径，脚本会自动建
`C:\hcphone` 目录联接并从那里构建。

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

## 已知限制

- 仅支持 Android 11+、arm64-v8a
- 手机重启后 Shizuku 需要用户手动重新启动（Android 无线调试限制）；无障碍授权重启后保留
- 连接期间持有 PARTIAL_WAKE_LOCK，息屏待机大约 1–3%/小时
- 只支持粘贴/导入 endpoint，没有内置 HighClaws 账号登录
- `input text` 在 Shizuku/Root 通道不支持中文，无障碍通道支持

## 协议与致谢

- 隧道与反向 SSH 协议来自 [highclaws-com/cli](https://github.com/highclaws-com/cli)（MIT），VLESS/Reality 传输使用 [sing-box](https://github.com/SagerNet/sing-box)（GPL-3.0）
- Shizuku 集成使用 [Shizuku-API](https://github.com/RikkaApps/Shizuku-API)（MIT）
- 界面配色与字体参考 HighClaws 官网，Inter 字体（SIL OFL 1.1）

## 许可证

[GPL-3.0](LICENSE)

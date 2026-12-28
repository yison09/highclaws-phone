# AGENTS.md — guide for AI agents working in this repo

## What this is

An Android app (Kotlin + Compose) plus a Go module (`node/`, built into an AAR with gomobile) that makes a phone
a HighClaws Safe Connect device: VLESS+Reality tunnel → reverse SSH → in-process SSH server → Root / Shizuku /
Accessibility executors.

## Layout

- `node/` — Go module `hcnode` (gomobile-exported API: `Start`, `Stop`, `Version`, `Executor`, `Callback`, `Config`,
  plus the egress proxy: `ProxyKeygen`, `StartProxy`, `StopProxy`, `ProxyConfig`).
  `node/cmd/hcnoded` is a Linux test harness using the same package with a local shell executor (`proxy-keygen` /
  `proxy-serve` run the egress proxy like `hc-proxy`).
- `android/` — Android app. `NodeController` holds UI state, `HcNodeService` runs the foreground tunnel,
  `Executors.kt` is the only place that touches generated `hcnode.*` classes, `ShizukuShellService` is the Shizuku
  UserService (AIDL `IHcShell`), `PhoneAccessibilityService` implements the accessibility fallback.
- `docs/` — protocol and architecture notes.

## Build & test

```sh
# Go: unit tests (Linux/macOS)
cd node && go test ./...

# Go AAR for Android (needs Go 1.26+, gomobile/gobind, NDK r28)
gomobile bind -target=android/arm64 -androidapi 30 -tags with_utls -ldflags "-s -w" -trimpath \
  -o ../android/app/libs/hcnode.aar .

# Android release APK (needs JDK 17, Android SDK 35)
cd android && gradle assembleRelease
```

On Windows use `scripts/build.ps1` (it expects an existing `.tools/` toolchain — it does not install one — and works
around AGP's non-ASCII path limitation with a `C:\hcphone` junction). CI: `.github/workflows/ci.yml` runs
`go mod tidy -diff`, `go vet -tags with_utls ./...`, `go build -tags with_utls ./...` and `go test ./...` on pull
requests and pushes to main (no artifacts); `.github/workflows/release.yml` builds the APK on `v*` tags / manual
dispatch and checks `versionName` matches the tag.

## Rules

- **`-tags with_utls` is mandatory** when building `node/` — sing-box's Reality/uTLS support is behind that tag and
  the failure only shows at runtime ("uTLS ... is not included in this build").
- gomobile generates Java getters/setters (`getEndpoint()`/`setEndpoint()`), lower-cased method names (`start`,
  `exec`, `onStatus`) and `long` for Go `int` fields. Check with `javap` on the AAR's `classes.jar` before assuming
  names; keep all generated-class access inside `Executors.kt` (`GoBridge`).
- When adding classes referenced from XML/Go/JNI/Shizuku, update `android/app/proguard-rules.pro`; release builds
  use R8. Every object passed to `hcnode.Callback` / `hcnode.Executor` needs a keep rule
  (`ExecutorBridge`, `StatusCallback`, `ProxyStatusCallback`).
- The egress proxy runs inside `HcNodeService` (foreground service + WakeLock); `disconnect`, `onDestroy`,
  `onTaskRemoved` and tunnel failures all stop it. Never call `GoBridge.stop()` / `GoBridge.stopProxy()` on the main
  thread (Go waits up to 20s); use `NodeController.stopTunnelAsync()` / `beginProxyStop()`.
- Remote commands go through `CommandPolicy` in `Dispatcher` before any backend; keep the allowlist and the
  "Allow arbitrary shell" / "Allow accessibility control" toggles in sync with `README.md`, `README.en.md` and
  `docs/architecture.md`.
- `Prefs` encrypts endpoint / SSH password / WireGuard private key and PSK with `SecretCipher` (Android Keystore
  AES-GCM); do not add plaintext credential keys, and keep `allowBackup=false` plus the `res/xml` backup rules.
- Never commit endpoints, private keys, passwords or real device output.
- The accessibility executor translates a subset of `adb shell` commands; keep its command table in
  `docs/architecture.md` in sync when adding commands.
- License is GPL-3.0 (sing-box is linked in). New files must be GPL-3.0 compatible.

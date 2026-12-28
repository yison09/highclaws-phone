# hcnode / gomobile: generated bindings are driven from Go via JNI + reflection
# (proxy classes, Seq runtime, field/method lookups), and Go calls back into
# Executor.exec / Callback.onStatus through the hcnode.Executor / hcnode.Callback
# interfaces, so keep the whole package untouched.
-keep class hcnode.** { *; }
-keep class go.** { *; }
-dontwarn go.**
-dontwarn hcnode.**

# Shizuku: API + provider are resolved by class name from the manifest / other
# processes and use Binder + reflection internally.
-keep class rikka.shizuku.** { *; }
-keep class moe.shizuku.** { *; }
-dontwarn rikka.shizuku.**
-dontwarn moe.shizuku.**

# App entry points / components instantiated by the framework or by Shizuku.
-keep class com.highclaws.phone.MainActivity { *; }
-keep class com.highclaws.phone.HcNodeService { *; }
-keep class com.highclaws.phone.ShizukuShellService { *; }
-keep class com.highclaws.phone.PhoneAccessibilityService { *; }
-keep class com.highclaws.phone.BootReceiver { *; }

# AIDL Binder interfaces (marshalling relies on method names + Stub/Proxy).
-keep class com.highclaws.phone.IHcShell { *; }
-keep class com.highclaws.phone.IHcShell$* { *; }
-keep class com.highclaws.phone.IHcCallback { *; }
-keep class com.highclaws.phone.IHcCallback$* { *; }

# Kotlin objects handed to Go as Executor / Callback; Go invokes exec()/onStatus()
# by name across the gomobile bridge. Keep EVERY object passed to
# hcnode.Executor / hcnode.Callback (tunnel, proxy, and any future one).
-keep class com.highclaws.phone.ExecutorBridge { *; }
-keep class com.highclaws.phone.StatusCallback { *; }
-keep class com.highclaws.phone.ProxyStatusCallback { *; }

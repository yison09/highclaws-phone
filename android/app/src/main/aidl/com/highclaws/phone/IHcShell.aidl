package com.highclaws.phone;

import com.highclaws.phone.IHcCallback;

// Runs inside the Shizuku user-service process (uid 2000, ADB shell level).
// Output is streamed back through IHcCallback in small chunks so large
// payloads (screencap PNGs, uiautomator dumps) stay well under the 1MB binder
// transaction limit. The call is oneway: exec returns immediately and
// completion is signalled by IHcCallback.onExit.
oneway interface IHcShell {
    // cmd: shell command line. timeoutMs: kill the process after this many
    // milliseconds (<= 0 falls back to the service default of 30s).
    void exec(String cmd, long timeoutMs, IHcCallback cb);
}

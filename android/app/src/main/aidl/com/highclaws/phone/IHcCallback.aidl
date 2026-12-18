package com.highclaws.phone;

// Chunked output callback for IHcShell.exec. Runs from the Shizuku user-service
// process back into the app process. oneway so the shell process never blocks
// waiting for the app; payloads are split into small chunks to stay well under
// the binder transaction size limit.
oneway interface IHcCallback {
    // data: raw output chunk (UTF-8 / binary, e.g. PNG bytes)
    // err: true when the chunk came from stderr
    void onData(in byte[] data, boolean err);

    // Process finished (or was killed on timeout) with the given exit code.
    void onExit(int code);
}

package com.arix.terminal;

// 终端 → 主 App 的回调（oneway：发完即走，不因慢客户端阻塞终端后端）。
oneway interface ITerminalCallback {
    // 一段 stdout/stderr 输出（交互会话或一次性 exec 均用它，按 id 区分）。
    void onOutput(String id, in byte[] data);
    // 会话/命令结束，附退出码。
    void onExit(String id, int code);
    // 环境事件（安装/重置进度等）。kind 如 "progress"/"done"/"error"。
    void onEnvEvent(String kind, String message);
}

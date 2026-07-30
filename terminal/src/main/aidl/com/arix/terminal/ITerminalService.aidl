package com.arix.terminal;

import com.arix.terminal.ITerminalCallback;

// 主 App 绑定此服务驱动 Linux 环境。命令在终端 App 进程里经 proot 运行，输出经回调流式回传。
// 注意：交互式终端（人打字那种）不走这里 —— 由终端 App 自己的 TermActivity + Termux TerminalView
// 直接跑 proot（自带 pty JNI）。故本接口只有「一次性命令」与「长驻管道进程」两种。
interface ITerminalService {
    // 环境（原版 bootstrap + proot）是否已就绪。
    boolean isReady();
    // 确保环境已装（异步：解压 bootstrap/应用 SYMLINKS/安置 proot；进度走 cb.onEnvEvent）。
    void ensureInstalled(ITerminalCallback cb);
    // 清掉整个前缀重装（不动用户 HOME）；进度走 cb.onEnvEvent。
    void resetEnv(ITerminalCallback cb);
    // 环境状态 JSON（版本/是否已装等）。
    String bootstrapInfo();
    // 给 AI 看的环境简报（英文，运行时现算：跑的是哪个发行版、包管理器、共享目录、图形化开没开…）。
    // 工具描述是写死的，说不出「这一台此刻是哪个 Linux」，AI 只能猜；这条把事实交给它。
    String aiBrief();
    // 图形化的开关与启停（op = on/off/start/stop/view/status）。返回给模型看的一句话。
    // 这三样东西都在宿主侧（prefs / app_process 子进程 / 宿主托管的 Xvnc），AI 在容器里够不着，
    // 没有这条它只能卡在「装好了 xterm 但 cannot open display」然后去装更多包。
    String gfxControl(String op);

    // —— 一次性命令（linux_exec 工具用）——
    // 在 proot 里跑 command（cwd 为 Linux 路径，可空=HOME），返回 jobId；
    // 输出经 cb.onOutput(jobId, ...)、结束经 cb.onExit(jobId, code)。stdout/stderr 合流（AI 要单一干净流）。
    String exec(String command, String cwd, ITerminalCallback cb);

    // —— 长驻管道进程（MCP stdio server 用）——
    // 起一个不会立刻退出的子进程、stdin 可持续写；返回 jobId（空=失败）。
    // stdout 经 cb.onOutput(jobId, ...)；stderr **不合流**、单独经 cb.onEnvEvent("stderr", ...)
    //（合流会污染 stdout 上按行分隔的 JSON-RPC）；退出经 cb.onExit(jobId, code)。
    String openProcess(String command, String cwd, ITerminalCallback cb);
    // 往 stdin 写。**oneway**：管道写满（对端不读）会阻塞，同步调用会把 binder 线程连同调用方的锁一起拖死。
    oneway void writeStdin(String jobId, in byte[] data);
    // 关闭 stdin（让对端看到 EOF）。
    oneway void closeStdin(String jobId);
    // 杀掉进程并回收。
    oneway void killProcess(String jobId);
}

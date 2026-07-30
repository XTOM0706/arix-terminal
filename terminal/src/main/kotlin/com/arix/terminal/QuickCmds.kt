package com.arix.terminal

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/**
 * 快捷命令（ZeroTermux 的「工具箱」那一类）—— 一排点一下就往终端里塞命令的按钮。
 *
 * 手表上敲 `apt-get update && apt-get upgrade` 是纯粹的折磨，这类东西才是终端在小屏上能用的关键。
 *
 * 存一份 JSON 在 prefs 里（条目就十来条，不值得上数据库）。默认给一套按「当前环境的包管理器族」
 * 生成的常用命令——在 Alpine 里给你 `apt-get update` 是没意义的，所以默认集**跟着环境变**，
 * 用户自己加的那些则原样保留。
 *
 * `run=true` 的命令按下就带回车执行，`false` 只把文本填进去等用户自己回车（危险命令走这条）。
 */
object QuickCmds {

    private const val UI_PREFS = "term_ui"
    private const val KEY = "quick_cmds"

    data class Cmd(val label: String, val command: String, val run: Boolean = true)

    /** 用户自定义列表；没设置过返回 null（表示「用默认集」）。 */
    fun custom(ctx: Context): List<Cmd>? {
        val raw = ctx.getSharedPreferences(UI_PREFS, Context.MODE_PRIVATE).getString(KEY, null) ?: return null
        return try {
            val arr = JSONArray(raw)
            (0 until arr.length()).mapNotNull { i ->
                val o = arr.optJSONObject(i) ?: return@mapNotNull null
                val c = o.optString("c").takeIf { it.isNotBlank() } ?: return@mapNotNull null
                Cmd(o.optString("l").ifBlank { c.take(8) }, c, o.optBoolean("r", true))
            }
        } catch (_: Exception) {
            null
        }
    }

    fun save(ctx: Context, list: List<Cmd>) {
        val arr = JSONArray()
        list.forEach { arr.put(JSONObject().apply { put("l", it.label); put("c", it.command); put("r", it.run) }) }
        ctx.getSharedPreferences(UI_PREFS, Context.MODE_PRIVATE).edit().putString(KEY, arr.toString()).apply()
    }

    /** 恢复默认（删掉自定义记录，回到跟随环境的默认集）。 */
    fun reset(ctx: Context) {
        ctx.getSharedPreferences(UI_PREFS, Context.MODE_PRIVATE).edit().remove(KEY).apply()
    }

    /** 当前该显示哪一批：用户设过就用用户的，没设过按环境给默认集。 */
    fun forEnv(ctx: Context, envId: String): List<Cmd> = custom(ctx) ?: defaults(ctx, envId)

    fun defaults(ctx: Context, envId: String): List<Cmd> {
        if (envId == EnvRegistry.SYSTEM) return listOf(
            Cmd("进程", "ps -A | head -40"),
            Cmd("属性", "getprop | grep -i version"),
            Cmd("存储", "df -h"),
            Cmd("日志", "logcat -d -t 200", run = false),
            Cmd("装了啥", "pm list packages -3"),
            Cmd("当前界面", "dumpsys window | grep -i mCurrentFocus"),
            Cmd("电量", "dumpsys battery | head -20"),
            Cmd("网络", "ip addr"),
        )
        val family = TermBeautify.familyOf(ctx, envId)
        val update = when (family) {
            PkgFamily.TERMUX -> "pkg update"
            PkgFamily.DEBIAN -> "apt-get update"
            PkgFamily.ALPINE -> "apk update"
            PkgFamily.ARCH -> "pacman -Sy"
            PkgFamily.FEDORA -> "dnf check-update"
            PkgFamily.SUSE -> "zypper refresh"
            PkgFamily.VOID -> "xbps-install -S"
            PkgFamily.UNKNOWN -> "echo 未知包管理器"
        }
        val upgrade = when (family) {
            PkgFamily.TERMUX -> "pkg upgrade -y"
            PkgFamily.DEBIAN -> "apt-get upgrade -y"
            PkgFamily.ALPINE -> "apk upgrade"
            PkgFamily.ARCH -> "pacman -Syu --noconfirm"
            PkgFamily.FEDORA -> "dnf -y upgrade"
            PkgFamily.SUSE -> "zypper --non-interactive update"
            PkgFamily.VOID -> "xbps-install -Suy"
            PkgFamily.UNKNOWN -> "echo 未知包管理器"
        }
        val install = when (family) {
            PkgFamily.TERMUX -> "pkg install "
            PkgFamily.DEBIAN -> "apt-get install -y "
            PkgFamily.ALPINE -> "apk add "
            PkgFamily.ARCH -> "pacman -S --needed "
            PkgFamily.FEDORA -> "dnf install -y "
            PkgFamily.SUSE -> "zypper install "
            PkgFamily.VOID -> "xbps-install -y "
            PkgFamily.UNKNOWN -> "echo "
        }
        return listOf(
            Cmd("更新源", update),
            Cmd("升级", upgrade),
            Cmd("装…", install, run = false),      // 留着让用户补包名
            Cmd("补装", "arix-setup"),
            Cmd("空间", "df -h ."),
            Cmd("我是谁", "id; uname -a"),
            Cmd("测网络", "ping -c 3 223.5.5.5"),
            Cmd("共享目录", "cd ~/shared && ls -al"),
        )
    }
}

package com.arix.terminal.gfx

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.IBinder

/**
 * 图形会话的前台服务。
 *
 * X server / Xvnc 都是**我们这个进程 fork 出来的子进程**（[X11Server] 用 app_process、
 * [VncServer] 用 proot），进程一旦被系统回收，子进程跟着没。而图形会话按定义是"长驻并且用户
 * 现在正在别的界面里用它"——终端 Activity 一退到后台就被清掉的话，桌面会莫名其妙消失。
 * 所以只要有一条图形后端在跑，就挂一个前台服务把进程钉住。
 *
 * 这是整个终端里**唯一**的前台服务：其它场景（装包、跑命令）都是用户看得见的短任务，
 * 不值得为它们常驻一条通知。
 *
 * ⚠ Android 12+ 的 phantom process killer 管的是**子进程数量**，前台服务挡不住它 ——
 * 这是 X11/VNC 两条路共同的最高风险项，只能真机看（VNC 的进程树最长，最容易先中枪）。
 */
class GfxService : Service() {

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP_ALL -> {
                X11Server.stop(this)
                VncServer.stop()
                stopForegroundCompat()
                stopSelf()
                return START_NOT_STICKY
            }
        }
        // 没有任何后端在跑就没有存在的必要（refresh 被调用时后端可能刚好停了）
        if (!X11Server.isRunning() && !VncServer.isRunning()) {
            stopForegroundCompat()
            stopSelf()
            return START_NOT_STICKY
        }
        startForeground(NOTIF_ID, buildNotification())
        return START_STICKY
    }

    private fun buildNotification(): Notification {
        ensureChannel(this)
        val running = buildList {
            if (X11Server.isRunning()) add("X server :${X11Server.runningDisplay()}")
            if (VncServer.isRunning()) add("Xvnc :${GraphicsEnv.displayNumber(this@GfxService, GraphicsEnv.Backend.VNC)}")
        }.joinToString(" / ")

        val open = PendingIntent.getActivity(
            this, 0,
            Intent(this, GfxActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            pendingFlags(),
        )
        val stop = PendingIntent.getService(
            this, 1,
            Intent(this, GfxService::class.java).setAction(ACTION_STOP_ALL),
            pendingFlags(),
        )

        val b = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
            Notification.Builder(this, CHANNEL_ID) else @Suppress("DEPRECATION") Notification.Builder(this)

        return b
            .setContentTitle("图形会话运行中")
            .setContentText(running.ifBlank { "准备中" })
            .setSmallIcon(android.R.drawable.ic_menu_view)
            .setContentIntent(open)
            .setOngoing(true)
            .addAction(Notification.Action.Builder(null as android.graphics.drawable.Icon?, "全部停止", stop).build())
            .build()
    }

    private fun pendingFlags(): Int =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M)
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        else PendingIntent.FLAG_UPDATE_CURRENT

    private fun stopForegroundCompat() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) stopForeground(STOP_FOREGROUND_REMOVE)
        else @Suppress("DEPRECATION") stopForeground(true)
    }

    companion object {
        private const val CHANNEL_ID = "arix_terminal_gfx"
        private const val NOTIF_ID = 4711
        const val ACTION_STOP_ALL = "com.arix.terminal.gfx.STOP_ALL"

        private fun ensureChannel(ctx: Context) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
            val nm = ctx.getSystemService(NotificationManager::class.java) ?: return
            if (nm.getNotificationChannel(CHANNEL_ID) != null) return
            // LOW：这条通知是"进程别被杀"的锚，不是给人看的提醒，别响别震别弹横幅
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "图形会话", NotificationManager.IMPORTANCE_LOW).apply {
                    description = "X11 / VNC 运行时的常驻通知"
                    setShowBadge(false)
                },
            )
        }

        /**
         * 起/停由后端状态自己决定 —— 调用方只管在启停后端之后喊一声 refresh，
         * 不用记「现在到底该不该有服务」。
         */
        fun refresh(ctx: Context) {
            val i = Intent(ctx, GfxService::class.java)
            runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
                    (X11Server.isRunning() || VncServer.isRunning())
                ) ctx.startForegroundService(i) else ctx.startService(i)
            }
        }

        fun stopAll(ctx: Context) {
            runCatching { ctx.startService(Intent(ctx, GfxService::class.java).setAction(ACTION_STOP_ALL)) }
        }
    }
}

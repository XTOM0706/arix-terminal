package com.arix.terminal

import android.app.Activity
import android.content.Intent
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Apps
import androidx.compose.material.icons.outlined.Brush
import androidx.compose.material.icons.outlined.Code
import androidx.compose.material.icons.outlined.DesktopWindows
import androidx.compose.material.icons.outlined.Folder
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material.icons.outlined.Layers
import androidx.compose.material3.DrawerValue
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalDrawerSheet
import androidx.compose.material3.ModalNavigationDrawer
import androidx.compose.material3.NavigationDrawerItem
import androidx.compose.material3.NavigationDrawerItemDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.rememberDrawerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch

/**
 * 终端各页共用的左侧抽屉 —— **逐样照主 App 的 NavItem**（MainActivity.NavItem = M3 NavigationDrawerItem：
 * 纯描边图标 + 文字，选中才用 secondaryContainer 底；**没有彩色方块底座**——那是之前自创的、和主 App 两个风格）。
 *
 * 栈保持浅：子页横跳 = 起目标 + finish 当前；回「终端」= finish 当前露出底下的 TermActivity。
 */
/**
 * 导航条目 —— 2026-07-25 按「做什么」重新归类过，顺序即优先级：
 *  - **终端**：干活的地方
 *  - **运行环境**：跑什么、怎么跑（当前环境/运行后端/软件源/发行版+套餐/备份恢复）
 *  - **软件包 / 文件**：环境里的东西
 *  - **个性化**（原「外观」）：长什么样、用起来什么手感（配色/字体/提示符/光标/背景 + Shell/输入法/快捷命令）
 */
enum class TermDest(val label: String, val activity: Class<out Activity>?, val icon: ImageVector) {
    TERMINAL("终端", TermActivity::class.java, Icons.Outlined.Code),
    ENV("运行环境", EnvActivity::class.java, Icons.Outlined.Layers),
    PKG("软件包", PkgActivity::class.java, Icons.Outlined.Apps),
    FILES("文件", FilesActivity::class.java, Icons.Outlined.Folder),
    // 图形界面排在文件之后、个性化之前：它属于「环境里能干什么」，不属于外观
    GFX("图形界面", com.arix.terminal.gfx.GfxActivity::class.java, Icons.Outlined.DesktopWindows),
    SETTINGS("个性化", TermSettingsActivity::class.java, Icons.Outlined.Brush),
    // 关于与更新排最后：用户主动来找的东西，位置固定比位置显眼更重要
    ABOUT("关于与更新", AboutActivity::class.java, Icons.Outlined.Info),
}

@Composable
fun TerminalNavDrawer(
    current: TermDest,
    content: @Composable (openDrawer: () -> Unit) -> Unit,
) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val drawerState = rememberDrawerState(DrawerValue.Closed)
    val scheme = MaterialTheme.colorScheme

    fun navigate(dest: TermDest) {
        if (dest == current) return
        val act = ctx as? Activity ?: return
        when (dest) {
            TermDest.TERMINAL -> act.finish()                       // 露出底下常驻的终端
            else -> { act.startActivity(Intent(act, dest.activity)); act.finish() }
        }
    }

    ModalNavigationDrawer(
        drawerState = drawerState,
        gesturesEnabled = drawerState.isOpen,
        drawerContent = {
            ModalDrawerSheet(
                modifier = Modifier.widthIn(max = (LocalConfiguration.current.screenWidthDp * 0.80f).dp),
                drawerContainerColor = scheme.surface,
                drawerContentColor = scheme.onSurface,
                drawerShape = RoundedCornerShape(topEnd = 20.dp, bottomEnd = 20.dp),
            ) {
                Text(
                    "Arix 终端",
                    color = scheme.primary,
                    fontWeight = FontWeight.Bold,
                    style = MaterialTheme.typography.titleLarge,
                    modifier = Modifier.padding(start = 18.dp, top = 18.dp, bottom = 12.dp),
                )
                TermDest.entries.forEach { d ->
                    val sel = d == current
                    NavigationDrawerItem(
                        icon = { Icon(d.icon, contentDescription = null, tint = if (sel) scheme.onSecondaryContainer else scheme.onSurfaceVariant) },
                        label = { Text(d.label, color = if (sel) scheme.onSecondaryContainer else scheme.onSurface) },
                        selected = sel,
                        onClick = { scope.launch { drawerState.close() }; navigate(d) },
                        colors = NavigationDrawerItemDefaults.colors(
                            selectedContainerColor = scheme.secondaryContainer,
                            unselectedContainerColor = Color.Transparent,
                        ),
                        modifier = Modifier.clip(RoundedCornerShape(14.dp)).padding(horizontal = 12.dp),
                    )
                }
            }
        },
    ) {
        content { scope.launch { drawerState.open() } }
    }
}

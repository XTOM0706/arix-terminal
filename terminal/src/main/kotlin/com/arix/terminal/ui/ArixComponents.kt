package com.arix.terminal.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/**
 * 与主 App（app/.../ui/ArixComponents.kt）观感一致的一组基础件，独立重写。
 *
 * 全模块约定（和主 App 一样）：
 *  - 颜色只用 MaterialTheme.colorScheme 令牌，**不写死十六进制**；
 *  - 圆角只用 MaterialTheme.shapes.*；
 *  - 图标一律 Material vector，**不用 emoji**。
 *
 * 注：曾有 ArixCard / ArixTopBar 两个组件，但各页（Files/Pkg）都直接用 glassSurface
 * 自搭顶栏/卡片、从未调用它们，属死代码，已删除，避免留着误导后人。
 */

/** 触摸目标下限。手表屏上小于这个尺寸基本点不中。 */
val MinTouch: Dp = 44.dp

/** 圆形图标按钮。比 M3 的 IconButton 更紧凑，但仍守住 44dp 触摸下限。 */
@Composable
fun ArixIconButton(
    icon: ImageVector,
    contentDescription: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    active: Boolean = false,
) {
    val scheme = MaterialTheme.colorScheme
    val bg = if (active) scheme.primary else Color.Transparent
    val tint = when {
        !enabled -> scheme.onSurfaceVariant.copy(alpha = 0.38f)
        active -> scheme.onPrimary
        else -> scheme.onSurfaceVariant
    }
    Box(
        modifier
            .size(MinTouch)
            .clip(CircleShape)
            .background(bg, CircleShape)
            .clickable(enabled = enabled, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Icon(icon, contentDescription, Modifier.size(20.dp), tint = tint)
    }
}

/**
 * 列表项左侧的圆角方形图标底座（参考图里每行开头那个色块）。
 * 用容器色垫底而不是让图标裸奔：壁纸花的时候裸图标会糊进背景里看不清。
 */
@Composable
fun IconTile(
    icon: ImageVector,
    tint: Color,
    modifier: Modifier = Modifier,
    size: Dp = 34.dp,
) {
    val shape: Shape = RoundedCornerShape(10.dp)
    Box(
        modifier
            .size(size)
            .clip(shape)
            .background(tint.copy(alpha = 0.16f), shape),
        contentAlignment = Alignment.Center,
    ) {
        Icon(icon, null, Modifier.size(size * 0.55f), tint = tint)
    }
}

/** 底部操作栏里的一个按钮：图标在上、小字在下。 */
@Composable
fun BarAction(
    icon: ImageVector,
    label: String,
    enabled: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val tint = if (enabled) MaterialTheme.colorScheme.onSurface
    else MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.38f)
    Column(
        modifier
            .clip(MaterialTheme.shapes.small)
            .clickable(enabled = enabled, onClick = onClick)
            .heightIn(min = MinTouch)
            .padding(horizontal = 8.dp, vertical = 4.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Icon(icon, label, Modifier.size(20.dp), tint = tint)
        Text(label, style = MaterialTheme.typography.labelSmall, color = tint, maxLines = 1)
    }
}

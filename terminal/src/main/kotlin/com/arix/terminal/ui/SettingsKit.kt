package com.arix.terminal.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp

// ============================================================
// 终端版 SettingsKit —— 与主 App（app/.../ui/SettingsKit.kt）**逐样对齐**、代码独立重写。
//
// 统一外观：分组标题在卡片「外面上方」（小号粗体 + primary 着色），卡片本体是圆角 20dp
// Surface + outlineVariant 发丝描边；有壁纸时用半透 surfaceContainer 透出壁纸（不是玻璃模糊——
// 主 App 就是半透明实现"通透"，模糊反而是过度设计、滚动还露馅）。
// 规矩：只用 MaterialTheme 令牌，不写死颜色；副标题允许折行。
// ============================================================

/**
 * 一组设置：标题在卡外上方，内容在卡里。
 * @param translucent 有壁纸时传 true（半透卡透出壁纸）；无壁纸传 false（不透明 surface，别让纯黑底上再叠半透显脏）。
 */
@Composable
fun SettingsSection(
    title: String,
    icon: ImageVector? = null,
    translucent: Boolean = true,
    content: @Composable ColumnScope.() -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    Row(
        modifier = Modifier.padding(start = 4.dp, top = 2.dp, bottom = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (icon != null) {
            Icon(icon, contentDescription = null, tint = scheme.primary, modifier = Modifier.size(18.dp))
            Spacer(Modifier.width(6.dp))
        }
        Text(title, style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.Bold, color = scheme.primary)
    }
    Surface(
        shape = RoundedCornerShape(20.dp),
        color = if (translucent) scheme.surfaceContainer.copy(alpha = 0.72f) else scheme.surface,
        border = BorderStroke(1.dp, scheme.outlineVariant),
        modifier = Modifier.fillMaxWidth().padding(bottom = 12.dp),
    ) {
        Column(modifier = Modifier.padding(12.dp), content = content)
    }
}

/** 行左侧：图标 + 标题/副标题。各行共用，左边对齐一致。 */
@Composable
private fun RowScopeLeading(icon: ImageVector?, title: String, subtitle: String?, modifier: Modifier = Modifier) {
    val scheme = MaterialTheme.colorScheme
    Row(modifier = modifier, verticalAlignment = Alignment.CenterVertically) {
        if (icon != null) {
            Icon(icon, contentDescription = null, tint = scheme.primary, modifier = Modifier.size(20.dp))
            Spacer(Modifier.width(12.dp))
        }
        Column {
            Text(title, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium, color = scheme.onSurface)
            if (!subtitle.isNullOrBlank()) {
                Text(subtitle, style = MaterialTheme.typography.bodySmall, color = scheme.onSurfaceVariant, maxLines = 2)
            }
        }
    }
}

/** 单选行：左标题/副标题，右侧选中打勾。用于 shell / 配色这种"只能选一个"的列表。 */
@Composable
fun SettingsSelectRow(
    title: String,
    selected: Boolean,
    onClick: () -> Unit,
    subtitle: String? = null,
    icon: ImageVector? = null,
    trailing: (@Composable () -> Unit)? = null,
) {
    val scheme = MaterialTheme.colorScheme
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 4.dp, vertical = 8.dp)
            .heightIn(min = 32.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RowScopeLeading(icon, title, subtitle, Modifier.weight(1f))
        trailing?.let { it(); Spacer(Modifier.width(8.dp)) }
        Spacer(Modifier.width(8.dp))
        if (selected) Icon(Icons.Outlined.Check, contentDescription = "已选", tint = scheme.primary, modifier = Modifier.size(18.dp))
        else Spacer(Modifier.size(18.dp))
    }
}

/** 开关行：左图标 + 标题/副标题，右侧 Switch（不缩放）。 */
@Composable
fun SettingsToggle(
    icon: ImageVector?,
    title: String,
    subtitle: String? = null,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    enabled: Boolean = true,
) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 4.dp, vertical = 6.dp).heightIn(min = 32.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RowScopeLeading(icon, title, subtitle, Modifier.weight(1f))
        Spacer(Modifier.width(8.dp))
        Switch(checked = checked, onCheckedChange = onCheckedChange, enabled = enabled)
    }
}

/** 卡内说明/次要文字。 */
@Composable
fun SettingsHint(text: String, error: Boolean = false) {
    Text(
        text,
        style = MaterialTheme.typography.bodySmall,
        color = if (error) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(horizontal = 4.dp, vertical = 2.dp),
    )
}

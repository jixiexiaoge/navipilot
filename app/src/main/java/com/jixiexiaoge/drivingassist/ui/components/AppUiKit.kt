package com.jixiexiaoge.drivingassist.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.jixiexiaoge.drivingassist.ui.theme.AppColors
import com.jixiexiaoge.drivingassist.ui.theme.AppShapes
import com.jixiexiaoge.drivingassist.ui.theme.AppType
import com.jixiexiaoge.drivingassist.ui.utils.localized

/**
 * 内嵌页共用的一套基础组件（2026-11-29）。
 *
 * ## 解决的问题
 *
 * 之前 `OpsPanel`、`TripCenterPage`、`CalibrationPanel`、`SmartSpeedPage` 各写各的顶栏与 Tab：
 * 有的 `‹ 返回`，有的 `返回投屏`，有的只有个箭头图标；Tab 有的 13sp 胶囊、有的 12sp 文字。
 * 结果是"每开一个面板都像换了个 App"。
 *
 * 这里给出一套最小集合，**只做视觉统一，不含任何业务逻辑**：
 * - [AppPanelHeader]：所有内嵌页的统一页头（左侧返回、中间标题、右侧操作区）
 * - [AppTabRow]：所有分页 Tab 的统一外观
 * - [AppChip]：所有"可点的小胶囊"（筛选、倍速、模式切换）
 * - [AppSectionCard]：区块卡片（标题 + 内容）
 * - [AppEmptyState]：空态占位（比一句"暂无数据"更像正经产品）
 *
 * 现有页面可以逐个替换，不必一次改完 —— 令牌与组件都在，替换是纯机械的。
 */

/**
 * 统一页头。
 *
 * 高度固定 44dp（够 44dp 最小可点区域），左侧返回是**文字**而不是只有图标：
 * 车内盲操时"‹ 返回投屏"这五个字比一个箭头更容易一次点中，也说明了返回到哪里。
 *
 * @param title 页面标题（单行、超长省略）
 * @param subtitle 可选副标题，用于说明"这一页在做什么"
 * @param onBack 返回/关闭。**每个内嵌页都必须有**，不能只依赖长按九宫格
 * @param backLabel 返回按钮文案；默认「‹ 返回投屏」
 * @param trailing 右侧操作区（刷新、保存之类）
 */
@Composable
internal fun AppPanelHeader(
    title: String,
    modifier: Modifier = Modifier,
    subtitle: String? = null,
    onBack: (() -> Unit)? = null,
    backLabel: String? = null,
    trailing: (@Composable RowScope.() -> Unit)? = null,
) {
    Column(modifier.fillMaxWidth().background(AppColors.Bg)) {
        Row(
            Modifier.fillMaxWidth().heightIn(min = 44.dp).padding(horizontal = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (onBack != null) {
                Text(
                    backLabel ?: localized("‹ 返回投屏", "‹ Back to map"),
                    color = AppColors.Accent,
                    fontSize = AppType.TitleSp,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                    modifier = Modifier
                        .clip(AppShapes.Sm)
                        .clickable(role = Role.Button, onClick = onBack)
                        .padding(horizontal = 4.dp, vertical = 6.dp),
                )
            }
            Column(Modifier.weight(1f)) {
                Text(
                    title,
                    color = AppColors.TextPrimary,
                    fontSize = AppType.HeadlineSp,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (!subtitle.isNullOrBlank()) {
                    Text(
                        subtitle,
                        color = AppColors.TextTertiary,
                        fontSize = AppType.MicroSp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            trailing?.invoke(this)
        }
        // 页头与内容之间只留一条 1px 的分隔线，不用大块间距（车机屏幕高度很贵）
        HorizontalDivider(color = AppColors.BorderSoft, thickness = 1.dp)
    }
}

/** 一个 Tab 项：显示文案由调用方决定（已 localized 的字符串） */
internal data class AppTabItem(val label: String)

/**
 * 统一 Tab 行。
 *
 * 选中态用 `AccentFill` 底 + `Accent` 文字 + 加粗；未选中用 `ChipIdle` 底 + 次级文字。
 * 不再用彩色描边区分（描边在深色底上细看是脏的，隔一米根本看不见）。
 *
 * @param scrollable 项多到放不下时横向滚动（`OpsPanel` 有 4 项、手机上刚好临界）
 */
@Composable
internal fun AppTabRow(
    items: List<AppTabItem>,
    selectedIndex: Int,
    onSelect: (Int) -> Unit,
    modifier: Modifier = Modifier,
    scrollable: Boolean = false,
) {
    val scrollModifier = if (scrollable) Modifier.horizontalScroll(rememberScrollState()) else Modifier
    Row(
        modifier.fillMaxWidth().then(scrollModifier).padding(horizontal = 10.dp, vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        items.forEachIndexed { index, item ->
            val selected = index == selectedIndex
            Text(
                item.label,
                color = if (selected) AppColors.Accent else AppColors.TextSecondary,
                fontSize = AppType.BodySp,
                fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal,
                maxLines = 1,
                modifier = Modifier
                    .clip(AppShapes.Pill)
                    .background(if (selected) AppColors.AccentFill else AppColors.ChipIdle)
                    .clickable(role = Role.Tab) { onSelect(index) }
                    .padding(horizontal = 14.dp, vertical = 7.dp),
            )
        }
    }
}

/**
 * 可点小胶囊（筛选 / 倍速 / 单值切换）。
 *
 * @param active 是否处于"当前生效"状态；只影响配色，不影响是否可点
 * @param accent 激活色。默认主题蓝；危险动作传 [AppColors.Red]
 */
@Composable
internal fun AppChip(
    label: String,
    active: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    accent: Color = AppColors.Accent,
    enabled: Boolean = true,
) {
    val fg = when {
        !enabled -> AppColors.TextTertiary.copy(alpha = 0.6f)
        active -> accent
        else -> AppColors.TextSecondary
    }
    Text(
        label,
        color = fg,
        fontSize = AppType.MicroSp,
        fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal,
        maxLines = 1,
        modifier = modifier
            .clip(AppShapes.Sm)
            .background(if (active) accent.copy(alpha = 0.18f) else AppColors.ChipIdle)
            .then(if (enabled) Modifier.clickable(role = Role.Button, onClick = onClick) else Modifier)
            .padding(horizontal = 8.dp, vertical = 4.dp),
    )
}

/**
 * 区块卡片：一个标题 + 内容，用亮度阶梯而不是描边分层。
 *
 * @param title null 时不出标题行（纯容器）
 * @param accent 标题左侧 3dp 竖条的颜色，用来标"这一块属于哪一类"
 */
@Composable
internal fun AppSectionCard(
    modifier: Modifier = Modifier,
    title: String? = null,
    accent: Color = AppColors.Accent,
    content: @Composable ColumnScope.() -> Unit,
) {
    Column(
        modifier.fillMaxWidth()
            .clip(AppShapes.Md)
            .background(AppColors.Surface1)
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        if (title != null) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Box(
                    Modifier.size(width = 3.dp, height = 14.dp)
                        .clip(AppShapes.Pill)
                        .background(accent),
                )
                Text(
                    title,
                    color = AppColors.TextPrimary,
                    fontSize = AppType.TitleSp,
                    fontWeight = FontWeight.SemiBold,
                )
            }
        }
        content()
    }
}

/**
 * 空态。
 *
 * 之前各页面的空态是"一句灰字"，甚至只有 `--`。这里统一成：一个淡淡的图形占位 +
 * 主文案 + 可选的操作提示，至少让人知道"是没数据"还是"连不上"。
 *
 * @param hint 一行补充说明（"车机未连接时先连热点"之类），可空
 */
@Composable
internal fun AppEmptyState(
    title: String,
    modifier: Modifier = Modifier,
    hint: String? = null,
    glyph: String = "—",
) {
    Column(
        modifier.fillMaxWidth().padding(vertical = 28.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Box(
            Modifier.size(44.dp)
                .clip(AppShapes.Pill)
                .background(AppColors.Surface2)
                .border(1.dp, AppColors.Border, AppShapes.Pill),
            contentAlignment = Alignment.Center,
        ) {
            Text(glyph, color = AppColors.TextTertiary, fontSize = 20.sp)
        }
        Text(title, color = AppColors.TextSecondary, fontSize = AppType.BodySp)
        if (!hint.isNullOrBlank()) {
            Text(
                hint,
                color = AppColors.TextTertiary,
                fontSize = AppType.MicroSp,
                modifier = Modifier.padding(horizontal = 24.dp),
            )
        }
    }
}

/**
 * 长按提示角标。
 *
 * 九宫格里 4/6/7/8/9 号格都能长按（切面板 / 恢复投屏 / 回公司），但界面上没有任何暗示 ——
 * 用户不知道就等于没有。这里在格子右上角放一个 6dp 的半透明点，鼠标/手指按住才"看懂"，
 * 平时几乎不占视觉重量。
 *
 * 放在右上角而不是加一行文字：格子只有 76dp 高，再加一行会把主标题挤成 11sp。
 */
@Composable
internal fun LongPressHint(modifier: Modifier = Modifier, color: Color = AppColors.TextTertiary) {
    Box(
        modifier.size(width = 14.dp, height = 14.dp),
        contentAlignment = Alignment.Center,
    ) {
        Box(
            Modifier.size(width = 4.dp, height = 4.dp)
                .clip(AppShapes.Pill)
                .background(color.copy(alpha = 0.55f)),
        )
    }
}

/** 一条 1dp 竖分隔线（变道格中线、表格列分隔用）。高度由调用方的 fillMaxHeight 决定 */
@Composable
internal fun VerticalHairline(modifier: Modifier = Modifier, color: Color = AppColors.Border) {
    Box(modifier.width(1.dp).fillMaxHeight().background(color))
}

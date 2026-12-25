package dev.pocketvm.ui

import dev.pocketvm.ui.icons.PocketVmIcons

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Info
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.material3.ExperimentalMaterial3Api
import dev.pocketvm.ui.theme.Danger
import dev.pocketvm.ui.theme.ShapeChip
import dev.pocketvm.ui.theme.ShapeHero
import dev.pocketvm.ui.theme.PocketTokens
import dev.pocketvm.ui.theme.HeroGlow
import dev.pocketvm.ui.theme.HeroGlowSecondary
import dev.pocketvm.ui.theme.HeroStatLabel
import dev.pocketvm.ui.theme.HeroStatValue
import dev.pocketvm.ui.theme.HeroSubtitle
import dev.pocketvm.ui.theme.HeroSurfaceEnd
import dev.pocketvm.ui.theme.HeroSurfaceStart
import dev.pocketvm.ui.theme.HeroTitleStart
import dev.pocketvm.ui.theme.StatusBusyDark
import dev.pocketvm.ui.theme.StatusBusyLight
import dev.pocketvm.ui.theme.StatusErrorLight
import dev.pocketvm.ui.theme.StatusIdleDark
import dev.pocketvm.ui.theme.StatusIdleLight
import dev.pocketvm.ui.theme.StatusOkLight
import dev.pocketvm.ui.theme.Success

enum class Tone { Idle, Busy, Ok, Error }

/**
 * A surface card used for every grouped block. Now uses a slightly raised
 * container tone and a larger radius so stacked cards read as layered rather
 * than a flat list of identical boxes.
 */
@Composable
fun SectionCard(
    title: String,
    modifier: Modifier = Modifier,
    subtitle: String? = null,
    icon: ImageVector? = null,
    headerEnd: @Composable RowScope.() -> Unit = {},
    content: @Composable ColumnScope.() -> Unit,
) {
    Column(
        modifier = modifier
            .fillMaxWidth()
            .background(MaterialTheme.colorScheme.surfaceContainerHigh, PocketTokens.Radius.shapeLg)
            .border(
                width = PocketTokens.Stroke.hairline,
                color = MaterialTheme.colorScheme.outline.copy(alpha = 0.45f),
                shape = PocketTokens.Radius.shapeLg,
            )
            .padding(PocketTokens.Spacing.cardPadding),
        verticalArrangement = Arrangement.spacedBy(PocketTokens.Spacing.md),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(PocketTokens.Spacing.md),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (icon != null) {
                Box(
                    modifier = Modifier
                        .size(PocketTokens.Icon.tile)
                        .background(
                            MaterialTheme.colorScheme.surfaceContainerHighest,
                            PocketTokens.Radius.shapeSm,
                        ),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        icon,
                        contentDescription = null,
                        modifier = Modifier.size(PocketTokens.Icon.sm),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            Column(
                verticalArrangement = Arrangement.spacedBy(PocketTokens.Spacing.xxs),
                modifier = Modifier.weight(1f),
            ) {
                Text(
                    title,
                    style = MaterialTheme.typography.titleMedium,
                    maxLines = 1,
                    overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                )
                subtitle?.let {
                    Text(
                        it,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                    )
                }
            }
            headerEnd()
        }
        content()
    }
}

@Composable
fun CollapsibleSection(
    title: String,
    subtitle: String? = null,
    expanded: Boolean,
    onToggle: () -> Unit,
    modifier: Modifier = Modifier,
    content: @Composable ColumnScope.() -> Unit,
) {
    SectionCard(
        title = title,
        subtitle = subtitle,
        modifier = modifier,
        headerEnd = {
            IconButton(onClick = onToggle, modifier = Modifier.size(PocketTokens.Size.iconButton)) {
                Icon(
                    if (expanded) PocketVmIcons.ExpandLess else PocketVmIcons.ExpandMore,
                    contentDescription = if (expanded) "收起" else "展开",
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        },
    ) {
        AnimatedVisibility(
            visible = expanded,
            enter = fadeIn(
                tween(PocketTokens.Motion.expandMs, easing = PocketTokens.Motion.emphasized),
            ) + expandVertically(
                tween(PocketTokens.Motion.expandMs, easing = PocketTokens.Motion.emphasized),
            ),
            exit = fadeOut(
                tween(PocketTokens.Motion.pageExitMs, easing = PocketTokens.Motion.standard),
            ) + shrinkVertically(
                tween(PocketTokens.Motion.pageExitMs, easing = PocketTokens.Motion.standard),
            ),
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(PocketTokens.Spacing.md)) {
                content()
            }
        }
    }
}

@Composable
fun StatusChip(
    text: String,
    tone: Tone,
    modifier: Modifier = Modifier,
    onDarkSurface: Boolean = false,
) {
    // Hero 那张深色玻璃在浅色主题下也存在，所以不能只看系统明暗。
    val dark = onDarkSurface || isSystemInDarkTheme()
    // 浅色主题下用加深的语义色，16% 透明底上的 11sp 文本也能过 AA（≥4.5:1）。
    val color = when (tone) {
        Tone.Idle -> if (dark) StatusIdleDark else StatusIdleLight
        Tone.Busy -> if (dark) StatusBusyDark else StatusBusyLight
        Tone.Ok -> if (dark) Success else StatusOkLight
        Tone.Error -> if (dark) Danger else StatusErrorLight
    }
    val animated by animateColorAsState(color, animationSpec = tween(PocketTokens.Motion.stateMs), label = "statusTone")
    // 启动中/停止中时让圆点呼吸；其余状态不创建无限动画，避免常驻重绘。
    val dotAlpha = if (tone == Tone.Busy) {
        val transition = rememberInfiniteTransition(label = "statusPulse")
        val pulse by transition.animateFloat(
            initialValue = 0.35f,
            targetValue = 1f,
            animationSpec = infiniteRepeatable(tween(PocketTokens.Motion.pulseMs), RepeatMode.Reverse),
            label = "statusPulseValue",
        )
        pulse
    } else {
        1f
    }
    Row(
        modifier = modifier
            .background(animated.copy(alpha = 0.16f), ShapeChip)
            .padding(horizontal = PocketTokens.Spacing.md, vertical = PocketTokens.Spacing.xs),
        horizontalArrangement = Arrangement.spacedBy(PocketTokens.Spacing.sm),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            modifier = Modifier
                .size(PocketTokens.Size.dot)
                .background(animated.copy(alpha = dotAlpha), CircleShape),
        )
        Text(
            text,
            style = MaterialTheme.typography.labelSmall,
            color = animated,
            maxLines = 1,
            overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
        )
    }
}

@Composable
fun KeyValueRow(key: String, value: String, valueColor: Color = MaterialTheme.colorScheme.onSurface) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(PocketTokens.Spacing.md),
    ) {
        Text(
            key,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.weight(0.35f),
            maxLines = 1,
            overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
        )
        Text(
            value,
            style = MaterialTheme.typography.bodySmall,
            color = valueColor,
            modifier = Modifier.weight(0.65f),
            maxLines = 1,
            overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
        )
    }
}

// ---- layered / hierarchy primitives added in the redesign ----

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PocketTopBar(
    title: String,
    subtitle: String? = null,
    showBack: Boolean = false,
    onBack: (() -> Unit)? = null,
    actions: @Composable RowScope.() -> Unit = {},
) {
    TopAppBar(
        colors = TopAppBarDefaults.topAppBarColors(
            containerColor = Color.Transparent,
            titleContentColor = MaterialTheme.colorScheme.onBackground,
        ),
        title = {
            Column(verticalArrangement = Arrangement.Center) {
                Text(
                    title,
                    style = MaterialTheme.typography.titleLarge,
                    maxLines = 1,
                    overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                )
                if (subtitle != null) {
                    Text(
                        subtitle,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                    )
                }
            }
        },
        navigationIcon = {
            if (showBack && onBack != null) {
                IconButton(onClick = onBack) {
                    Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "返回")
                }
            }
        },
        actions = actions,
    )
}

/**
 * 底部导航的三个顶层目的地（P1：按路由，不再按旧的 sealed interface Screen）。
 * PocketVmRoot 按当前路由（hasRoute）算出 current，点选后映射回路由跳转。
 */
enum class TopLevelDestination {
    HOME,
    ENVIRONMENT,
    ABOUT,
}

private data class NavDestination(val destination: TopLevelDestination, val label: String, val icon: ImageVector)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PocketNavBar(current: TopLevelDestination, onSelect: (TopLevelDestination) -> Unit) {
    val items = listOf(
        NavDestination(TopLevelDestination.HOME, "虚拟机", PocketVmIcons.Computer),
        NavDestination(TopLevelDestination.ENVIRONMENT, "环境", PocketVmIcons.Memory),
        NavDestination(TopLevelDestination.ABOUT, "关于", Icons.Filled.Info),
    )
    Row(
        modifier = Modifier.fillMaxWidth().padding(horizontal = PocketTokens.Spacing.lg, vertical = PocketTokens.Spacing.md),
    ) {
        Surface(
            shape = PocketTokens.Radius.shapeXl,
            color = MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.96f),
            shadowElevation = PocketTokens.Elevation.floating,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(PocketTokens.Spacing.sm),
                horizontalArrangement = Arrangement.SpaceEvenly,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                items.forEach { dest ->
                    val selected = current == dest.destination
                    val indicator by animateColorAsState(
                        if (selected) MaterialTheme.colorScheme.primary.copy(alpha = 0.16f)
                        else Color.Transparent,
                        animationSpec = tween(PocketTokens.Motion.stateMs),
                        label = "navIndicator",
                    )
                    val content by animateColorAsState(
                        if (selected) MaterialTheme.colorScheme.primary
                        else MaterialTheme.colorScheme.onSurfaceVariant,
                        animationSpec = tween(PocketTokens.Motion.stateMs),
                        label = "navContent",
                    )
                    Row(
                        modifier = Modifier
                            .clip(PocketTokens.Radius.shapeXl)
                            .background(indicator)
                            .clickable { if (!selected) onSelect(dest.destination) }
                            .padding(horizontal = PocketTokens.Spacing.lg, vertical = PocketTokens.Spacing.md),
                        horizontalArrangement = Arrangement.spacedBy(PocketTokens.Spacing.sm),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(dest.icon, contentDescription = dest.label, tint = content, modifier = Modifier.size(PocketTokens.Icon.sm))
                        if (selected) {
                            Text(dest.label, color = content, style = MaterialTheme.typography.labelLarge)
                        }
                    }
                }
            }
        }
    }
}

/**
 * 品牌头图：深色灰面 + 灰色光晕 + 渐变字。比纯色渐变更有层次，
 * 也顺手把「运行中」等实时信息收进头图，首页不再是一排孤立的小卡片。
 */
@Composable
fun HeroHeader(
    title: String,
    subtitle: String,
    modifier: Modifier = Modifier,
    trailing: @Composable (() -> Unit)? = null,
    content: (@Composable ColumnScope.() -> Unit)? = null,
) {
    Box(
        modifier = modifier
            .fillMaxWidth()
            .clip(ShapeHero)
            .background(Brush.linearGradient(listOf(HeroSurfaceStart, HeroSurfaceEnd)))
            .drawWithCache {
                val glowCenter = Offset(size.width * 0.92f, size.height * 0.02f)
                val glowRadius = size.width * 0.85f
                val glowBrush = Brush.radialGradient(
                    listOf(HeroGlow.copy(alpha = 0.22f), Color.Transparent),
                    center = glowCenter,
                    radius = glowRadius,
                )
                val greyCenter = Offset(size.width * 0.02f, size.height * 1.02f)
                val greyRadius = size.width * 0.7f
                val greyBrush = Brush.radialGradient(
                    listOf(HeroGlowSecondary.copy(alpha = 0.14f), Color.Transparent),
                    center = greyCenter,
                    radius = greyRadius,
                )
                onDrawBehind {
                    drawCircle(brush = glowBrush, radius = glowRadius, center = glowCenter)
                    drawCircle(brush = greyBrush, radius = greyRadius, center = greyCenter)
                }
            }
            .border(PocketTokens.Stroke.hairline, HeroGlow.copy(alpha = 0.24f), ShapeHero)
            .padding(PocketTokens.Spacing.lg),
    ) {
        Text(
            ">_",
            modifier = Modifier.align(Alignment.CenterEnd).padding(end = PocketTokens.Spacing.xs),
            style = TextStyle(
                fontFamily = FontFamily.Monospace,
                fontWeight = FontWeight.Bold,
                fontSize = PocketTokens.Text.heroWatermark,
            ),
            color = Color.White.copy(alpha = 0.05f),
        )
        Column(verticalArrangement = Arrangement.spacedBy(PocketTokens.Spacing.sm)) {
            Text(
                title,
                style = MaterialTheme.typography.displaySmall.copy(
                    brush = Brush.linearGradient(listOf(HeroTitleStart, HeroGlow)),
                    letterSpacing = PocketTokens.Text.heroTracking,
                ),
                maxLines = 1,
                overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
            )
            Text(
                subtitle,
                style = MaterialTheme.typography.bodyMedium,
                color = HeroSubtitle,
                maxLines = 1,
                overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
            )
            content?.invoke(this)
        }
        if (trailing != null) {
            Box(Modifier.align(Alignment.TopEnd)) { trailing() }
        }
    }
}

/** 头图里的迷你统计块，半透明白底让它在深色玻璃上自然分层。 */
@Composable
fun HeroStat(label: String, value: String, modifier: Modifier = Modifier) {
    Column(
        modifier = modifier
            .clip(PocketTokens.Radius.shapeMd)
            .background(Color.White.copy(alpha = 0.07f))
            .border(PocketTokens.Stroke.hairline, Color.White.copy(alpha = 0.08f), PocketTokens.Radius.shapeMd)
            .padding(horizontal = PocketTokens.Spacing.md, vertical = PocketTokens.Spacing.sm),
    ) {
        Text(
            value,
            style = MaterialTheme.typography.titleMedium.copy(fontFeatureSettings = "tnum"),
            color = HeroStatValue,
            maxLines = 1,
            overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
        )
        Text(
            label,
            style = MaterialTheme.typography.labelSmall,
            color = HeroStatLabel,
            maxLines = 1,
            overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
        )
    }
}

/** 迷你折线：性能页和 VM 卡片共用。 */
@Composable
fun Sparkline(
    history: List<Float>,
    modifier: Modifier = Modifier,
    color: Color = MaterialTheme.colorScheme.primary,
    fill: Boolean = true,
    showEndDot: Boolean = true,
) {
    Canvas(modifier = modifier) {
        if (history.size < 2) return@Canvas
        val max = (history.max() ?: 100f).coerceAtLeast(100f)
        val stepX = size.width / (history.size - 1).toFloat()
        fun y(value: Float) = size.height - (value / max * size.height).coerceIn(0f, size.height)
        val line = Path().apply {
            history.forEachIndexed { index, value ->
                val x = index * stepX
                if (index == 0) moveTo(x, y(value)) else lineTo(x, y(value))
            }
        }
        if (fill) {
            val area = Path().apply {
                moveTo(0f, size.height)
                history.forEachIndexed { index, value -> lineTo(index * stepX, y(value)) }
                lineTo(size.width, size.height)
                close()
            }
            drawPath(
                path = area,
                brush = Brush.verticalGradient(
                    listOf(color.copy(alpha = 0.30f), color.copy(alpha = 0.02f)),
                ),
            )
        }
        drawPath(line, color = color, style = Stroke(width = PocketTokens.Stroke.chartLine.toPx(), cap = StrokeCap.Round))
        if (showEndDot) {
            drawCircle(color, radius = PocketTokens.Size.chartDot.toPx(), center = Offset(size.width, y(history.last())))
        }
    }
}

@Composable
fun StatPill(label: String, value: String, modifier: Modifier = Modifier) {
    Column(
        modifier = modifier
            .background(MaterialTheme.colorScheme.surfaceContainerHigh, ShapeChip)
            .padding(horizontal = PocketTokens.Spacing.lg, vertical = PocketTokens.Spacing.sm),
        verticalArrangement = Arrangement.spacedBy(PocketTokens.Spacing.xxs),
    ) {
        Text(
            value,
            style = MaterialTheme.typography.titleLarge.copy(fontFeatureSettings = "tnum"),
            color = MaterialTheme.colorScheme.onSurface,
            maxLines = 1,
            overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
        )
        Text(
            label,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
        )
    }
}

@Composable
fun SpecChip(text: String, modifier: Modifier = Modifier) {
    Surface(
        modifier = modifier,
        shape = ShapeChip,
        color = MaterialTheme.colorScheme.surface,
    ) {
        Text(
            text,
            modifier = Modifier.padding(horizontal = PocketTokens.Spacing.md, vertical = PocketTokens.Spacing.xs),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
        )
    }
}

/**
 * Generic horizontal meter, 0..1. The performance dashboard reuses this for
 * vCPU and memory; [UsageBar] predates it and keeps its own copy.
 */
@Composable
fun MeterBar(
    fraction: Float,
    modifier: Modifier = Modifier,
    color: Color = MaterialTheme.colorScheme.primary,
) {
    val animated by animateFloatAsState(
        targetValue = fraction.coerceIn(0f, 1f),
        animationSpec = tween(PocketTokens.Motion.progressMs),
        label = "meterBar",
    )
    LinearProgressIndicator(
        progress = { animated },
        modifier = modifier.fillMaxWidth().height(PocketTokens.Size.progressTrack),
        color = color,
        trackColor = MaterialTheme.colorScheme.surface,
        strokeCap = StrokeCap.Round,
    )
}

@Composable
fun UsageBar(usedBytes: Long, totalGb: Int, modifier: Modifier = Modifier) {
    val totalBytes = totalGb.toLong() * 1024 * 1024 * 1024L
    val fraction = if (totalBytes > 0) (usedBytes.toFloat() / totalBytes).coerceIn(0f, 1f) else 0f
    val animated by animateFloatAsState(
        targetValue = fraction,
        animationSpec = tween(PocketTokens.Motion.progressMs),
        label = "usageBar",
    )
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(PocketTokens.Spacing.xs)) {
        LinearProgressIndicator(
            progress = { animated },
            modifier = Modifier.fillMaxWidth().height(PocketTokens.Size.progressTrack),
            color = if (fraction > 0.9f) Danger else MaterialTheme.colorScheme.primary,
            trackColor = MaterialTheme.colorScheme.surface,
            strokeCap = StrokeCap.Round,
        )
        Text(
            "虚拟盘已用 ${usedBytes / (1024 * 1024)} MB / $totalGb GB",
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
        )
    }
}

@Composable
fun EmptyState(
    icon: ImageVector,
    title: String,
    subtitle: String,
    actionLabel: String? = null,
    onAction: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier.fillMaxWidth().padding(PocketTokens.Spacing.xxl),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(PocketTokens.Spacing.md),
    ) {
        Box(contentAlignment = Alignment.Center) {
            Box(
                modifier = Modifier
                    .size(PocketTokens.Size.emptyRingOuter)
                    .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.05f), CircleShape),
            )
            Box(
                modifier = Modifier
                    .size(PocketTokens.Size.emptyRingMid)
                    .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.08f), CircleShape),
            )
            Box(
                modifier = Modifier
                    .size(PocketTokens.Size.emptyRingInner)
                    .background(MaterialTheme.colorScheme.surfaceContainerHigh, ShapeHero),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    icon,
                    contentDescription = null,
                    modifier = Modifier.size(PocketTokens.Icon.lg),
                    tint = MaterialTheme.colorScheme.primary,
                )
            }
        }
        Text(title, style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onSurface)
        Text(
            subtitle,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
        )
        if (actionLabel != null && onAction != null) {
            Button(onClick = onAction) { Text(actionLabel) }
        }
    }
}

@Composable
fun ReadinessBanner(
    env: EnvSnapshot?,
    expanded: Boolean,
    onToggle: () -> Unit,
    onProbe: () -> Unit,
) {
    val ready = env?.ready == true
    SectionCard(
        title = "执行环境",
        subtitle = if (ready) "已就绪，可以启动虚拟机" else "尚未就绪，先看看下面的说明",
        headerEnd = {
            IconButton(onClick = onToggle, modifier = Modifier.size(PocketTokens.Size.iconButton)) {
                Icon(
                    if (expanded) PocketVmIcons.ExpandLess else PocketVmIcons.ExpandMore,
                    contentDescription = if (expanded) "收起" else "展开",
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        },
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            StatusChip(text = if (ready) "已就绪" else "未就绪", tone = if (ready) Tone.Ok else Tone.Error)
            TextButton(onClick = onProbe) { Text("重新检测") }
        }
        if (expanded) {
            env?.let { e ->
                KeyValueRow("版本", e.version ?: "未知")
                KeyValueRow("来源", e.origin ?: "—")
                KeyValueRow("qemu-img", e.imageTool ?: "未打包（回退 Kotlin 写盘）")
                KeyValueRow("数据目录 -L", e.dataDir ?: "使用内置路径")
                e.soc?.let { KeyValueRow("SoC", it) }
                e.pageSizeKb?.takeIf { it > 0 }?.let { KeyValueRow("页大小", "$it KB") }
                KeyValueRow(
                    "静态执行自检",
                    when (e.staticExec) {
                        true -> "通过"
                        false -> "失败：本机无法运行静态二进制"
                        null -> "未执行（未打包或与页大小不兼容）"
                    },
                )
                KeyValueRow("路径", e.binaryPath ?: e.detail ?: "—")
                if (e.staticExec == false || !ready) {
                    Text(
                        "把 qemu-system-aarch64 重命名为 libqemu-system-aarch64.so，放入 " +
                            "app/src/main/jniLibs/arm64-v8a/ 后重新构建。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            } ?: Text(
                "尚未检测，点击「重新检测」。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

package me.rerere.rikkahub.ui.components.cards

import android.widget.Toast
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import me.rerere.ai.ui.RikkaCard
import me.rerere.ai.ui.RikkaCardAction
import me.rerere.ai.ui.RikkaCardFooter
import me.rerere.ai.ui.RikkaCardHero
import me.rerere.ai.ui.RikkaCardListItem
import me.rerere.ai.ui.RikkaCardMetric
import me.rerere.ai.ui.RikkaCardProtocol
import me.rerere.ai.ui.RikkaCardTemplate
import me.rerere.ai.ui.RikkaCardTheme
import me.rerere.ai.ui.toPlainTextSummary
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Alert01
import me.rerere.hugeicons.stroke.Calendar03
import me.rerere.hugeicons.stroke.CheckList
import me.rerere.hugeicons.stroke.Clock01
import me.rerere.hugeicons.stroke.Cloud
import me.rerere.hugeicons.stroke.CloudServer
import me.rerere.hugeicons.stroke.Copy01
import me.rerere.hugeicons.stroke.DashboardSpeed02
import me.rerere.hugeicons.stroke.Link01
import me.rerere.hugeicons.stroke.Moon02
import me.rerere.hugeicons.stroke.Notification01
import me.rerere.hugeicons.stroke.Settings03
import me.rerere.hugeicons.stroke.SmartPhone01
import me.rerere.hugeicons.stroke.Sun01
import me.rerere.rikkahub.R
import me.rerere.rikkahub.Screen
import me.rerere.rikkahub.ui.context.Navigator
import me.rerere.rikkahub.ui.theme.LocalDarkMode
import kotlin.uuid.Uuid

/**
 * #25 原生结构化卡片渲染器：3 个受控模板 × 5 套宿主主题。
 *
 * 不执行卡片内任何代码，也不使用 WebView；颜色、字体、圆角、间距与无障碍语义全由宿主控制。
 */
/** 处理卡片 open 动作的宿主白名单路由；非白名单目标直接忽略。 */
fun openRikkaCardTarget(
    navController: Navigator,
    assistantId: Uuid?,
    target: String,
) {
    if (target !in RikkaCardProtocol.openTargets) return
    when (target) {
        "home" -> navController.navigate(Screen.Home)
        "history" -> navController.navigate(Screen.History)
        "settings" -> navController.navigate(Screen.Setting)
        "web-server" -> navController.navigate(Screen.SettingWeb)
        "stats" -> navController.navigate(Screen.Stats)
        "assistant-tools" -> assistantId?.let { id ->
            navController.navigate(Screen.AssistantLocalTool(id.toString()))
        }
    }
}

@Composable
fun RikkaCardView(
    card: RikkaCard,
    modifier: Modifier = Modifier,
    actionsEnabled: Boolean = true,
    onOpenTarget: ((String) -> Unit)? = null,
) {
    val dark = LocalDarkMode.current
    val scheme = MaterialTheme.colorScheme
    val palette = remember(card.theme, dark, scheme) { rikkaCardPalette(card.theme, dark, scheme) }
    val background = remember(palette) { Brush.linearGradient(palette.colors) }
    val contentSummary = remember(card) { card.copy(footer = null).toPlainTextSummary() }
    val clipboard = LocalClipboardManager.current
    val context = LocalContext.current

    Box(
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(24.dp))
            .background(background),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 16.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            // 卡片主体合并成一个无障碍节点，朗读 summary 一次；操作按钮保持在节点之外，仍可逐个聚焦。
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .semantics(mergeDescendants = true) {
                        contentDescription = contentSummary
                    },
                verticalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                CardHeader(card = card, palette = palette)

                when (card.template) {
                    RikkaCardTemplate.HeroMetric -> {
                        card.hero?.let { HeroSection(it, card, palette) }
                        MetricsGrid(card.metrics, palette)
                        BodyText(card.body, palette)
                        CardList(card.listItems, palette)
                    }

                    RikkaCardTemplate.Digest -> {
                        card.hero?.let { HeroCompact(it, card, palette) }
                        BodyText(card.body, palette, emphasized = true)
                        MetricsGrid(card.metrics, palette, compact = true)
                        CardList(card.listItems, palette)
                    }

                    RikkaCardTemplate.Alert -> {
                        card.hero?.let { HeroCompact(it, card, palette, alert = true) }
                        BodyText(card.body, palette, emphasized = true, alert = true)
                        MetricsGrid(card.metrics, palette, compact = true)
                        CardList(card.listItems, palette)
                    }
                }
            }

            if (card.actions.isNotEmpty()) {
                ActionRow(
                    actions = card.actions,
                    palette = palette,
                    enabled = actionsEnabled,
                    onCopy = { text ->
                        clipboard.setText(AnnotatedString(text))
                        Toast.makeText(context, R.string.rikka_card_copied, Toast.LENGTH_SHORT).show()
                    },
                    onOpen = { target ->
                        if (target in RikkaCardProtocol.openTargets) onOpenTarget?.invoke(target)
                    },
                )
            }

            card.footer?.let { Footer(it, palette) }
        }
    }
}

@Composable
private fun CardHeader(
    card: RikkaCard,
    palette: RikkaCardPalette,
) {
    val icon = rikkaCardIcon(card.header.icon)
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        if (icon != null) {
            Box(
                modifier = Modifier
                    .size(42.dp)
                    .clip(CircleShape)
                    .background(palette.overlay),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = icon,
                    contentDescription = null,
                    tint = palette.onContainer,
                    modifier = Modifier.size(22.dp),
                )
            }
        }
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Text(
                text = card.header.title,
                style = MaterialTheme.typography.titleLarge.copy(
                    fontWeight = FontWeight.SemiBold,
                    letterSpacing = 0.sp,
                ),
                color = palette.onContainer,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            card.header.subtitle?.takeIf { it.isNotBlank() }?.let { subtitle ->
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = palette.onContainer.copy(alpha = 0.78f),
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

@Composable
private fun HeroSection(
    hero: RikkaCardHero,
    card: RikkaCard,
    palette: RikkaCardPalette,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(20.dp))
            .background(palette.overlay)
            .padding(horizontal = 16.dp, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            hero.label?.takeIf { it.isNotBlank() }?.let { label ->
                Text(
                    text = label,
                    style = MaterialTheme.typography.labelMedium,
                    color = palette.onContainer.copy(alpha = 0.78f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Row(verticalAlignment = Alignment.Bottom) {
                Text(
                    text = hero.value,
                    style = MaterialTheme.typography.displaySmall.copy(
                        fontWeight = FontWeight.Bold,
                        letterSpacing = (-0.5).sp,
                    ),
                    color = palette.onContainer,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
                hero.unit?.takeIf { it.isNotBlank() }?.let { unit ->
                    Spacer(Modifier.width(4.dp))
                    Text(
                        text = unit,
                        style = MaterialTheme.typography.titleMedium,
                        color = palette.onContainer.copy(alpha = 0.86f),
                        modifier = Modifier.padding(bottom = 5.dp),
                        maxLines = 1,
                    )
                }
            }
            hero.badge?.takeIf { it.isNotBlank() }?.let { badge ->
                Surface(
                    shape = RoundedCornerShape(999.dp),
                    color = palette.onContainer.copy(alpha = 0.16f),
                    contentColor = palette.onContainer,
                ) {
                    Text(
                        text = badge,
                        style = MaterialTheme.typography.labelMedium,
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
        Box(
            modifier = Modifier
                .size(72.dp)
                .clip(CircleShape)
                .background(palette.onContainer.copy(alpha = 0.12f)),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = rikkaCardIcon(card.header.icon) ?: HugeIcons.Notification01,
                contentDescription = null,
                tint = palette.onContainer,
                modifier = Modifier.size(38.dp),
            )
        }
    }
}

@Composable
private fun HeroCompact(
    hero: RikkaCardHero,
    card: RikkaCard,
    palette: RikkaCardPalette,
    alert: Boolean = false,
) {
    val fontScale = LocalDensity.current.fontScale
    BoxWithConstraints(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(if (alert) palette.accentOverlay else palette.overlay)
            .padding(horizontal = 14.dp, vertical = 12.dp),
    ) {
        val stackBadge = maxWidth < 280.dp || fontScale > 1.2f
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Icon(
                imageVector = if (alert) HugeIcons.Alert01 else rikkaCardIcon(card.header.icon) ?: HugeIcons.Notification01,
                contentDescription = null,
                tint = palette.onContainer,
                modifier = Modifier.size(22.dp),
            )
            Column(modifier = Modifier.weight(1f)) {
                hero.label?.takeIf { it.isNotBlank() }?.let { label ->
                    Text(
                        text = label,
                        style = MaterialTheme.typography.labelSmall,
                        color = palette.onContainer.copy(alpha = 0.76f),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Row(verticalAlignment = Alignment.Bottom) {
                    Text(
                        text = hero.value,
                        style = MaterialTheme.typography.headlineSmall.copy(fontWeight = FontWeight.Bold),
                        color = palette.onContainer,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false),
                    )
                    hero.unit?.takeIf { it.isNotBlank() }?.let { unit ->
                        Spacer(Modifier.width(3.dp))
                        Text(
                            text = unit,
                            style = MaterialTheme.typography.labelLarge,
                            color = palette.onContainer.copy(alpha = 0.84f),
                            modifier = Modifier.padding(bottom = 2.dp),
                            maxLines = 1,
                        )
                    }
                }
                if (stackBadge) {
                    hero.badge?.takeIf { it.isNotBlank() }?.let { badge ->
                        Spacer(Modifier.size(4.dp))
                        HeroBadge(badge, palette)
                    }
                }
            }
            if (!stackBadge) {
                hero.badge?.takeIf { it.isNotBlank() }?.let { badge ->
                    HeroBadge(badge, palette, modifier = Modifier.widthIn(max = 96.dp))
                }
            }
        }
    }
}

@Composable
private fun HeroBadge(
    badge: String,
    palette: RikkaCardPalette,
    modifier: Modifier = Modifier,
) {
    Text(
        text = badge,
        style = MaterialTheme.typography.labelMedium,
        color = palette.onContainer,
        maxLines = 2,
        overflow = TextOverflow.Ellipsis,
        modifier = modifier,
    )
}

@Composable
private fun MetricsGrid(
    metrics: List<RikkaCardMetric>,
    palette: RikkaCardPalette,
    compact: Boolean = false,
) {
    if (metrics.isEmpty()) return
    val fontScale = LocalDensity.current.fontScale
    BoxWithConstraints(modifier = Modifier.fillMaxWidth()) {
        val columns = if (maxWidth < 280.dp || fontScale > 1.15f) 1 else 2
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            metrics.chunked(columns).forEach { rowMetrics ->
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    rowMetrics.forEach { metric ->
                        MetricCell(
                            metric = metric,
                            palette = palette,
                            compact = compact,
                            modifier = Modifier.weight(1f),
                        )
                    }
                    if (rowMetrics.size < columns) {
                        repeat(columns - rowMetrics.size) {
                            Spacer(Modifier.weight(1f))
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun MetricCell(
    metric: RikkaCardMetric,
    palette: RikkaCardPalette,
    compact: Boolean,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier
            .clip(RoundedCornerShape(14.dp))
            .background(palette.overlay)
            .padding(horizontal = 12.dp, vertical = if (compact) 8.dp else 10.dp),
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        Text(
            text = metric.label,
            style = MaterialTheme.typography.labelSmall,
            color = palette.onContainer.copy(alpha = 0.76f),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Text(
            text = metric.value,
            style = if (compact) MaterialTheme.typography.bodyMedium else MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.SemiBold,
            color = palette.onContainer,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun BodyText(
    body: String?,
    palette: RikkaCardPalette,
    emphasized: Boolean = false,
    alert: Boolean = false,
) {
    if (body.isNullOrBlank()) return
    val modifier = if (alert) {
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(palette.accentOverlay)
            .padding(horizontal = 12.dp, vertical = 10.dp)
    } else {
        Modifier.fillMaxWidth()
    }
    Text(
        text = body,
        style = if (emphasized) MaterialTheme.typography.bodyMedium else MaterialTheme.typography.bodyMedium,
        fontWeight = if (emphasized) FontWeight.Medium else FontWeight.Normal,
        color = palette.onContainer.copy(alpha = 0.92f),
        lineHeight = 20.sp,
        modifier = modifier,
    )
}

@Composable
private fun CardList(
    items: List<RikkaCardListItem>,
    palette: RikkaCardPalette,
) {
    if (items.isEmpty()) return
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(palette.overlay),
    ) {
        items.forEachIndexed { index, item ->
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .semantics(mergeDescendants = true) {}
                    .padding(horizontal = 12.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                rikkaCardIcon(item.icon)?.let { icon ->
                    Icon(
                        imageVector = icon,
                        contentDescription = null,
                        tint = palette.onContainer.copy(alpha = 0.82f),
                        modifier = Modifier.size(18.dp),
                    )
                }
                Text(
                    text = item.label,
                    style = MaterialTheme.typography.bodyMedium,
                    color = palette.onContainer,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                val itemValue = item.value
                if (!itemValue.isNullOrBlank()) {
                    Text(
                        text = itemValue,
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = palette.onContainer,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            if (index != items.lastIndex) {
                HorizontalDivider(
                    modifier = Modifier.padding(horizontal = 12.dp),
                    color = palette.onContainer.copy(alpha = 0.14f),
                )
            }
        }
    }
}

@Composable
private fun ActionRow(
    actions: List<RikkaCardAction>,
    palette: RikkaCardPalette,
    enabled: Boolean,
    onCopy: (String) -> Unit,
    onOpen: (String) -> Unit,
) {
    val fontScale = LocalDensity.current.fontScale
    BoxWithConstraints(modifier = Modifier.fillMaxWidth()) {
        val stackActions = actions.size > 1 && (maxWidth < 280.dp || fontScale > 1.15f)
        if (stackActions) {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                actions.forEach { action ->
                    CardActionButton(
                        action = action,
                        palette = palette,
                        enabled = enabled,
                        onCopy = onCopy,
                        onOpen = onOpen,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
        } else {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                actions.forEach { action ->
                    CardActionButton(
                        action = action,
                        palette = palette,
                        enabled = enabled,
                        onCopy = onCopy,
                        onOpen = onOpen,
                        modifier = Modifier.weight(1f),
                    )
                }
            }
        }
    }
}

@Composable
private fun CardActionButton(
    action: RikkaCardAction,
    palette: RikkaCardPalette,
    enabled: Boolean,
    onCopy: (String) -> Unit,
    onOpen: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val isCopy = action.action == "copy"
    Surface(
        onClick = {
            if (isCopy) onCopy(action.target) else onOpen(action.target)
        },
        enabled = enabled,
        shape = RoundedCornerShape(12.dp),
        color = if (isCopy) palette.buttonFill else palette.buttonOutline,
        contentColor = palette.onContainer,
        border = if (isCopy) null else BorderStroke(1.dp, palette.onContainer.copy(alpha = 0.26f)),
        modifier = modifier.defaultMinSize(minHeight = 48.dp),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 9.dp),
            horizontalArrangement = Arrangement.Center,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                imageVector = if (isCopy) HugeIcons.Copy01 else HugeIcons.Link01,
                contentDescription = null,
                modifier = Modifier.size(16.dp),
            )
            Spacer(Modifier.width(6.dp))
            Text(
                text = action.label,
                style = MaterialTheme.typography.labelLarge,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun Footer(
    footer: RikkaCardFooter,
    palette: RikkaCardPalette,
) {
    val source = footer.source?.takeIf { it.isNotBlank() }
    val updatedAt = footer.updatedAt?.takeIf { it.isNotBlank() }
    if (source == null && updatedAt == null) return
    HorizontalDivider(color = palette.onContainer.copy(alpha = 0.14f))
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .semantics(mergeDescendants = true) {},
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = source.orEmpty(),
            style = MaterialTheme.typography.labelSmall,
            color = palette.onContainer.copy(alpha = 0.66f),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        if (updatedAt != null) {
            Text(
                text = updatedAt,
                style = MaterialTheme.typography.labelSmall,
                color = palette.onContainer.copy(alpha = 0.66f),
                maxLines = 1,
            )
        }
    }
}

private data class RikkaCardPalette(
    val colors: List<Color>,
    val onContainer: Color,
    val overlay: Color,
    val accentOverlay: Color,
    val buttonFill: Color,
    val buttonOutline: Color,
)

private fun rikkaCardPalette(
    theme: RikkaCardTheme,
    dark: Boolean,
    scheme: ColorScheme,
): RikkaCardPalette {
    fun colored(
        start: Color,
        end: Color,
        onContainer: Color,
        accentAlpha: Float = 0.20f,
    ): RikkaCardPalette = RikkaCardPalette(
        colors = listOf(start, end),
        onContainer = onContainer,
        overlay = onContainer.copy(alpha = 0.13f),
        accentOverlay = onContainer.copy(alpha = accentAlpha),
        buttonFill = onContainer.copy(alpha = 0.22f),
        buttonOutline = onContainer.copy(alpha = 0.08f),
    )

    return when (theme) {
        RikkaCardTheme.Sunny -> if (dark) {
            colored(Color(0xFF7A4206), Color(0xFF422000), Color(0xFFFFF1DC))
        } else {
            colored(Color(0xFFFFB300), Color(0xFFF57C00), Color.White)
        }

        RikkaCardTheme.Rain -> if (dark) {
            colored(Color(0xFF234B9E), Color(0xFF10224F), Color(0xFFEFF5FF))
        } else {
            colored(Color(0xFF3B82F6), Color(0xFF1D4ED8), Color.White)
        }

        RikkaCardTheme.Snow -> if (dark) {
            colored(Color(0xFF15516C), Color(0xFF0C2B3E), Color(0xFFE8F8FF))
        } else {
            colored(Color(0xFFD9F2FF), Color(0xFFA5D8F3), Color(0xFF0B2A3A))
        }

        RikkaCardTheme.Night -> if (dark) {
            colored(Color(0xFF1E1B4B), Color(0xFF090D20), Color(0xFFEDE9FE))
        } else {
            colored(Color(0xFF3F3D86), Color(0xFF23214F), Color(0xFFF2F0FF))
        }

        RikkaCardTheme.Neutral -> RikkaCardPalette(
            colors = listOf(scheme.surfaceContainerHigh, scheme.surfaceContainer),
            onContainer = scheme.onSurface,
            overlay = scheme.surfaceContainerLowest.copy(alpha = 0.62f),
            accentOverlay = scheme.primaryContainer.copy(alpha = 0.72f),
            buttonFill = scheme.primaryContainer,
            buttonOutline = scheme.surfaceContainerHighest,
        )
    }
}

internal fun rikkaCardIcon(name: String?): ImageVector? = when (name) {
    "sun" -> HugeIcons.Sun01
    "cloud", "cloud-rain", "rain", "snow", "weather" -> HugeIcons.Cloud
    "night" -> HugeIcons.Moon02
    "calendar" -> HugeIcons.Calendar03
    "clock" -> HugeIcons.Clock01
    "device" -> HugeIcons.SmartPhone01
    "battery", "memory" -> HugeIcons.DashboardSpeed02
    "storage" -> HugeIcons.CloudServer
    "alert" -> HugeIcons.Alert01
    "info", "bell" -> HugeIcons.Notification01
    "check" -> HugeIcons.CheckList
    "link" -> HugeIcons.Link01
    "settings" -> HugeIcons.Settings03
    else -> null
}
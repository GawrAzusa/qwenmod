package me.rerere.rikkahub.ui.components.message

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Notification01
import me.rerere.rikkahub.R
import me.rerere.rikkahub.ui.components.cards.RikkaCardView

/**
 * 空闲时单独开一轮的运行时通知。角色是 user 但不是用户说的话，
 * 所以不显示成气泡，也不能编辑。
 *
 * #25: Notice.card 有效的通知直接渲染原生结构化卡片，保留“查看原文 / 重试 / 删除”入口；
 * 没有 card 的通知保持原来的折叠文本样式。
 */
@Composable
fun ChatMessageNotices(
    message: UIMessage,
    onRetry: (() -> Unit)?,
    onDelete: () -> Unit,
    modifier: Modifier = Modifier,
    onOpenTarget: (String) -> Unit = {},
    onCardRetry: (() -> Unit)? = onRetry,
) {
    val notices = remember(message.parts) { message.parts.filterIsInstance<UIMessagePart.Notice>() }
    val cardNotices = notices.filter { it.card != null }
    val plainNotices = notices.filter { it.card == null }

    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        if (cardNotices.isNotEmpty()) {
            CardNotices(
                notices = cardNotices,
                onRetry = onCardRetry,
                onDelete = onDelete,
                onOpenTarget = onOpenTarget,
            )
        }
        if (plainNotices.isNotEmpty()) {
            PlainNotices(
                notices = plainNotices,
                onRetry = onRetry,
                onDelete = onDelete,
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun CardNotices(
    notices: List<UIMessagePart.Notice>,
    onRetry: (() -> Unit)?,
    onDelete: () -> Unit,
    onOpenTarget: (String) -> Unit,
) {
    var detailsExpanded by rememberSaveable { mutableStateOf(false) }
    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        notices.forEach { notice ->
            val card = notice.card
            if (card != null) {
                RikkaCardView(
                    card = card,
                    onOpenTarget = onOpenTarget,
                )
            }
        }
        FlowRow(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(4.dp, Alignment.End),
            verticalArrangement = Arrangement.Center,
        ) {
            TextButton(onClick = { detailsExpanded = !detailsExpanded }) {
                Text(
                    stringResource(
                        if (detailsExpanded) R.string.chat_notice_hide_details
                        else R.string.chat_notice_show_details
                    )
                )
            }
            if (onRetry != null) {
                TextButton(onClick = onRetry) { Text(stringResource(R.string.chat_page_notice_retry)) }
            }
            TextButton(onClick = onDelete) { Text(stringResource(R.string.delete)) }
        }
        AnimatedVisibility(
            visible = detailsExpanded,
            enter = expandVertically() + fadeIn(),
            exit = shrinkVertically() + fadeOut(),
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                notices.forEach { notice ->
                    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(
                            text = notice.title,
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Text(
                            text = notice.text,
                            style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun PlainNotices(
    notices: List<UIMessagePart.Notice>,
    onRetry: (() -> Unit)?,
    onDelete: () -> Unit,
) {
    var expanded by rememberSaveable { mutableStateOf(false) }
    Surface(
        onClick = { expanded = !expanded },
        modifier = Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.large,
        color = MaterialTheme.colorScheme.surfaceContainerLow,
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            notices.forEach { notice ->
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Icon(
                        imageVector = HugeIcons.Notification01,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Text(
                        text = notice.title,
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            AnimatedVisibility(
                visible = expanded,
                enter = expandVertically() + fadeIn(),
                exit = shrinkVertically() + fadeOut(),
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    notices.forEach { notice ->
                        Text(
                            text = notice.text,
                            style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.End,
                    ) {
                        if (onRetry != null) {
                            TextButton(onClick = onRetry) { Text(stringResource(R.string.chat_page_notice_retry)) }
                        }
                        TextButton(onClick = onDelete) { Text(stringResource(R.string.delete)) }
                    }
                }
            }
        }
    }
}
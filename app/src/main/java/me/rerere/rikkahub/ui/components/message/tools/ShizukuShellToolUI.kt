package me.rerere.rikkahub.ui.components.message.tools

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.ComputerTerminal01
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.ai.tools.local.ShizukuShellDecision
import me.rerere.rikkahub.data.ai.tools.local.parseShizukuShellRequest
import me.rerere.rikkahub.data.ai.tools.local.shizukuShellDecision

/**
 * MOD r34 (VF-3): shizuku_shell 确认卡直接展示命令列表和只读/需确认标记，
 * 批量命令共用一张卡，用户点一次即批准整批。
 */
object ShizukuShellToolUI : ToolUIRenderer {
    private const val TITLE_MAX_CHARS = 40

    override val toolName: String = "shizuku_shell"

    override val rendersApprovalStatus: Boolean = true

    override fun icon(context: ToolUIContext): ImageVector = HugeIcons.ComputerTerminal01

    @Composable
    override fun title(context: ToolUIContext): String {
        val request = remember(context.arguments) { parseShizukuShellRequest(context.arguments) }
        val commands = request.commands
        if (commands.isEmpty()) return stringResource(R.string.tool_ui_shizuku_shell_default)
        val firstConfirm = commands.firstOrNull {
            shizukuShellDecision(it) == ShizukuShellDecision.NEEDS_CONFIRMATION
        }
        val overallStatus = firstConfirm?.let { command ->
            resolveShizukuShellCommandStatus(
                decision = shizukuShellDecision(command),
                approvalState = context.tool.approvalState,
                isExecuted = context.tool.isExecuted,
                outputCancelled = isCancelledOutput(context),
            )
        }
        if (request.isBatch) {
            val needsConfirm = commands.count {
                shizukuShellDecision(it) == ShizukuShellDecision.NEEDS_CONFIRMATION
            }
            return when (val status = overallStatus) {
                ShizukuShellCommandStatus.APPROVED,
                ShizukuShellCommandStatus.CANCELLED,
                ShizukuShellCommandStatus.DENIED,
                ShizukuShellCommandStatus.EXECUTED -> {
                    val label = commandStatusLabel(status)
                    stringResource(R.string.tool_ui_shizuku_shell_batch_state, commands.size, label)
                }

                else -> if (needsConfirm == 0) {
                    stringResource(R.string.tool_ui_shizuku_shell_batch_plain, commands.size)
                } else {
                    stringResource(R.string.tool_ui_shizuku_shell_batch, commands.size, needsConfirm)
                }
            }
        }
        val preview = commands[0].replace("\n", " ").trim()
            .let { if (it.length > TITLE_MAX_CHARS) it.take(TITLE_MAX_CHARS) + "…" else it }
        return stringResource(R.string.tool_ui_shizuku_shell, preview)
    }

    override fun hasSummary(context: ToolUIContext): Boolean {
        val request = parseShizukuShellRequest(context.arguments)
        return request.commands.isNotEmpty() || context.content != null
    }

    @Composable
    override fun Summary(context: ToolUIContext) {
        val request = remember(context.arguments) { parseShizukuShellRequest(context.arguments) }
        if (request.commands.isEmpty()) return
        val cancelledOutput = isCancelledOutput(context)
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            request.commands.forEach { command ->
                // 只读/禁止来自策略；需确认命令的标签再叠加实际审批/取消状态，避免已结束卡片仍显示“需确认”
                val decision = shizukuShellDecision(command)
                val status = resolveShizukuShellCommandStatus(
                    decision = decision,
                    approvalState = context.tool.approvalState,
                    isExecuted = context.tool.isExecuted,
                    outputCancelled = cancelledOutput,
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.Top,
                ) {
                    Text(
                        text = commandStatusLabel(status),
                        style = MaterialTheme.typography.labelSmall,
                        color = when (status) {
                            ShizukuShellCommandStatus.BLOCKED,
                            ShizukuShellCommandStatus.PENDING,
                            ShizukuShellCommandStatus.DENIED -> MaterialTheme.colorScheme.error

                            ShizukuShellCommandStatus.READONLY,
                            ShizukuShellCommandStatus.APPROVED -> MaterialTheme.colorScheme.primary

                            ShizukuShellCommandStatus.CANCELLED,
                            ShizukuShellCommandStatus.EXECUTED -> MaterialTheme.colorScheme.onSurfaceVariant
                        },
                        modifier = Modifier.padding(top = 1.dp),
                    )
                    Text(
                        text = command,
                        style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        fontSize = 11.sp,
                        lineHeight = 14.sp,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                }
            }
        }
    }

    private fun isCancelledOutput(context: ToolUIContext): Boolean =
        context.content?.getStringContent("status") == "cancelled"

    @Composable
    private fun commandStatusLabel(status: ShizukuShellCommandStatus): String = when (status) {
        ShizukuShellCommandStatus.BLOCKED -> stringResource(R.string.tool_ui_shizuku_shell_blocked)
        ShizukuShellCommandStatus.READONLY -> stringResource(R.string.tool_ui_shizuku_shell_readonly)
        ShizukuShellCommandStatus.PENDING -> stringResource(R.string.tool_ui_shizuku_shell_confirm)
        ShizukuShellCommandStatus.APPROVED -> stringResource(R.string.tool_ui_shizuku_shell_approved)
        ShizukuShellCommandStatus.CANCELLED -> stringResource(R.string.tool_ui_shizuku_shell_cancelled)
        ShizukuShellCommandStatus.DENIED -> stringResource(R.string.tool_ui_shizuku_shell_denied)
        ShizukuShellCommandStatus.EXECUTED -> stringResource(R.string.tool_ui_shizuku_shell_executed)
    }
}
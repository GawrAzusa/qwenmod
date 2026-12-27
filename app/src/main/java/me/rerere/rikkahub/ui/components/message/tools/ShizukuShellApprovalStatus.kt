package me.rerere.rikkahub.ui.components.message.tools

import me.rerere.ai.ui.ToolApprovalState
import me.rerere.rikkahub.data.ai.tools.local.ShizukuShellDecision

/** 审批卡片上单条命令的展示状态（策略风险 + 实际审批/执行结果）。 */
internal enum class ShizukuShellCommandStatus {
    BLOCKED,
    READONLY,
    PENDING,
    APPROVED,
    CANCELLED,
    DENIED,
    EXECUTED,
}

/**
 * #41: 只读/禁止是命令策略属性；需确认命令的标签必须跟随审批与执行状态，
 * 不能在批准或取消后继续显示“需确认”。
 */
internal fun resolveShizukuShellCommandStatus(
    decision: ShizukuShellDecision,
    approvalState: ToolApprovalState,
    isExecuted: Boolean,
    outputCancelled: Boolean,
): ShizukuShellCommandStatus = when (decision) {
    ShizukuShellDecision.BLOCKED -> ShizukuShellCommandStatus.BLOCKED
    ShizukuShellDecision.READONLY -> ShizukuShellCommandStatus.READONLY
    ShizukuShellDecision.NEEDS_CONFIRMATION -> when {
        // 用户明确拒绝优先（包括插话作废写入的 Denied）
        approvalState is ToolApprovalState.Denied -> ShizukuShellCommandStatus.DENIED
        // 暂停/停止/插话作废可能保留 Pending，但已写入 cancelled 输出
        outputCancelled || (approvalState is ToolApprovalState.Pending && isExecuted) ->
            ShizukuShellCommandStatus.CANCELLED
        approvalState is ToolApprovalState.Approved -> ShizukuShellCommandStatus.APPROVED
        isExecuted -> ShizukuShellCommandStatus.EXECUTED
        else -> ShizukuShellCommandStatus.PENDING
    }
}
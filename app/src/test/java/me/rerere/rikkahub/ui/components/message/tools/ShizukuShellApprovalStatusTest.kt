package me.rerere.rikkahub.ui.components.message.tools

import me.rerere.ai.ui.ToolApprovalState
import me.rerere.rikkahub.data.ai.tools.local.ShizukuShellDecision
import org.junit.Assert.assertEquals
import org.junit.Test

class ShizukuShellApprovalStatusTest {

    private fun status(
        decision: ShizukuShellDecision,
        approvalState: ToolApprovalState,
        isExecuted: Boolean = false,
        outputCancelled: Boolean = false,
    ) = resolveShizukuShellCommandStatus(decision, approvalState, isExecuted, outputCancelled)

    @Test
    fun `blocked and readonly keep policy labels regardless of approval state`() {
        assertEquals(
            ShizukuShellCommandStatus.BLOCKED,
            status(ShizukuShellDecision.BLOCKED, ToolApprovalState.Approved, isExecuted = true),
        )
        assertEquals(
            ShizukuShellCommandStatus.READONLY,
            status(ShizukuShellDecision.READONLY, ToolApprovalState.Auto, isExecuted = true),
        )
    }

    @Test
    fun `confirmation command reflects pending approved denied states`() {
        assertEquals(
            ShizukuShellCommandStatus.PENDING,
            status(ShizukuShellDecision.NEEDS_CONFIRMATION, ToolApprovalState.Pending),
        )
        assertEquals(
            ShizukuShellCommandStatus.APPROVED,
            status(
                ShizukuShellDecision.NEEDS_CONFIRMATION,
                ToolApprovalState.Approved,
                isExecuted = true,
            ),
        )
        assertEquals(
            ShizukuShellCommandStatus.DENIED,
            status(
                ShizukuShellDecision.NEEDS_CONFIRMATION,
                ToolApprovalState.Denied("no"),
                isExecuted = true,
            ),
        )
    }

    @Test
    fun `cancelled pending tool no longer shows pending`() {
        assertEquals(
            ShizukuShellCommandStatus.CANCELLED,
            status(
                ShizukuShellDecision.NEEDS_CONFIRMATION,
                ToolApprovalState.Pending,
                isExecuted = true,
            ),
        )
        assertEquals(
            ShizukuShellCommandStatus.CANCELLED,
            status(
                ShizukuShellDecision.NEEDS_CONFIRMATION,
                ToolApprovalState.Pending,
                isExecuted = true,
                outputCancelled = true,
            ),
        )
    }

    @Test
    fun `already approved tool cancelled before execution shows cancelled`() {
        assertEquals(
            ShizukuShellCommandStatus.CANCELLED,
            status(
                ShizukuShellDecision.NEEDS_CONFIRMATION,
                ToolApprovalState.Approved,
                isExecuted = true,
                outputCancelled = true,
            ),
        )
    }

    @Test
    fun `steer denied tool remains denied even with cancelled output`() {
        assertEquals(
            ShizukuShellCommandStatus.DENIED,
            status(
                ShizukuShellDecision.NEEDS_CONFIRMATION,
                ToolApprovalState.Denied("用户插话，原待审批动作已作废"),
                isExecuted = true,
                outputCancelled = true,
            ),
        )
    }

    @Test
    fun `auto executed confirmation command shows executed rather than pending`() {
        assertEquals(
            ShizukuShellCommandStatus.EXECUTED,
            status(
                ShizukuShellDecision.NEEDS_CONFIRMATION,
                ToolApprovalState.Auto,
                isExecuted = true,
            ),
        )
    }
}
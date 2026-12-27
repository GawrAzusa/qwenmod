package me.rerere.rikkahub.data.ai.mcp

import me.rerere.common.http.CredentialRedactor

sealed class McpStatus {
    data object Idle : McpStatus()
    data object Connecting : McpStatus()
    data object Connected : McpStatus()
    data class Reconnecting(val attempt: Int, val maxAttempts: Int) : McpStatus()

    /**
     * 连接/同步出错。文案会展示给用户并可复制，只能经 [from] 构造，由它遮掉 URL 等处的凭证
     *
     * @param message 简短摘要，用于列表内联展示
     * @param detail 完整错误信息（含 cause 链与堆栈），用于展开查看与复制；无异常来源时为 null
     */
    @ConsistentCopyVisibility
    data class Error private constructor(val message: String, val detail: String?) : McpStatus() {
        companion object {
            fun from(throwable: Throwable, fallbackMessage: String? = null): Error {
                val summary = throwable.message?.takeIf { it.isNotBlank() }
                    ?: fallbackMessage
                    ?: throwable.javaClass.simpleName
                return redacted(message = summary, detail = throwable.stackTraceToString())
            }

            fun from(message: String): Error = redacted(message = message, detail = null)

            private fun redacted(message: String, detail: String?): Error = Error(
                message = CredentialRedactor.redactText(message),
                detail = detail?.let(CredentialRedactor::redactText),
            )
        }
    }

    /** 服务器返回 401，需要用户完成 OAuth 授权。 */
    data object NeedsAuthorization : McpStatus()

    /** 正在进行 OAuth 授权流程（等待浏览器回调 / 交换令牌）。 */
    data object Authorizing : McpStatus()
}

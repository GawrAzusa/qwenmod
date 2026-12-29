package me.rerere.ai.core

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.Transient
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import me.rerere.ai.provider.Model
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart

@Serializable
data class Tool(
    val name: String,
    val description: String,
    val parameters: () -> InputSchema? = { null },
    val systemPrompt: (model: Model, messages: List<UIMessage>) -> String = { _, _ -> "" },
    val needsApproval: (JsonElement) -> Boolean = { false },
    // 本地执行策略不进入序列化协议。
    /** 仅允许可安全并发、没有副作用的工具选择加入。 */
    @Transient val isReadOnlySafe: Boolean = false,
    /** null 使用循环默认值；正数指定外层超时；非正数由工具自行管理，外层仍限 15 分钟。 */
    @Transient val timeoutMillis: Long? = null,
    /** 输出触顶或参数不完整时拒绝执行，避免部分写入。 */
    @Transient val rejectOnTruncatedOutput: Boolean = false,
    val execute: suspend (JsonElement) -> List<UIMessagePart>
) {
    // 保留旧位置参数和已编译调用方使用的构造函数（包括默认参数桥接）。
    constructor(
        name: String,
        description: String,
        parameters: () -> InputSchema? = { null },
        systemPrompt: (Model, List<UIMessage>) -> String = { _, _ -> "" },
        needsApproval: (JsonElement) -> Boolean = { false },
        execute: suspend (JsonElement) -> List<UIMessagePart>,
    ) : this(name, description, parameters, systemPrompt, needsApproval, isReadOnlySafe = false, execute = execute)

    @Deprecated("Binary compatibility", level = DeprecationLevel.HIDDEN)
    @JvmName("component6")
    fun legacyExecute() = execute

    // ChatToolFactory 等已编译的包装器通过旧 copy$default 替换 execute，不能丢掉新策略。
    @Deprecated("Binary compatibility", level = DeprecationLevel.HIDDEN)
    fun copy(
        name: String = this.name,
        description: String = this.description,
        parameters: () -> InputSchema? = this.parameters,
        systemPrompt: (Model, List<UIMessage>) -> String = this.systemPrompt,
        needsApproval: (JsonElement) -> Boolean = this.needsApproval,
        execute: suspend (JsonElement) -> List<UIMessagePart> = this.execute,
    ) = copy(name, description, parameters, systemPrompt, needsApproval, isReadOnlySafe = isReadOnlySafe, execute = execute)
}

@Serializable
sealed class InputSchema {
    @Serializable
    @SerialName("object")
    data class Obj(
        val properties: JsonObject,
        val required: List<String>? = null,
    ) : InputSchema()
}

package me.rerere.ai.agent

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import me.rerere.ai.core.Tool
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.Provider
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.provider.TextGenerationResult
import me.rerere.ai.ui.StreamChunk
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** R38：AgentLoop 自愈重试的最小单测，确保只撤回当前生成步骤并切到全量工具重试一次。 */
class AgentRecoveryTest {
    private fun tool(name: String) = Tool(name = name, description = name, execute = { listOf(UIMessagePart.Text("ok")) })

    @Test
    fun `recoverStep rewinds current step and retries once with full tools`() = runTest {
        val selected = listOf(tool("selected_tool"))
        val full = selected + tool("missing_tool")
        var active = selected
        val provider = RecoveryProvider().apply {
            stream {
                emit(StreamChunk.TextStart("t1"))
                emit(StreamChunk.TextDelta("t1", "旧回答会被撤回"))
                emit(StreamChunk.TextEnd("t1"))
                emit(StreamChunk.ToolCallStart("c1", "missing_tool"))
                emit(StreamChunk.ToolCallDelta("c1", inputDelta = "{}"))
                emit(StreamChunk.ToolCallEnd("c1"))
                emit(StreamChunk.Finish("tool_calls"))
            }
            stream {
                emit(StreamChunk.TextStart("t2"))
                emit(StreamChunk.TextDelta("t2", "重试后的回答"))
                emit(StreamChunk.TextEnd("t2"))
                emit(StreamChunk.Finish("stop"))
            }
        }
        var recoverCalls = 0
        val hooks = object : AgentHooks {
            override suspend fun prepareStep(messages: List<UIMessage>) = StepRequest(
                messages = messages,
                params = TextGenerationParams(model = ProviderSettingModel.model, tools = selected),
            )

            override suspend fun recoverStep(
                message: UIMessage,
                base: UIMessage,
                activeTools: List<Tool>,
            ): Boolean {
                recoverCalls++
                // 当前步骤里确实检测到了未注入的工具
                if (message.parts.filterIsInstance<UIMessagePart.Tool>().any { it.toolName == "missing_tool" }) {
                    active = full
                    return true
                }
                return false
            }
        }
        val events = runAgent(
            AgentRequest(
                provider = provider,
                providerSetting = ProviderSetting.OpenAI(),
                messages = listOf(UIMessage.user("hi")),
                tools = { active },
                stream = true,
            ),
            hooks,
        ).toList()

        assertEquals(1, recoverCalls)
        assertEquals(2, provider.requests.size)
        // 第二次请求声明全量工具；且空的基础回复不会被当成一条空 assistant 消息发给模型
        assertEquals(full.map { it.name }, provider.requests[1].params.tools.map { it.name })
        assertEquals(1, provider.requests[1].messages.size)
        val finished = events.last() as AgentEvent.Finished
        assertTrue(finished.message.texts().any { it == "重试后的回答" })
        assertFalse(finished.message.parts.any { it is UIMessagePart.Tool })
        assertFalse(finished.message.texts().any { it.contains("旧回答") })
    }

    private object ProviderSettingModel {
        val model = Model(modelId = "test-model")
    }

    private class RecoveryProvider : Provider<ProviderSetting> {
        data class Request(val messages: List<UIMessage>, val params: TextGenerationParams)

        val requests = mutableListOf<Request>()
        private val streams = ArrayDeque<suspend FlowCollector<StreamChunk>.() -> Unit>()

        fun stream(block: suspend FlowCollector<StreamChunk>.() -> Unit) {
            streams += block
        }

        override suspend fun listModels(providerSetting: ProviderSetting): List<Model> = emptyList()

        override suspend fun generateText(
            providerSetting: ProviderSetting,
            messages: List<UIMessage>,
            params: TextGenerationParams,
        ): TextGenerationResult = error("not used")

        override suspend fun streamText(
            providerSetting: ProviderSetting,
            messages: List<UIMessage>,
            params: TextGenerationParams,
        ): Flow<StreamChunk> {
            requests += Request(messages, params)
            val block = streams.removeFirst()
            return flow { block() }
        }
    }

    private fun UIMessage.texts() = parts.filterIsInstance<UIMessagePart.Text>().map { it.text }
}
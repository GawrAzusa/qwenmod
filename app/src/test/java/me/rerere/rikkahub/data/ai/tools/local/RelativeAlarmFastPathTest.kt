package me.rerere.rikkahub.data.ai.tools.local

import android.provider.AlarmClock
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import me.rerere.ai.agent.AgentFinishReason
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.assistant.AssistantStageLatencyLogger
import me.rerere.rikkahub.assistant.OrbStage
import me.rerere.rikkahub.assistant.clockConfirmation
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.toMessageNode
import me.rerere.rikkahub.service.ConversationSession
import me.rerere.rikkahub.service.FakeConversationStore
import me.rerere.rikkahub.service.QueuedMessage
import me.rerere.rikkahub.service.TurnResult
import me.rerere.rikkahub.service.deliverTurnResult
import me.rerere.rikkahub.service.tryRelativeAlarmTurn
import me.rerere.rikkahub.ui.assistant.assistantState
import me.rerere.rikkahub.ui.assistant.orbReplyDigest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import kotlin.uuid.Uuid

class RelativeAlarmFastPathTest {
    private val clock = Clock.fixed(Instant.parse("2026-12-28T00:00:00Z"), ZoneId.of("Asia/Shanghai"))
    private val assistant = Assistant()

    @Test
    fun `unambiguous commands send one request with matching metadata`() {
        assertEquals(listOf(LocalToolOption.TimeInfo, LocalToolOption.Alarms), assistant.localTools)
        for ((text, seconds, kind) in listOf(
            Triple("五分钟后叫我", 300, "alarm"),
            Triple("五分钟后叫我起床", 300, "alarm"),
            Triple("设置五分钟后的闹钟", 300, "alarm"),
            Triple("定个十分钟后的闹钟", 600, "alarm"),
            Triple("半个小时后的闹钟", 1800, "alarm"),
            Triple("两小时后叫我", 7200, "alarm"),
            Triple("两个小时后的闹钟", 7200, "alarm"),
            Triple("一刻钟后的闹钟", 900, "alarm"),
            Triple("三分钟倒计时", 180, "timer"),
            Triple("五分钟的计时器", 300, "timer"),
            Triple("三十秒倒计时", 30, "timer"),
            Triple("四十五分钟后叫我", 2700, "alarm"),
            Triple("九十九秒计时器", 99, "timer"),
            Triple("十一分钟倒计时", 660, "timer"),
            Triple("设一个小时后的闹钟", 3600, "alarm"),
            Triple("设置一个5分钟后的闹钟", 300, "alarm"),
            Triple("定个10分钟后的闹钟", 600, "alarm"),
            Triple("帮我设个半小时后的闹钟", 1800, "alarm"),
            Triple("半小时后叫我", 1800, "alarm"),
            Triple("5分钟后叫我", 300, "alarm"),
            Triple("请帮我设个 1 小时后的闹钟！", 3600, "alarm"),
            Triple("一刻钟后叫我起床", 900, "alarm"),
            Triple("设个3分钟的倒计时", 180, "timer"),
            Triple("设置一个45秒计时器", 45, "timer"),
        )) {
            val requests = mutableListOf<SystemClockIntent>()
            val result = checkNotNull(RelativeAlarmFastPath.tryExecute(assistant, text, clock) { requests.add(it) })
            val expected = if (kind == "timer") AlarmClock.ACTION_SET_TIMER else AlarmClock.ACTION_SET_ALARM
            assertEquals(text, expected, requests.single().action)
            assertEquals("alarm_reminder", result.toolName)
            assertEquals("system_clock", result.target)
            assertEquals(kind, result.kind)
            assertEquals(clock.millis() + seconds * 1000L, result.triggerAtMillis)
            assertTrue(result.confirmationText.contains(checkNotNull(result.formattedTime)))
            assertNull(result.error)
            val input = checkNotNull(RelativeAlarmFastPath.match(assistant, text)).input
            assertNotNull(text, clockConfirmation(result.toolName, input, result.payload))
        }
    }

    @Test
    fun `no side effects when disabled or when any part is outside the grammar`() {
        val forbidden = SystemClockLauncher { error("unexpected intent") }
        val disabled = assistant.copy(localTools = listOf(LocalToolOption.TimeInfo))
        assertNull(RelativeAlarmFastPath.tryExecute(disabled, "5分钟后叫我", clock, forbidden))
        assertNull(RelativeAlarmFastPath.match(disabled.copy(systemPrompt = "千问大小姐"), "五分钟后叫我"))
        val unsupported = listOf(
            "五分钟后叫我好吗？", "怎么设五分钟后的闹钟", "不要设五分钟后的闹钟", "每天五分钟后叫我",
            "五分钟后叫我起来写代码", "用AI提醒我五分钟后起床", "五分钟后叫我，然后订餐", "五分钟后叫我？",
            "一二分钟倒计时", "十十分钟倒计时", "两十五秒倒计时", "二十五小时后叫我", "设一个半个小时后的闹钟",
            "设一个半小时后的闹钟", "帮我设一个半小时后的闹钟", "设置一个 半小时的倒计时",
            "为什么5分钟后叫我", "怎么设置一个5分钟后的闹钟", "5分钟后叫我吗", "5分钟后叫我呢", "5分钟后叫我？",
            "取消5分钟后的闹钟", "删掉5分钟后的闹钟", "改成5分钟后叫我", "别5分钟后叫我", "不要5分钟后叫我",
            "5分钟后叫我然后订餐", "顺便5分钟后叫我", "5分钟后叫我并且发消息", "如果5分钟后叫我", "再5分钟后叫我",
            "每天5分钟后叫我", "每周5分钟后叫我", "工作日5分钟后叫我", "5分钟后叫我喝水", "5分钟后叫我，用AI播报",
            "5分钟后叫我\n10分钟后叫我", "早安简报", "明早八点叫我", "0分钟后叫我", "-2分钟后叫我", "25小时后叫我",
            "999999999999999999分钟后叫我", "1 0分钟后叫我", "5分钟后叫我和10分钟后叫我", "闹钟", "",
        )
        for (text in unsupported) assertNull(text, RelativeAlarmFastPath.tryExecute(assistant, text, clock, forbidden))
    }

    @Test
    fun `voice turn preserves clock confirmation and zero model rounds with or without persona`() = runTest {
        for (prompt in listOf("", "你是千问大小姐")) {
            val user = UIMessage.user("五分钟后叫我")
            val initial = Conversation.ofId(Uuid.random()).copy(messageNodes = listOf(user.toMessageNode()))
            val store = FakeConversationStore()
            val session = ConversationSession(initial.id, initial, backgroundScope, store, {})
            session.initialize(load = { initial })
            val voice = CompletableDeferred<String?>()
            val queued = QueuedMessage(id = user.id, parts = user.parts, assistantOwned = true, reply = voice)
            val latency = AssistantStageLatencyLogger(clockMs = { 42L }, log = { _, _ -> })
            val trace = latency.start(voice = true).also { it.enqueued(user.id) }
            val job = launch(start = CoroutineStart.LAZY) {
                val result = session.tryRelativeAlarmTurn(queued, assistant.copy(systemPrompt = prompt), latency, clock = clock) { true }
                assertNotNull(result)
                val state = session.state.value.assistantState(session.replyMessageId.value, true)
                assertEquals(OrbStage.TOOL_DONE, orbReplyDigest(state, clock.zone) { _, _ -> "approval" }?.stage)
                session.deliverTurnResult(queued, TurnResult.Finished(AgentFinishReason.Completed), MutableSharedFlow())
            }
            session.setJob(job, message = queued)
            job.join()
            val message = checkNotNull(store.persisted).currentMessages.last()
            assertEquals((message.parts.last() as UIMessagePart.Text).text, voice.await())
            assertEquals(0, message.stepCount)
            trace.firstAudio()
            trace.finish()
            assertTrue(latency.snapshots().single().events.last().contains("turn_summary rounds=0 tools=[alarm_reminder]"))
        }
    }

    @Test
    fun `failed dispatch reports failure without retrying through the model`() {
        val events = mutableListOf<String>()
        val command = checkNotNull(RelativeAlarmFastPath.match(assistant, "5分钟后叫我"))
        val result = RelativeAlarmFastPath.tryExecute(
            command,
            clock,
            launcher = { events += "launch"; false },
            onBeforeLaunch = { events += "before_launch" },
        )
        assertEquals(listOf("before_launch", "launch"), events)
        assertEquals("NO_CLOCK_APP", result.error)
        assertTrue(result.confirmationText.contains("未设置"))
        assertNull(result.triggerAtMillis)
        assertNull(result.formattedTime)
    }
}
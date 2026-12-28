package me.rerere.rikkahub.data.ai.transformers

import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Test
import java.time.Clock
import java.time.Instant
import java.time.ZoneId

class TransientTurnTimeTransformerTest {
    private val now = Instant.parse("2026-12-28T02:07:48Z")
    private val transformer = TransientTurnTimeTransformer(Clock.fixed(now, ZoneId.of("Asia/Shanghai")))

    @Test
    fun `notice only user after a real user is skipped without being copied`() {
        val user = UIMessage.user("latest")
        val notice = UIMessage(role = MessageRole.USER, parts = listOf(UIMessagePart.Notice("info", "pending")))
        val after = transformer.applyTo(listOf(user, notice))
        assertEquals(user.id, after.first().id)
        assertEquals("\n<current_local_time>2026-12-28 10:07 (Mon, Asia/Shanghai, +08:00)</current_local_time>",
            (after.first().parts.last() as UIMessagePart.Text).text)
        assertSame(notice, after.last())
        assertEquals("latest", user.toText())
    }

    @Test
    fun `only last user is copied even if an assistant message follows it`() {
        val system = UIMessage.user("fixed").copy(role = MessageRole.SYSTEM)
        val user = UIMessage.user("5分钟后叫我")
        val before = listOf(system, UIMessage.user("old"), user, user.copy(role = MessageRole.ASSISTANT))
        val after = transformer.applyTo(before)
        assertNotSame(before, after)
        assertEquals(before.size, after.size)
        for (i in listOf(0, 1, 3)) assertSame(before[i], after[i])
        assertEquals(listOf(UIMessagePart.Text("5分钟后叫我")), before[2].parts)
        val tag = UIMessagePart.Text("\n<current_local_time>2026-12-28 10:07 (Mon, Asia/Shanghai, +08:00)</current_local_time>")
        assertEquals(user.copy(parts = user.parts + tag), after[2])
        assertSame(after, transformer.applyTo(after))
    }

    @Test
    fun `UTC is numeric and empty user parts are preserved`() {
        val messages = listOf(UIMessage.user("").copy(parts = emptyList()))
        val result = TransientTurnTimeTransformer(Clock.fixed(now, ZoneId.of("UTC"))).applyTo(messages)
        assertEquals("\n<current_local_time>2026-12-28 02:07 (Mon, UTC, +00:00)</current_local_time>",
            (result.single().parts.single() as UIMessagePart.Text).text)
        assertEquals(emptyList<UIMessagePart>(), messages.single().parts)
    }

    @Test
    fun `no user or existing tag is a no-op`() {
        val onlySystem = listOf(UIMessage.user("fixed").copy(role = MessageRole.SYSTEM))
        assertSame(onlySystem, transformer.applyTo(onlySystem))
        val tagged = listOf(UIMessage.user("<current_local_time>already present</current_local_time>"))
        assertSame(tagged, transformer.applyTo(tagged))
    }
}

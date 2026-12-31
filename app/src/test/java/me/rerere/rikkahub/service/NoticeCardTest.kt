package me.rerere.rikkahub.service

import kotlinx.serialization.json.Json
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.RikkaCard
import me.rerere.ai.ui.RikkaCardFooter
import me.rerere.ai.ui.RikkaCardHeader
import me.rerere.ai.ui.RikkaCardHero
import me.rerere.ai.ui.RikkaCardMetric
import me.rerere.ai.ui.RikkaCardTheme
import me.rerere.ai.ui.RikkaCardTemplate
import me.rerere.ai.ui.RikkaCardValidator
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.toNotificationSummary
import me.rerere.rikkahub.utils.JsonInstant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NoticeCardTest {
    private val weatherCard = RikkaCardValidator.validate(
        Json.parseToJsonElement(
            """
            {"schema":"rikka.card/v1","template":"hero-metric","theme":"rain",
             "header":{"title":"郑州天气","icon":"cloud-rain"},
             "hero":{"label":"当前","value":"18","unit":"°C","badge":"多云转小雨"},
             "metrics":[{"label":"降水概率","value":"80%"},{"label":"风力","value":"东北风 3 级"}],
             "body":"傍晚有雨，出门记得带伞。",
             "footer":{"source":"Open-Meteo","updatedAt":"08:00"}}
            """.trimIndent()
        ),
        strict = true,
    ).card!!

    @Test
    fun `notice with card survives JsonInstant round trip`() {
        val notice = UIMessagePart.Notice(
            title = "天气提醒",
            text = "郑州今天 18℃，傍晚有雨。",
            card = weatherCard,
        )
        val encoded = JsonInstant.encodeToString(
            UIMessage.serializer(),
            UIMessage(role = MessageRole.USER, parts = listOf(notice)),
        )
        val decoded = JsonInstant.decodeFromString(UIMessage.serializer(), encoded)
        val decodedNotice = decoded.parts.single() as UIMessagePart.Notice
        assertEquals("天气提醒", decodedNotice.title)
        assertEquals(weatherCard, decodedNotice.card)
    }

    @Test
    fun `legacy notice without card decodes with null card`() {
        val legacy = """{"role":"user","parts":[{"type":"notice","title":"旧通知","text":"旧内容"}]}"""
        val decoded = JsonInstant.decodeFromString(UIMessage.serializer(), legacy)
        val notice = decoded.parts.single() as UIMessagePart.Notice
        assertEquals("旧通知", notice.title)
        assertEquals("旧内容", notice.text)
        assertNull(notice.card)
    }

    @Test
    fun `corrupted or unknown schema card degrades to null without losing notice text`() {
        val broken = """{"title":"损坏卡片","text":"仍保留正文","card":{"schema":"rikka.card/v2","template":"digest","header":{"title":"坏数据"}}}"""
        val decoded = JsonInstant.decodeFromString(UIMessagePart.Notice.serializer(), broken)
        assertNull(decoded.card)
        assertEquals("损坏卡片", decoded.title)
        assertEquals("仍保留正文", decoded.text)

        val malformedType = """{"title":"类型错误","text":"正文","card":"not-an-object"}"""
        val decodedType = JsonInstant.decodeFromString(UIMessagePart.Notice.serializer(), malformedType)
        assertNull(decodedType.card)
        assertEquals("正文", decodedType.text)
    }

    @Test
    fun `notification summary prefers hero metrics and body then truncates`() {
        val summary = weatherCard.toNotificationSummary()
        assertTrue(summary, summary.contains("当前 18°C"))
        assertTrue(summary, summary.contains("降水概率 80%"))
        assertTrue(summary, summary.contains("傍晚有雨"))
        assertTrue(summary.length <= 120)

        val longBody = weatherCard.copy(body = "雨".repeat(200))
        assertEquals(120, longBody.toNotificationSummary(maxLength = 120).length)
        assertTrue(longBody.toNotificationSummary(maxLength = 120).endsWith("…"))

        val minimal = RikkaCard(
            template = RikkaCardTemplate.Alert,
            theme = RikkaCardTheme.Sunny,
            header = RikkaCardHeader(title = "设备警告"),
            body = "电池电量偏低，请尽快充电。",
        )
        assertEquals("电池电量偏低，请尽快充电。", minimal.toNotificationSummary())
    }

    @Test
    fun `inbox preserves card notice until taken`() {
        val inbox = ConversationInbox()
        val notice = UIMessagePart.Notice(title = "设备状态", text = "电池 18%", card = weatherCard)
        inbox.post("device-status", notice, wakeWhenPaused = true)

        val queued = inbox.state.value.notices.single()
        assertNotNull(queued.notice.card)
        assertTrue(queued.wakeWhenPaused)

        val taken = inbox.takeNotices()
        assertEquals(listOf(notice), taken)
        assertNotNull(taken.single().card)
    }
}
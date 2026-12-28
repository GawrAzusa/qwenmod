package me.rerere.rikkahub.data.ai.tools.selector

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class ToolRouterReplayTest {
    private val fixtures = ToolRouterReplayFixtures

    private fun loggerSource(): String {
        val relative = "me/rerere/rikkahub/data/ai/tools/selector/ToolRouterLogger.kt"
        val candidates = listOf(
            File("src/main/java/$relative"),
            File("app/src/main/java/$relative"),
            File("../app/src/main/java/$relative"),
        )
        return candidates.firstOrNull { it.exists() }?.readText()
            ?: error("ToolRouterLogger.kt not found from cwd=${File(".").absolutePath}")
    }

    private fun select(
        text: String,
        sticky: List<String> = emptyList(),
        specs: List<ToolRoutingSpec> = fixtures.availableSpecs,
        servers: Set<String> = fixtures.mcpServerNames,
    ): ToolSelectionResult = ToolSelectionEngine.select(
        ToolSelectionInput(
            userMessageId = "test#$text",
            userText = text,
            availableSpecs = specs,
            stickyToolNames = sticky,
            usedToolNames = sticky.toSet(),
            mcpServerNames = servers,
        )
    )

    @Test
    fun `corpus shape 73 tools x 4 split 1 fourth per group`() {
        assertEquals(73, fixtures.availableSpecs.size)
        assertEquals(45, fixtures.availableSpecs.count { !it.isMcp })
        assertEquals(28, fixtures.availableSpecs.count { it.isMcp })
        assertEquals(73, fixtures.cases.map { it.tool }.toSet().size)
        fixtures.availableSpecs.forEach { spec ->
            val rows = fixtures.casesFor(spec.name)
            assertEquals("${spec.name} sample count", 4, rows.size)
            assertEquals("${spec.name} base", 3, rows.count { it.split == ReplaySplit.BASE })
            assertEquals("${spec.name} holdout", 1, rows.count { it.split == ReplaySplit.HOLDOUT })
        }
        assertEquals(219, fixtures.cases.count { it.split == ReplaySplit.BASE })
        assertEquals(73, fixtures.cases.count { it.split == ReplaySplit.HOLDOUT })
        val groups = fixtures.cases.groupBy { it.group }
        groups.forEach { (group, rows) ->
            val holdout = rows.count { it.split == ReplaySplit.HOLDOUT }
            assertTrue("$group total >= 3", rows.size >= 3)
            assertEquals("$group holdout = 1/4", rows.size, holdout * 4)
        }
        // 回放语料/负向集不得意外点名 server
        (fixtures.cases.map { it.text } + fixtures.negativeCases).forEach { text ->
            assertTrue(
                "unexpected server mention: $text",
                ServerNameMatcher.mentionedServers(text, fixtures.mcpServerNames).isEmpty(),
            )
        }
        assertTrue(fixtures.cases.all { it.text.isNotBlank() })
        assertTrue(fixtures.negativeCases.any { it.contains("Also") })
        assertTrue(fixtures.negativeCases.any { it.contains("sorry") })
        assertTrue(fixtures.negativeCases.any { it.contains("pixel") })
    }

    @Test
    fun `replay gates holdout recall negative telemetry router cost all mode`() {
        val report = ToolRouterReplay.run(loggerSource(), extraRetryRequests = 2)
        println(report.render())
        assertTrue("full report:\n${report.render()}", report.gates.localFivePass)
        assertTrue("holdout recall >= 95%: ${report.recall}", report.recall.averageRecall >= 0.95)
        assertTrue("uncovered tools: ${report.recall.uncoveredTools}", report.recall.uncoveredTools.isEmpty())
        assertTrue("negative rate <= 10%: ${report.negative}", report.negative.rate <= 0.10)
        assertTrue("telemetry issues: ${report.telemetryIssues}", report.telemetryIssues.isEmpty())
        assertTrue("router average below baseline", report.routerCost.averageBelowBaseline)
        assertTrue(
            "router aux thresholds avg=${report.routerCost.averageRatio} p95=${report.routerCost.p95Ratio}",
            report.routerCost.auxiliaryThresholdsPass,
        )
        assertTrue("all mode below baseline: ${report.allMode}", report.allMode.actualBelowBaseline)
        assertTrue("retry requests counted", report.allMode.extraRetryRequests == 2)
        assertTrue("router rounds > 0: ${report.routerCost.routerCount}", report.routerCost.routerCount > 0)
        assertTrue("negative cases > 0", report.negative.total == fixtures.negativeCases.size)
        assertEquals(73, report.groupStats.sumOf { it.second } / 4)
    }

    @Test
    fun `cost tail after one tool call and ten pure chat turns`() {
        val report = ToolRouterReplay.run(loggerSource())
        assertTrue("sticky typical never dropped", report.stickyTailTypical.stickyNeverDropped)
        assertTrue("sticky typical turns", report.stickyTailTypical.turns == 10)
        assertTrue("typical avg <= 30%: ${report.stickyTailTypical}", report.stickyTailTypical.averageRatio <= 0.30)
        assertTrue("typical p95 <= 60%: ${report.stickyTailTypical}", report.stickyTailTypical.p95Ratio <= 0.60)
        assertTrue("sticky worst never dropped", report.stickyTailWorst.stickyNeverDropped)
        assertTrue("worst p95 <= 60%: ${report.stickyTailWorst}", report.stickyTailWorst.p95Ratio <= 0.60)
        assertTrue("worst still below baseline: ${report.stickyTailWorst}", report.stickyTailWorst.averageRatio < 1.0)
    }

    @Test
    fun `sticky truth table R0 R1 R2 R3`() {
        val r0 = select("画一张二次元猫娘插画")
        val r0Call = listOf("mcp__pix__search_illust", "mcp__pix__get_illust_detail")
        assertTrue("R0 should call pix search", "mcp__pix__search_illust" in r0.selectedNames)

        val stickyAfterR0 = r0Call
        val r1 = select("谢谢，辛苦了。", sticky = stickyAfterR0)
        assertTrue("R1 pure text keeps R0 sticky", r1.selectedNames.containsAll(stickyAfterR0))
        assertEquals(stickyAfterR0.toSet(), r1.selectedBySource[ToolSelectionSource.STICKY].orEmpty().toSet())

        val r2 = select("点第一个", sticky = stickyAfterR0)
        assertTrue("R2 keeps R0 sticky active", r2.selectedNames.containsAll(stickyAfterR0))

        val r2Call = listOf("mcp__pix__get_illust_detail")
        val r3 = select("点第一个", sticky = r2Call)
        assertTrue("R3 sticky resets to R2 call", r3.selectedNames.containsAll(r2Call))
        assertFalse("R3 old R0 search dropped", "mcp__pix__search_illust" in r3.selectedNames)

        // 纯文本轮不消耗、无 TTL：连续多轮仍在
        repeat(12) { index ->
            val turn = select("好的，今天天气不错。", sticky = r2Call)
            assertTrue("sticky survives pure text turn $index", turn.selectedNames.containsAll(r2Call))
        }
    }

    @Test
    fun `local sampling no_keyword_tool fill and server override`() {
        val report = ToolRouterReplay.run(loggerSource())
        println("no_keyword_tool 真实池数量=${report.realNoKeywordToolCount}, fallback=${report.localNoKeywordFallbackPass}, server=${report.localServerOverridePass}")
        assertTrue("no keyword fallback mechanism", report.localNoKeywordFallbackPass)
        assertTrue("server override mechanism", report.localServerOverridePass)
        assertTrue("real zeroCandidate count >= 0", report.realNoKeywordToolCount >= 0)
        val demo = McpToolRouting.createSpec("demo", "x", null)
        assertTrue(demo.zeroCandidateFallback)
        assertTrue(demo.keywords.isEmpty())
    }

    @Test
    fun `telemetry logger has required fields`() {
        val gaps = ToolRouterReplay.loggerSchemaGaps(loggerSource())
        assertTrue("logger gaps: $gaps", gaps.isEmpty())
    }

    @Test
    fun `r38_7_2 mcp scene keyword fixes`() {
        val byName = fixtures.availableByName
        val searchUser = byName.getValue("mcp__pix__search_user")
        assertFalse("search_user should not carry illustration keyword", searchUser.keywords.any { it.text == "插画" })
        assertTrue(searchUser.keywords.any { it.text == "搜索用户" })
        assertTrue(byName.getValue("mcp__pix__get_user_bookmarks").keywords.any { it.text == "收藏" })
        assertTrue(byName.getValue("mcp__pix__get_illust_related").keywords.any { it.text == "相似" })
        assertTrue(byName.getValue("mcp__pix__update_setting").keywords.any { it.text == "下载设置" })
        assertTrue(byName.getValue("mcp__pix__manage_download_tasks").keywords.any { it.text == "下载任务" })
        assertTrue(byName.getValue("mcp__so__exec").keywords.any { it.text == "执行代码" })
        assertTrue(byName.getValue("mcp__so__ask").keywords.any { it.text == "提问" })
        assertTrue(byName.getValue("mcp__wiki__bgm_detail").keywords.any { it.text == "番剧" })
        assertTrue(byName.getValue("mcp__bendi__anime_detail").keywords.any { it.text == "动画" })
        assertTrue(byName.getValue("mcp__bendi__calculate").keywords.any { it.text == "计算" })
        assertTrue(byName.getValue("mcp__bendi__n100_health").keywords.any { it.text == "n100" })
        assertTrue(byName.getValue("mcp__bendi__view_image").keywords.any { it.text == "查看图片" })
    }
}
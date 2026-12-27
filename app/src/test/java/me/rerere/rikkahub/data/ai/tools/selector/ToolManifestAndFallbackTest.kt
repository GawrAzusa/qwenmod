package me.rerere.rikkahub.data.ai.tools.selector

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ToolManifestAndFallbackTest {
    private val pixSpecs = listOf(
        McpToolRouting.createSpec("pix", "search_illust", "Search illustrations"),
        McpToolRouting.createSpec("pix", "get_illust_detail", "Get detail"),
    )
    private val calendarSpecs = listOf(
        ToolRoutingSpec(name = "calendar_create", domain = "calendar"),
        ToolRoutingSpec(name = "calendar_delete", domain = "calendar"),
    )
    private val coreSpec = ToolRoutingSpec(name = "phone_use", domain = "phone", core = true)

    private fun input(
        id: String,
        text: String,
        available: List<ToolRoutingSpec> = BuiltInToolRouting.specs + pixSpecs,
        attachments: Set<AttachmentKind> = emptySet(),
    ) = ToolSelectionInput(
        userMessageId = id,
        userText = text,
        attachments = attachments,
        availableSpecs = available,
        usedToolNames = emptySet(),
        mcpServerNames = setOf("pix"),
    )

    @Test
    fun `manifest lists uninjected names grouped by domain and server only in router`() {
        val specs = listOf(coreSpec) + calendarSpecs + pixSpecs
        val manifest = ToolManifestBuilder.build(
            mode = ToolInjectionMode.ROUTER,
            availableSpecs = specs,
            selectedNames = listOf("phone_use", "calendar_create"),
        )
        assertTrue(manifest.injected)
        assertEquals(3, manifest.toolCount)
        assertEquals(listOf("domain:calendar", "server:pix"), manifest.groups.map { it.key })
        assertEquals(listOf("calendar_delete"), manifest.groups[0].tools)
        assertEquals(listOf("mcp__pix__get_illust_detail", "mcp__pix__search_illust"), manifest.groups[1].tools)
        assertTrue(manifest.text.contains("- calendar: calendar_delete"))
        assertTrue(manifest.text.contains("- server:pix: mcp__pix__get_illust_detail, mcp__pix__search_illust"))
        assertTrue(manifest.text.contains(RequestToolsProtocol.NAME))
        assertEquals(manifest.text.length, manifest.chars)
        assertTrue(manifest.promptTokenEst > 0)
        assertTrue(manifest.requestToolsTokenEst > 0)
        assertEquals(manifest.promptTokenEst + manifest.requestToolsTokenEst, manifest.tokenEst)
        assertEquals(ToolRouterCost.VERSION, manifest.estimatorVersion)
    }

    @Test
    fun `manifest is empty for full escape over k and when all tools already injected`() {
        val specs = listOf(coreSpec) + calendarSpecs
        val allNames = specs.map { it.name }
        val full = ToolManifestBuilder.build(ToolInjectionMode.FULL_ESCAPE, specs, listOf("phone_use"))
        assertFalse(full.injected)
        assertEquals(0, full.tokenEst)
        val overK = ToolManifestBuilder.build(ToolInjectionMode.OVER_K, specs, listOf("phone_use"))
        assertFalse(overK.injected)
        assertEquals(0, overK.toolCount)
        val allInjected = ToolManifestBuilder.build(ToolInjectionMode.ROUTER, specs, allNames)
        assertFalse(allInjected.injected)
        assertEquals(0, allInjected.chars)
        assertEquals(0, allInjected.tokenEst)
    }

    @Test
    fun `empty route with task verb triggers task fallback only on that turn`() {
        val allSpecs = BuiltInToolRouting.specs + pixSpecs
        val state = ToolSelectionSessionState()
        val first = state.select("c", input("m1", "帮我把这些事情整理一下", allSpecs))
        assertEquals(ToolInjectionMode.FULL_ESCAPE, first.mode)
        assertEquals(FullEscapeReason.TASK_FALLBACK, first.fullEscapeReason)
        assertEquals(listOf("task_verb"), first.fallbackSources)
        assertEquals(allSpecs.map { it.name }, first.selectedNames)

        state.recordTurnOutcome("c", "m1", first.mode, missCounted = false)
        assertEquals(0, state.debugSnapshot("c")?.escalationRemaining)

        val second = state.select("c", input("m2", "你好", allSpecs))
        assertEquals(ToolInjectionMode.ROUTER, second.mode)
        assertEquals(null, second.fullEscapeReason)
        assertTrue(second.fallbackSources.isEmpty())
        assertEquals(0, state.debugSnapshot("c")?.escalationRemaining)
    }

    @Test
    fun `task fallback negative cases and explicit escape reasons are not overridden`() {
        val allSpecs = BuiltInToolRouting.specs + pixSpecs
        val hello = ToolSelectionEngine.select(input("m1", "你好", allSpecs))
        assertEquals(ToolInjectionMode.ROUTER, hello.mode)
        assertFalse(hello.fullEscapeReason == FullEscapeReason.TASK_FALLBACK)

        val poem = ToolSelectionEngine.select(input("m2", "谢谢，写一首诗", allSpecs))
        assertEquals(ToolInjectionMode.ROUTER, poem.mode)

        val selfHeal = ToolSelectionEngine.select(
            ToolSelectionInput(
                userMessageId = "m3",
                userText = "帮我整理一下",
                availableSpecs = allSpecs,
                usedToolNames = emptySet(),
                fullEscapeReason = FullEscapeReason.SELF_HEAL,
                mcpServerNames = setOf("pix"),
            )
        )
        assertEquals(FullEscapeReason.SELF_HEAL, selfHeal.fullEscapeReason)
        assertTrue(selfHeal.fallbackSources.isEmpty())
    }

    @Test
    fun `task fallback detector reports attachment and url sources`() {
        assertEquals(listOf("attachment"), TaskFallbackDetector.detect("看看这个", setOf(AttachmentKind.IMAGE)))
        assertEquals(listOf("url"), TaskFallbackDetector.detect("看看 https://example.com/a", emptySet()))
        val coreOnly = listOf(coreSpec)
        val withAttachment = ToolSelectionEngine.select(
            input("m1", "看看", coreOnly, setOf(AttachmentKind.IMAGE))
        )
        assertEquals(FullEscapeReason.TASK_FALLBACK, withAttachment.fullEscapeReason)
        assertEquals(listOf("attachment"), withAttachment.fallbackSources)
    }

    @Test
    fun `request tools protocol parses and resolves tools servers domains`() {
        val specs = listOf(coreSpec) + calendarSpecs + pixSpecs
        val args = Json.parseToJsonElement(
            """{"tools":["calendar_create","unknown_tool"],"servers":["pix"],"domains":["calendar"]}"""
        ).jsonObject
        val request = RequestToolsProtocol.parse(args)
        assertEquals(listOf("calendar_create", "unknown_tool"), request.tools)
        assertEquals(listOf("pix"), request.servers)
        assertEquals(listOf("calendar"), request.domains)

        val resolved = RequestToolsProtocol.resolveNames(
            request = request,
            availableSpecs = specs,
            alreadyInjected = setOf("mcp__pix__search_illust"),
        )
        assertEquals(
            listOf(
                "calendar_create",
                "calendar_delete",
                "mcp__pix__get_illust_detail",
            ),
            resolved,
        )
        assertFalse(resolved.contains("mcp__pix__search_illust"))
        assertFalse(resolved.contains("unknown_tool"))
        assertTrue(RequestToolsProtocol.parse(Json.parseToJsonElement("{}").jsonObject).isEmpty)
    }

    @Test
    fun `task fallback and manifest do not double count when both enabled`() {
        val specs = listOf(coreSpec) + calendarSpecs + pixSpecs
        val coreNames = listOf("phone_use")
        // 同轮 router＋清单本应注入的对照基准
        val counterfactualManifest = ToolManifestBuilder.build(ToolInjectionMode.ROUTER, specs, coreNames)
        assertTrue(counterfactualManifest.injected)
        // 实际 fallback 轮已经全量注入，清单为空、不再计清单成本
        val fallbackManifest = ToolManifestBuilder.build(ToolInjectionMode.FULL_ESCAPE, specs, specs.map { it.name })
        assertFalse(fallbackManifest.injected)
        assertEquals(0, fallbackManifest.tokenEst)

        val fullBaseline = 1000
        val coreSchema = 120
        val baseline = ToolFallbackCost.routerWithManifestBaseline(coreSchema, counterfactualManifest)
        assertEquals(coreSchema + counterfactualManifest.tokenEst, baseline)
        val extra = ToolFallbackCost.extraTokens(fullBaseline, baseline)
        assertEquals(fullBaseline - baseline, extra)
        // 对照基准＋增量恰好等于实际全量成本，清单只出现在基准里一次
        assertEquals(fullBaseline, baseline + extra)
    }

    @Test
    fun `cost estimator is versioned and monotonic`() {
        assertEquals("r38.6-cjk1-ascii4-v1", ToolRouterCost.VERSION)
        val short = ToolRouterCost.estimateTokens("你好")
        val longer = ToolRouterCost.estimateTokens("你好，帮我整理这些文件")
        assertTrue(longer > short)
        assertEquals(0, ToolRouterCost.estimateTokens(""))
        assertTrue(RequestToolsProtocol.definitionTokenEst() > 0)
    }

    @Test
    fun `router stats keeps manifest and task fallback cost ledgers separate`() {
        val lines = listOf(
            """{"type":"selection","mode":"router","manifest_injected":true,"manifest_tool_count":10,"manifest_chars":100,"manifest_token_est":50,"injected_schema_token_est":200,"full_baseline_token_est":1000,"estimator_version":"r38.6-cjk1-ascii4-v1"}""",
            """{"type":"selection","mode":"router","manifest_injected":false,"manifest_tool_count":0,"manifest_chars":0,"manifest_token_est":0,"injected_schema_token_est":300,"full_baseline_token_est":400,"estimator_version":"r38.6-cjk1-ascii4-v1"}""",
            """{"type":"selection","mode":"full_escape","full_escape_reason":"task_fallback","fallback_sources":["task_verb"],"manifest_injected":false,"manifest_token_est":0,"full_escape_extra_tokens_est":350,"fallback_baseline_token_est":650,"full_baseline_token_est":1000,"estimator_version":"r38.6-cjk1-ascii4-v1"}""",
            """{"type":"tool_request","added":["calendar_create"],"added_count":1}""",
        ).asSequence()
        val summary = ToolRouterStats.summarize(lines)
        assertEquals(3, summary.totalSelections)
        assertEquals(2, summary.selectionByMode["router"] ?: 0)
        assertEquals(1, summary.fullEscapeByReason["task_fallback"])
        assertEquals(1, summary.manifestInjectedTurns)
        assertEquals(1, summary.manifestEmptyTurns)
        assertEquals(10L, summary.manifestToolCountTotal)
        assertEquals(100L, summary.manifestCharsTotal)
        assertEquals(50L, summary.manifestTokenEstTotal)
        assertEquals(1400L, summary.routerFullBaselineTokenEst)
        assertEquals(500L, summary.routerInjectedTokenEst)
        assertEquals(1, summary.taskFallbackTurns)
        assertEquals(350L, summary.taskFallbackExtraTokenEst)
        assertEquals(850L, summary.routerNetSavingTokenEst)
        assertEquals(setOf("r38.6-cjk1-ascii4-v1"), summary.estimatorVersions)
        assertEquals(1, summary.toolRequestEvents)
        val text = summary.format()
        assertTrue(text.contains("清单注入轮次：1（空清单轮：1）"))
        assertTrue(text.contains("fallback 增量 350 tokens（1 轮）"))
        assertTrue(text.contains("扣除清单成本后的 router 净节省：850 tokens"))
    }
}
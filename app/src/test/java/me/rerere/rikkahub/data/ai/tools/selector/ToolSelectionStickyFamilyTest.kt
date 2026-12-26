package me.rerere.rikkahub.data.ai.tools.selector

import android.content.ContextWrapper
import me.rerere.rikkahub.data.ai.tools.buildMemoryTools
import me.rerere.rikkahub.data.ai.tools.local.LocalToolOption
import me.rerere.rikkahub.data.ai.tools.local.LocalTools
import me.rerere.rikkahub.data.repository.FakeMemoryDAO
import me.rerere.rikkahub.data.repository.MemoryRepository
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** 工具族按应用实际的注册顺序排，名额不够时先放谁由它决定 */
internal val registeredSpecs: List<ToolRoutingSpec> = run {
    val memory = buildMemoryTools(MemoryRepository(FakeMemoryDAO()), "assistant")
    val calendar = LocalTools(stub<ContextWrapper>(), stub(), stub(), stub(), stub(), stub(), stub())
        .getTools(listOf(LocalToolOption.Calendar))
    (memory + calendar).map { BuiltInToolRouting.specByName.getValue(it.name) } +
        BuiltInToolRouting.specs.filter { it.domain !in BuiltInToolRouting.FAMILY_DOMAINS }
}

/** 记忆、日历这类工具族在后续轮次里的粘滞：保住写工具，但不能挤掉当轮命中的工具 */
class ToolSelectionStickyFamilyTest {
    private val specs = registeredSpecs

    private data class Turn(val text: String, val used: List<String> = emptyList())

    private val weather = Turn("明天天气怎么样")

    private fun afterWeather(text: String) = Turn(text, used = listOf("weather"))

    private fun ToolSelectionSessionState.select(id: String, turn: Turn, available: List<ToolRoutingSpec> = specs) =
        select(
            "c",
            ToolSelectionInput(
                userMessageId = id,
                userText = turn.text,
                availableSpecs = available,
                stickyToolNames = turn.used,
                usedToolNames = turn.used.toSet(),
            ),
        )

    /**
     * 跑完一段对话。从第 [from] 句开始涉及这个工具族，之后每一轮都要有 [expected]；
     * 任何一轮都不能丢掉单独说这句话时命中的工具，也不能多出被截断的域（两个域以上会触发自动升档）
     */
    private fun assertKeeps(vararg turns: Turn, from: Int = 0, expected: Set<String> = setOf("memory_write")) {
        val state = ToolSelectionSessionState()
        val conversation = turns.joinToString(" → ") { it.text }
        turns.forEachIndexed { index, turn ->
            val result = state.select("m$index", turn)
            val alone = ToolSelectionSessionState().select("alone", turn)
            val label = "$conversation：${turn.text}"

            assertEquals(label, ToolInjectionMode.ROUTER, result.mode)
            if (index >= from) assertEquals(label, emptySet<String>(), expected - result.selectedNames.toSet())
            val hits = alone.selectedNames - alone.selectedBySource[ToolSelectionSource.STICKY_FAMILY].orEmpty().toSet()
            assertEquals(label, emptyList<String>(), hits - result.selectedNames.toSet())
            assertEquals(label, alone.truncatedDomains, result.truncatedDomains)
        }
    }

    @Test
    fun `memory survives sentences that look like scheduling`() {
        val lookalikes = listOf(
            "它肯定需要一点时间适应新家",
            "它不一定每天这个时间都吃饭",
            "我决定花点时间陪它",
            "它固定在晚上这个时间最闹",
            "大约要多长时间它才能长大",
            "今天要开会，先不聊了",
            "它一般晚上这个时间最闹腾",
        )
        for (text in lookalikes) {
            assertKeeps(Turn("帮我记住：我养了一只猫"), Turn(text), weather, afterWeather("对了，它五岁了"))
        }
    }

    @Test
    fun `memory survives when its first mention also contains calendar words`() {
        for (text in listOf("记住，我每天晚上这个时间要吃药", "记住，我周末不安排工作", "记下：我习惯早上调整计划")) {
            assertKeeps(Turn(text), weather, afterWeather("对了，还不能喝酒"))
        }
    }

    @Test
    fun `memory survives when calendar was hit first`() {
        for (text in listOf("帮我把这个删除掉", "最近时间过得好快", "看看我的日历，明天有什么会议")) {
            assertKeeps(
                Turn(text),
                Turn("记住，我对花生过敏"),
                weather,
                afterWeather("对了，虾也不行"),
                from = 1,
            )
        }
    }

    @Test
    fun `memory survives words that hit both families at once`() {
        // “删除”“修改”两族都有，合起来超过名额，记忆只能放进一部分
        for (text in listOf("帮我把这个删除掉", "修改一下时间")) {
            for (used in listOf(emptyList(), listOf("memory_write"), listOf("weather", "memory_write"))) {
                assertKeeps(Turn("记住，我对花生过敏"), Turn(text, used), afterWeather("对了，虾也不行"))
            }
        }
    }

    @Test
    fun `a recently used memory tool stays when the family does not fit`() {
        for (used in listOf("memory_append", "memory_list")) {
            val result = ToolSelectionSessionState().select("m0", Turn("帮我把这个删除掉", used = listOf(used)))

            assertEquals(used, setOf("memory"), result.truncatedDomains)
            assertTrue(used, result.selectedNames.containsAll(listOf(used, "memory_delete", "memory_write")))
        }
    }

    @Test
    fun `a family is remembered once it was used even without a keyword`() {
        val memoryOpenings = listOf(
            "别忘了我对花生过敏" to "memory_write",
            "Remember I'm allergic to peanuts" to "memory_write",
            "以后叫我老王" to "memory_str_replace",
        )
        for ((text, used) in memoryOpenings) {
            assertKeeps(
                Turn(text),
                Turn("明天天气怎么样", used = listOf(used)),
                afterWeather("放首音乐"),
                Turn("对了，虾也不行", used = listOf("media_control")),
                from = 1,
            )
        }
        assertKeeps(
            Turn("下周三下午三点跟老张吃饭，帮我加上"),
            Turn("明天天气怎么样", used = listOf("calendar_create")),
            afterWeather("放首音乐"),
            Turn("跟老张吃饭那个改成四点", used = listOf("media_control")),
            from = 1,
            expected = setOf("calendar_query", "calendar_create"),
        )
    }

    @Test
    fun `a used family is remembered again after the session state is lost`() {
        // 重启后没有命中记录，只能从历史里用过的工具推导
        for ((used, expected) in listOf("memory_write" to "memory_write", "calendar_create" to "calendar_create")) {
            assertKeeps(
                Turn("明天天气怎么样", used = listOf(used)),
                afterWeather("放首音乐"),
                Turn("对了，它五岁了", used = listOf("media_control")),
                expected = setOf(expected),
            )
        }
    }

    @Test
    fun `a family used earlier in the history is recovered even when the last reply used something else`() {
        val state = ToolSelectionSessionState()

        val result = state.select(
            "c",
            ToolSelectionInput(
                userMessageId = "m0",
                userText = "对了，它五岁了",
                availableSpecs = specs,
                stickyToolNames = listOf("weather"),
                usedToolNames = setOf("memory_write", "weather"),
            ),
        )

        assertTrue("memory_write" in result.selectedNames)
    }

    @Test
    fun `the family used last gets the only spare slot`() {
        val others = specs.filter { it.domain !in BuiltInToolRouting.FAMILY_DOMAINS && !it.core }
            .map { it.name }
            .take(7)
        val state = ToolSelectionSessionState()
        state.select("m0", Turn("帮我记住：我养了一只猫"))

        val result = state.select("m1", Turn("好的", used = others + "calendar_update"))

        assertEquals(listOf("calendar_update"), result.selectedBySource[ToolSelectionSource.STICKY_FAMILY])
    }

    @Test
    fun `using the resident memory search does not hold slots for the rest of memory`() {
        val state = ToolSelectionSessionState()
        state.select("m0", Turn("明天天气怎么样", used = listOf("memory_search")))

        val result = state.select("m1", afterWeather("放首音乐"))

        assertEquals(emptyList<String>(), result.selectedBySource[ToolSelectionSource.STICKY_FAMILY].orEmpty())
    }

    @Test
    fun `the first two non resident tools of each family read and write`() {
        // 沿用上一轮清单时只保证每族的前两个，换了注册顺序就可能只剩读工具
        fun firstTwo(domain: String) = specs.filter { it.domain == domain && !it.core }.map { it.name }.take(2)

        assertEquals(listOf("memory_read", "memory_write"), firstTwo("memory"))
        assertEquals(listOf("calendar_query", "calendar_create"), firstTwo("calendar"))
    }

    @Test
    fun `filling spare slots is not counted as expanding the family`() {
        val state = ToolSelectionSessionState()
        assertEquals(setOf("memory"), state.select("m0", Turn("帮我记住：我养了一只猫")).expandedFamilies)

        val result = state.select("m1", weather)

        assertTrue("memory_write" in result.selectedNames)
        assertEquals(emptySet<String>(), result.expandedFamilies)
    }

    @Test
    fun `memory mentioned while every tool is injected is still remembered`() {
        val state = ToolSelectionSessionState()
        state.select("m0", Turn("你好呀"))
        state.recordTurnOutcome("c", "m0", ToolInjectionMode.ROUTER, missCounted = false, truncatedDomainCount = 2)
        val texts = listOf("帮我记住：我养了一只猫", "好的", "嗯嗯")
        texts.forEachIndexed { index, text ->
            val result = state.select("full$index", Turn(text))
            assertEquals(FullEscapeReason.ESCALATION, result.fullEscapeReason)
        }

        val back = state.select("m1", Turn("对了，它五岁了"))

        assertEquals(ToolInjectionMode.ROUTER, back.mode)
        assertTrue("memory_write" in back.selectedNames)
    }

    @Test
    fun `memory survives rewording and unrelated topics`() {
        assertKeeps(
            Turn("帮我记住：我养了一只猫"),
            Turn("它叫咪咪，三岁了"),
            Turn("放首音乐"),
            Turn("看看通知"),
            weather,
            afterWeather("帮我画一张猫的图片"),
            Turn("查一下资料，打开网页看看"),
            Turn("把手机亮度调低，再看看通知"),
            Turn("对了，它还特别怕打雷"),
        )
    }

    @Test
    fun `injecting every tool does not count as hitting a family`() {
        val state = ToolSelectionSessionState()
        val fallback = state.select("m0", Turn("整理一下"))
        assertEquals(FullEscapeReason.TASK_FALLBACK, fallback.fullEscapeReason)

        val next = state.select("m1", Turn("你好呀"))
        assertEquals(BuiltInToolRouting.CORE_TOOL_NAMES.toSet(), next.selectedNames.toSet())
    }

    @Test
    fun `families share the spare slots`() {
        val calendar = Turn("看看我的日历，明天有什么会议")
        val memory = Turn("帮我记住：我养了一只猫")
        // 三个、四个命中，剩五个、四个名额
        val hits = listOf("明天天气怎么样，放首音乐，看看通知", "明天天气怎么样，放首音乐，看看通知，画一张图")
        for (opening in listOf(listOf(memory, calendar), listOf(calendar, memory))) {
            for (text in hits) {
                val state = ToolSelectionSessionState()
                opening.forEachIndexed { index, turn -> state.select("m$index", turn) }

                val result = state.select("next", Turn(text))

                val names = result.selectedNames
                assertTrue(text, names.containsAll(listOf("memory_read", "memory_write")))
                assertTrue(text, names.containsAll(listOf("calendar_query", "calendar_create")))
            }
        }
    }

    @Test
    fun `however many memory tools were used the current hits come first`() {
        val used = listOf(
            "memory_write", "memory_str_replace", "memory_append", "memory_delete", "memory_read", "memory_list",
        )
        for (count in listOf(1, 4, 5, 6)) {
            val state = ToolSelectionSessionState()
            state.select("m0", Turn("帮我整理一下记忆，重复的合并掉"))

            val result = state.select("m1", Turn("把明天的会议取消掉，再看看天气", used.take(count)))

            val hits = listOf("calendar_create", "calendar_delete", "calendar_query", "calendar_update", "weather")
            assertEquals("used=$count", emptyList<String>(), hits - result.selectedNames.toSet())
            // 剩下三个名额先给最近实际用过的
            assertTrue("used=$count", result.selectedNames.containsAll(used.take(count.coerceAtMost(3))))
            assertEquals("used=$count", emptySet<String>(), result.truncatedDomains)
        }
    }

    @Test
    fun `a used calendar tool stays while the user keeps talking about it`() {
        val state = ToolSelectionSessionState()
        state.select("m0", Turn("看看我的日历，明天有什么会议"))

        for ((index, text) in listOf("好，改到三点", "嗯，就这样").withIndex()) {
            val result = state.select("m${index + 1}", Turn(text, used = listOf("calendar_update")))
            assertTrue(text, "calendar_update" in result.selectedNames)
        }
    }

    @Test
    fun `mcp fillers that find no spare slot do not trigger escalation`() {
        // 两个 server 各三个没有关键词的工具：没有工具族占名额时全都放得下
        val fillers = listOf("x", "y").flatMap { server ->
            (1..3).map { index ->
                ToolRoutingSpec(
                    name = "mcp__${server}__$index",
                    domain = "mcp:$server",
                    isMcp = true,
                    serverName = server,
                    zeroCandidateFallback = true,
                )
            }
        }
        val state = ToolSelectionSessionState()
        state.select("m0", Turn("帮我记住：我养了一只猫"), specs + fillers)

        val result = state.select("m1", Turn("它叫咪咪，三岁了"), specs + fillers)

        assertTrue("memory_write" in result.selectedNames)
        assertEquals(emptySet<String>(), result.truncatedDomains)
    }
}

// 只为跑到注册工具的代码，构造参数一个都不会真的用到
private inline fun <reified T> stub(): T {
    val unsafe = Class.forName("sun.misc.Unsafe")
    val instance = unsafe.getDeclaredField("theUnsafe").apply { isAccessible = true }.get(null)
    return unsafe.getMethod("allocateInstance", Class::class.java).invoke(instance, T::class.java) as T
}

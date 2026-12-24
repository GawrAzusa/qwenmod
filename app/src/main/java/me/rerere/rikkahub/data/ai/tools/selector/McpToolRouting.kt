package me.rerere.rikkahub.data.ai.tools.selector

/**
 * R38：MCP 工具在运行时注册候选词和细分域（第一层）。
 *
 * 候选词来源链：①工具名拆词 ②server 名 ③描述首句 ④双语场景词表 ⑤细分域标签。
 * pix 不再整个 server 算一个域：按“发现/详情/下载/用户/其他”拆分，每域单独受配额约束。
 */
object McpToolRouting {
    private val stopWords = setOf(
        "get", "set", "list", "all", "the", "and", "for", "from", "with", "this", "that",
        "tool", "api", "mcp", "use", "run", "new", "old", "my", "to", "of", "in", "on",
    )

    fun fullToolName(serverName: String, rawToolName: String): String = "mcp__${serverName}__${rawToolName}"

    fun createSpec(serverName: String, rawToolName: String, description: String?): ToolRoutingSpec {
        val fullName = fullToolName(serverName, rawToolName)
        val server = serverName.lowercase()
        val raw = rawToolName.lowercase()
        val scene = sceneKeywords(server, raw)
        val nameWords = splitWords(rawToolName)
            .filter { it.length >= 3 && it !in stopWords }
            .map { ToolKeyword(it, 2) }
        val serverWords = splitWords(serverName)
            .filter { it.length >= 3 && it !in stopWords && it != server }
            .map { ToolKeyword(it, 2) }
        val descriptionWords = descriptionFirstSentence(description)
            .map { ToolKeyword(it, 1) }

        val keywords = (scene + nameWords + serverWords + descriptionWords)
            .distinctBy { it.text.lowercase() }

        val subDomain = when {
            server == "pix" -> pixSubDomain(raw)
            server == "so" -> "网页"
            server == "wiki" -> "百科"
            server == "bendi" -> "本地"
            else -> null
        }
        val quotaGroup = when {
            server == "pix" -> "mcp:$server/sub:$subDomain"
            else -> "mcp:$server"
        }
        val tags = buildSet {
            add("server:$server")
            add("mcp")
            if (subDomain != null) add("sub:$subDomain")
        }
        return ToolRoutingSpec(
            name = fullName,
            domain = "mcp:$server",
            quotaGroup = quotaGroup,
            keywords = keywords,
            tags = tags,
            isMcp = true,
            serverName = serverName,
            subDomain = subDomain,
            zeroCandidateFallback = keywords.isEmpty(),
        )
    }

    /** pix 细分域：发现 / 详情 / 下载 / 用户 / 其他。 */
    internal fun pixSubDomain(rawNameLower: String): String {
        val n = rawNameLower
        return when {
            n.contains("download") || n.contains("save") || n.contains("image_url") || n.contains("url") ||
                n.contains("setting") || n.contains("manage") -> "下载"
            n.contains("user") || n.contains("author") || n.contains("artist") || n.contains("profile") ||
                n.contains("following") || n.contains("bookmark") -> "用户"
            n.contains("detail") || n.contains("info") || n.contains("comment") ||
                n.contains("related") -> "详情"
            n.contains("search") || n.contains("rank") || n.contains("recommend") || n.contains("trend") ||
                n.contains("tag") || n.contains("next") || n.contains("follow") || n.contains("discover") -> "发现"
            else -> "其他"
        }
    }

    private fun sceneKeywords(server: String, raw: String): List<ToolKeyword> {
        val result = mutableListOf<ToolKeyword>()
        fun add(weight: Int, vararg words: String) {
            words.forEach { word ->
                if (word.length >= 2) result += ToolKeyword(word, weight)
            }
        }
        when (server) {
            "pix" -> {
                // R38.7.1 #3：中文场景词 + 英文场景词同表维护
                // R38.7.2 回放补漏：user search 不再误吃插画搜索词；书签/相关/下载设置补具体场景词。
                if ((raw.contains("search") || raw.contains("query") || raw.contains("find")) && !raw.contains("user")) {
                    add(4, "插画", "绘图", "画一张", "生成插画", "找图", "搜图", "二次元", "pixiv")
                    add(4, "illustration", "illustrations", "anime", "find illustration", "search illustrations", "search anime")
                    add(2, "图片", "画作", "作品", "drawing", "artwork")
                }
                if (raw.contains("user") && (raw.contains("search") || raw.contains("query") || raw.contains("find"))) {
                    add(4, "搜索用户", "搜用户", "找画师", "搜索画师", "用户搜索", "搜作者")
                    add(4, "search user", "find artist", "search artist", "user search")
                }
                if (raw.contains("bookmark")) {
                    add(4, "收藏", "收藏夹", "书签", "我的收藏", "保存的作品")
                    add(4, "bookmarks", "user bookmarks", "saved works", "favorites")
                }
                if (raw.contains("rank") || raw.contains("hot")) {
                    add(4, "排行榜", "榜单", "排名", "热门")
                    add(4, "ranking", "rankings", "leaderboard", "top illustrations", "trending")
                }
                if (raw.contains("recommend")) {
                    add(4, "推荐", "推图", "发现", "随便来张")
                    add(4, "recommend", "recommendation", "recommendations", "discover illustrations")
                }
                if (raw.contains("trend") || raw.contains("tag")) {
                    add(4, "标签", "热搜", "热门标签", "趋势")
                    add(4, "trending tags", "popular tags", "tags", "trending topics")
                }
                if (raw.contains("detail") || raw.contains("info")) {
                    add(4, "详情", "作品详情", "插画信息")
                    add(4, "illustration details", "illust details", "artwork details", "illust info")
                }
                if (raw.contains("related")) {
                    add(4, "相关作品", "相似作品", "相关插画", "相似插画", "类似作品", "相似", "类似")
                    add(4, "related illustrations", "similar illustrations", "related artworks", "similar works")
                }
                if (raw.contains("download") || raw.contains("save")) {
                    add(4, "下载", "保存图片", "保存到本地")
                    add(4, "download illustration", "download image", "save image", "save to gallery")
                }
                if (raw.contains("manage") || raw.contains("task")) {
                    add(4, "下载任务", "管理下载", "下载列表", "任务管理", "下载进度")
                    add(4, "download tasks", "manage downloads", "download queue", "task list")
                }
                if (raw.contains("setting")) {
                    add(4, "下载设置", "更新设置", "修改设置", "下载选项", "下载配置", "保存路径")
                    add(4, "download settings", "update settings", "change settings", "save path")
                }
                if (raw.contains("comment")) {
                    add(3, "评论", "评论区")
                    add(3, "comments", "comment section")
                }
                if (raw.contains("user") || raw.contains("author") || raw.contains("artist") || raw.contains("profile")) {
                    add(4, "作者", "画师", "用户信息", "主页")
                    add(4, "artist info", "artist profile", "author profile", "user profile", "illustrator")
                }
                if (raw.contains("follow")) {
                    add(3, "关注", "画师动态", "关注列表")
                    add(3, "following", "followed artists", "artist updates")
                }
                if (raw.contains("next")) {
                    add(4, "下一页", "翻页", "更多")
                    add(4, "next page", "load more", "more results")
                }
                if (raw.contains("illust") && raw.contains("url")) {
                    add(3, "原图", "图片链接")
                    add(3, "original image", "image url")
                }
            }
            "so" -> {
                if (raw.contains("search")) {
                    add(4, "网页搜索", "联网搜索", "搜索网页", "搜一下", "查资料")
                    add(4, "web search", "search web", "search online", "look up online", "search the web")
                }
                if (raw.contains("fetch") || raw.contains("crawl") || raw.contains("read") || raw.contains("page")) {
                    add(4, "打开网页", "读取网页", "网页内容", "抓取网页")
                    add(4, "open webpage", "read webpage", "fetch page", "scrape page", "page content")
                }
                if (raw.contains("news")) {
                    add(4, "新闻", "最新消息", "资讯")
                    add(4, "latest news", "news", "current events")
                }
                if (raw.contains("exec") || raw.contains("run") || raw.contains("code")) {
                    add(4, "执行代码", "运行代码", "执行命令", "运行脚本", "沙盒执行", "沙盒运行", "沙盒")
                    add(4, "execute code", "run code", "execute command", "run script", "sandbox")
                }
                if (raw.contains("ask") || raw.contains("question")) {
                    add(4, "提问", "问一下", "问答", "知识问答", "联网问答", "问问题")
                    add(4, "ask question", "ask ai", "question answering", "answer question")
                }
                add(1, "网页", "搜索", "webpage", "search")
            }
            "wiki" -> {
                if (raw.contains("search")) {
                    add(4, "搜索百科", "维基搜索", "百科搜索")
                    add(4, "search wiki", "search wikipedia", "wiki search")
                }
                if (raw.contains("bgm") || raw.contains("bangumi")) {
                    add(4, "番剧", "动画", "新番", "番剧搜索", "番剧详情", "动画详情", "番剧信息")
                    add(4, "bangumi", "anime", "anime detail", "anime info")
                }
                if (raw.contains("page")) {
                    add(3, "页面", "词条页面", "维基页面", "百科页面")
                    add(3, "wiki page", "article page", "encyclopedia page")
                }
                add(3, "维基", "百科", "词条", "查资料")
                add(3, "wikipedia", "wiki", "encyclopedia", "wiki article")
                add(1, "资料", "知识", "knowledge")
            }
            "bendi" -> {
                if ((raw.contains("search") || raw.contains("place") || raw.contains("poi")) &&
                    !raw.contains("jf") && !raw.contains("anime")
                ) {
                    add(4, "搜索地点", "找地方", "附近", "地点", "位置")
                    add(4, "search place", "find place", "nearby", "location", "places near me")
                }
                if (raw.contains("route") || raw.contains("nav") || raw.contains("direction")) {
                    add(4, "导航", "路线", "怎么走", "距离")
                    add(4, "navigation", "route", "directions", "how to get there", "distance")
                }
                if (raw.contains("weather")) {
                    add(4, "天气", "气温", "下雨")
                    add(4, "weather", "temperature", "weather forecast")
                }
                if (raw.contains("anime")) {
                    add(4, "番剧", "动漫", "动画", "看番", "新番", "番剧搜索", "番剧详情", "番剧播放")
                    add(4, "anime", "anime search", "anime detail", "play anime")
                }
                if (raw.contains("calculate") || raw.contains("calc")) {
                    add(4, "计算", "算一下", "计算器", "数学计算", "算式", "方程")
                    add(4, "calculate", "calculation", "math expression", "equation")
                }
                if (raw.contains("jf")) {
                    add(3, "jf", "jf搜索", "jf查询")
                    add(3, "jf search", "jf query")
                }
                if (raw.contains("n100") || raw.contains("health")) {
                    add(4, "n100", "n100健康", "软路由", "路由状态", "健康状态", "设备健康", "负载", "温度")
                    add(4, "n100 health", "router health", "device health", "temperature", "load")
                }
                if (raw.contains("view") || raw.contains("image")) {
                    add(4, "查看图片", "看图", "预览图片", "图片预览", "图片详情", "打开图片", "预览", "这张图")
                    add(4, "view image", "show image", "preview image", "image detail")
                }
                add(2, "本地", "地图", "local", "map")
            }
            else -> {
                // 未知 server 不硬写场景词，交给工具名拆词、server 名和描述首句。
            }
        }
        return result
    }

    /** 工具名拆蛇形/驼峰：`getIllustDetail` / `get_illust_detail` -> [get, illust, detail]。 */
    internal fun splitWords(name: String): List<String> {
        val out = mutableListOf<String>()
        val current = StringBuilder()
        fun flush() {
            if (current.isNotEmpty()) {
                out += current.toString().lowercase()
                current.clear()
            }
        }
        var prevLower = false
        for (ch in name) {
            val isLetterOrDigit = ch.isLetterOrDigit()
            if (!isLetterOrDigit) {
                flush()
                prevLower = false
                continue
            }
            if (ch.isUpperCase() && prevLower) flush()
            current.append(ch)
            prevLower = ch.isLowerCase() || ch.isDigit()
        }
        flush()
        return out
    }

    /** 描述首句抽候选词：只取首句；中文整句过长时不硬塞，避免生成无意义长词。 */
    internal fun descriptionFirstSentence(description: String?): List<String> {
        if (description.isNullOrBlank()) return emptyList()
        val first = description.trim()
            .split('\n', '。', '.', '!', '！', '?', '？', ';', '；')
            .firstOrNull { it.isNotBlank() }
            ?.trim()
            ?: return emptyList()
        if (first.length in 2..24) return listOf(first)
        return first.split(' ', ',', '，', '、', ':', '：', '(', ')', '（', '）', '/')
            .map { it.trim() }
            .filter { it.length in 2..16 }
            .take(6)
    }
}
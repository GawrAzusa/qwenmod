package me.rerere.rikkahub.data.ai.tools.selector

/**
 * R38.7.2 回放语料。
 *
 * 口径：实测注入面 76 工具（内置 48 = 静态 49 去掉当时未启用的 conversation_read，MCP 28）。
 * 每个工具 4 条：前 3 条基础盘（76×3=228），第 4 条 holdout（76 条，逐工具至少 1 条）。
 * 总 304 条，holdout 恰为 1/4；按配额域计，每域 holdout 也恰为 1/4 且总样本 ≥3。
 */
enum class ReplaySplit { BASE, HOLDOUT }

data class ReplayCase(
    val id: String,
    val tool: String,
    val group: String,
    val split: ReplaySplit,
    val text: String,
)

object ToolRouterReplayFixtures {
    /** 历史事件中真实出现过的 28 个 MCP 工具；描述取短句，避免额外长词污染候选。 */
    val mcpSpecs: List<ToolRoutingSpec> = listOf(
        McpToolRouting.createSpec("pix", "search_illust", "Search illustrations"),
        McpToolRouting.createSpec("pix", "get_illust_ranking", "Get illustration ranking"),
        McpToolRouting.createSpec("pix", "get_illust_recommended", "Get recommended illustrations"),
        McpToolRouting.createSpec("pix", "get_trending_tags", "Get trending tags"),
        McpToolRouting.createSpec("pix", "get_follow_illusts", "Get followed illusts"),
        McpToolRouting.createSpec("pix", "next_page", "Get next page"),
        McpToolRouting.createSpec("pix", "get_illust_detail", "Get illustration detail"),
        McpToolRouting.createSpec("pix", "get_illust_related", "Get related illustrations"),
        McpToolRouting.createSpec("pix", "download", "Download illustration"),
        McpToolRouting.createSpec("pix", "manage_download_tasks", "Manage download tasks"),
        McpToolRouting.createSpec("pix", "update_setting", "Update settings"),
        McpToolRouting.createSpec("pix", "search_user", "Search user"),
        McpToolRouting.createSpec("pix", "get_user_bookmarks", "Get user bookmarks"),
        McpToolRouting.createSpec("pix", "get_user_following", "Get user following"),
        McpToolRouting.createSpec("bendi", "anime_search", "Search anime"),
        McpToolRouting.createSpec("bendi", "anime_detail", "Get anime detail"),
        McpToolRouting.createSpec("bendi", "anime_play", "Play anime"),
        McpToolRouting.createSpec("bendi", "calculate", "Calculate expression"),
        McpToolRouting.createSpec("bendi", "jf_search", "Search jf"),
        McpToolRouting.createSpec("bendi", "n100_health", "Check n100 health"),
        McpToolRouting.createSpec("bendi", "view_image", "View image"),
        McpToolRouting.createSpec("wiki", "wiki_search", "Search wiki"),
        McpToolRouting.createSpec("wiki", "wiki_page", "Read wiki page"),
        McpToolRouting.createSpec("wiki", "bgm_search", "Search bangumi"),
        McpToolRouting.createSpec("wiki", "bgm_detail", "Get bangumi detail"),
        McpToolRouting.createSpec("so", "search", "Search web"),
        McpToolRouting.createSpec("so", "exec", "Execute code"),
        McpToolRouting.createSpec("so", "ask", "Ask question"),
    )

    val availableSpecs: List<ToolRoutingSpec> = BuiltInToolRouting.specs
        .filter { it.name != "conversation_read" } + mcpSpecs

    val availableByName: Map<String, ToolRoutingSpec> = availableSpecs.associateBy { it.name }

    val mcpServerNames: Set<String> = setOf("pix", "bendi", "wiki", "so")

    private val corpusByTool: Map<String, List<String>> = linkedMapOf(
        // ---- core 12 席：消息不带任务动词，避免把 core 样本误触发 task_fallback ----
        "phone_use" to listOf(
            "帮我在手机上点开微信",
            "你控制手机打开设置界面",
            "自动点击屏幕上的确认按钮",
            "用手机帮我操作一下这个应用",
        ),
        "virtual_screen" to listOf(
            "看看虚拟屏幕的布局",
            "读取屏幕上的界面元素",
            "在虚拟屏里点一下返回",
            "帮我滑动屏幕切换页面",
        ),
        "memory_search" to listOf(
            "还记得我之前说过的地址吗",
            "你记得我上次提过的书吗",
            "回忆一下我之前说过的偏好",
            "从记忆里找找我以前说过的事",
        ),
        "search_web" to listOf(
            "今天有什么最新消息",
            "帮我上网查一下这个问题",
            "联网查一下这个产品的口碑",
            "帮我看看官网网站的最新消息",
        ),
        "alarm_reminder" to listOf(
            "明早七点叫我起床",
            "十分钟后提醒我吃水果",
            "定个闹钟八点响",
            "到点提醒我关火",
        ),
        "schedule_self_wake" to listOf(
            "这件事明天再问问我进展怎么样",
            "稍后主动找我聊一下状态",
            "晚点你记得主动联系我",
            "以后再说，到时候你主动来找我",
        ),
        "get_device_info" to listOf(
            "手机型号和系统版本是什么",
            "现在电池电量还剩多少",
            "内存占用和存储空间够吗",
            "应用版本是多少，顺便看看当前版本",
        ),
        "workspace_read_file" to listOf(
            "文件里写的端口是多少",
            "帮我看看 config.json 文件内容",
            "读一下那个说明文件的开头",
            "工作区文件里有没有部署说明",
        ),
        "workspace_search_notes" to listOf(
            "笔记库里哪篇提到了周会纪要",
            "看看知识库里有没有带 #todo 标签的笔记",
            "帮我翻一下 Obsidian 里的读书笔记",
            "哪篇 markdown 笔记里写过咖啡配方",
        ),
        "workspace_write_file" to listOf(
            "把「ok」记到 notes 文件里",
            "帮我把这段文字放到 notes.md",
            "这个 notes 文件还空着，我想填点东西",
            "等会儿把结果写到 notes 文件里",
        ),
        "workspace_edit_file" to listOf(
            "代码里的端口要改成 8080",
            "把文件里第三行的拼写改一下",
            "这段代码的第 12 行好像有笔误",
            "文件里这个函数名想换成更清楚的",
        ),
        "workspace_shell" to listOf(
            "项目现在跑得起来吗",
            "刚才那个编译过了没",
            "在终端里看看目录结构",
            "bash 脚本里这个变量没生效",
        ),
        "workspace_shell_output" to listOf(
            "刚才那个后台任务跑到哪了",
            "帮我看看命令输出有没有报错",
            "那个后台输出现在刷到第几行了",
            "上一个命令的输出在哪里看",
        ),
        "workspace_shell_kill" to listOf(
            "后台那个进程还在跑，停掉它",
            "把刚才启动的进程结束一下",
            "不用继续跑了，把那个进程停掉",
            "那个任务跑了太久，想终止它",
        ),

        // ---- 内置非 core：31 个 ----
        "eval_javascript" to listOf(
            "用 JavaScript 算一下 12 乘 8",
            "运行js代码帮我算这个数",
            "执行脚本计算一下总额",
            "帮我执行js计算复利",
        ),
        "get_time_info" to listOf(
            "现在几点了",
            "今天几号，星期几",
            "当前时间是多少",
            "现在时间是多少",
        ),
        "clipboard_tool" to listOf(
            "剪贴板里现在是什么",
            "帮我读取剪贴板内容",
            "刚才复制到剪贴板的东西是什么",
            "把这段文字复制到剪贴板",
        ),
        "text_to_speech" to listOf(
            "把这段话朗读出来",
            "读给我听一下",
            "用语音播报这条消息",
            "把结果念出来",
        ),
        "ask_user" to listOf(
            "先问问我再决定，给我选项",
            "让我选一下方案",
            "你先让我确认一下",
            "给我选项，让我选一下",
        ),
        "get_screen_time" to listOf(
            "今天玩手机用了多久",
            "看看屏幕使用时间",
            "今天手机使用统计是多少",
            "我用了多久手机",
        ),
        "calendar_query" to listOf(
            "查一下明天的日程",
            "看看日历上今天有什么安排",
            "明天有没有空",
            "帮我看看日历安排",
        ),
        "calendar_create" to listOf(
            "新建日程：明天下午三点开会",
            "帮我创建日程周五聚餐",
            "在日历上添加日程周六看电影",
            "约个时间下周二谈事",
        ),
        "calendar_update" to listOf(
            "把明天的日程改到下午四点",
            "修改日程的时间",
            "把会议推迟到周五",
            "改日程，把时间调整一下",
        ),
        "calendar_delete" to listOf(
            "取消日程：明天下午的会",
            "删除日程里的周六聚餐",
            "把明天的会议取消掉",
            "删除会议提醒",
        ),
        "chart_display" to listOf(
            "把这些数据画成柱状图",
            "生成一个折线图看趋势",
            "做一个饼图展示比例",
            "把结果做可视化图表",
        ),
        "show_card" to listOf(
            "把今天的天气做成卡片展示",
            "用卡片总结一下今天的日程",
            "把手机设备状态生成一张卡片",
            "把早安简报做成卡片消息",
        ),
        "system_settings" to listOf(
            "打开系统设置把亮度调低",
            "帮我打开设置调整亮度",
            "把飞行模式打开",
            "看看wifi开关状态",
        ),
        "notifications" to listOf(
            "看看通知栏有什么新消息",
            "读取一下通知消息",
            "有哪些通知",
            "帮我查看通知栏",
        ),
        "media_control" to listOf(
            "播放音乐",
            "暂停音乐吧",
            "切到下一首歌",
            "继续播放刚才的歌",
        ),
        "search_files" to listOf(
            "帮我找一下相册里的照片",
            "搜索文件里的合同",
            "找找之前截的屏幕截图",
            "在相册里搜索图片",
        ),
        "generate_image" to listOf(
            "帮我画一张海边日落",
            "生成一张赛博朋克风格的图片",
            "画个可爱的猫咪插画",
            "根据这段描述生成插画",
        ),
        "weather" to listOf(
            "明天天气怎么样",
            "今天气温多少度",
            "会不会下雨",
            "看看空气质量",
        ),
        "shizuku_shell" to listOf(
            "用 shizuku 执行系统命令",
            "用 adb 查看手机信息",
            "帮我执行 root 命令",
            "跑一下 dumpsys 看窗口",
        ),
        "screen_peek" to listOf(
            "看看屏幕上现在是什么",
            "截图看看当前画面",
            "看一眼屏幕上的内容",
            "屏幕内容是什么",
        ),
        "skill_manager" to listOf(
            "帮我安装技能",
            "看看技能列表",
            "创建一个新技能",
            "删除技能里的旧条目",
        ),
        "send_voice_message" to listOf(
            "用语音消息回复我",
            "发语音告诉你答案",
            "给我发条语音回复",
            "用语音回答这个问题",
        ),
        "memory_read" to listOf(
            "读取一下记忆内容",
            "打开记忆看看",
            "读记忆里保存的地址",
            "看看记忆文件里记了什么",
        ),
        "memory_list" to listOf(
            "列出所有记忆",
            "记忆列表给我看看",
            "看看有哪些记忆",
            "把记忆都列出来",
        ),
        "memory_write" to listOf(
            "记住这个：我周五要交稿",
            "帮我记住我喜欢喝无糖奶茶",
            "帮我记录到记忆里",
            "把这条偏好保存到记忆",
        ),
        "memory_append" to listOf(
            "往记忆里追加一条信息",
            "帮我补充记忆里的内容",
            "追加到记忆里",
            "添加一条新记忆",
        ),
        "memory_str_replace" to listOf(
            "修改一下记忆里的地址",
            "更新记忆里的手机号",
            "把记忆里的旧信息替换掉",
            "更正记忆里写错的生日",
        ),
        "memory_delete" to listOf(
            "删除这条记忆",
            "忘掉这件事",
            "清除记忆里的旧内容",
            "忘记这件事吧",
        ),
        "scrape_web" to listOf(
            "打开网页看看里面的内容",
            "读取网页内容",
            "帮我抓取网页正文",
            "这个链接里的内容是什么",
        ),
        "web_browser" to listOf(
            "用内置浏览器打开这个网站看看结构",
            "在网页浏览器里点击登录按钮并看看快照",
            "帮我在网页上填写表单提交查询",
            "用浏览器打开页面往下滚动看看详情",
        ),
        "nutrition_health" to listOf(
            "帮我把这顿午饭记进饮食记录，大概六百千卡",
            "看看今天摄入了多少卡路里和蛋白质",
            "记录这顿饭的膳食营养：鸡胸肉沙拉和牛奶",
            "导出我这周的营养汇总和热量记录",
        ),
        "recent_chats" to listOf(
            "看看最近的聊天记录",
            "我们上次聊了什么内容",
            "翻一下之前的对话",
            "最近聊过的历史会话在哪",
        ),
        "conversation_search" to listOf(
            "在聊天记录里搜索合同",
            "帮我查找聊天里的地址",
            "搜索对话里提到的生日",
            "翻聊天记录找那条消息",
        ),
        "use_skill" to listOf(
            "用技能帮我写一段自我介绍",
            "加载技能来做这份表格",
            "调用技能处理这个任务",
            "使用技能回复我",
        ),

        // ---- MCP 28 个 ----
        "mcp__pix__search_illust" to listOf(
            "画一张二次元猫娘插画",
            "搜索几张 pixiv 上的插画",
            "找图：夜晚的城市插画",
            "帮我搜图，找几张动漫风格的作品",
        ),
        "mcp__pix__get_illust_ranking" to listOf(
            "二次元插画排行榜",
            "现在排名前十的热门插画",
            "看一下插画热门榜单",
            "这周插画人气排名",
        ),
        "mcp__pix__get_illust_recommended" to listOf(
            "推荐几张好看的插画",
            "给我推图，来点二次元作品",
            "随便来张美少女插画",
            "发现一些有趣的插画作品",
        ),
        "mcp__pix__get_trending_tags" to listOf(
            "看看现在的热门标签",
            "最近有什么趋势标签",
            "热门标签榜有哪些",
            "查一下当下的热搜标签",
        ),
        "mcp__pix__get_follow_illusts" to listOf(
            "看看我关注的画师动态",
            "我关注列表里更新了什么",
            "最近关注的画师发了哪些新图",
            "看看关注的人最近更新",
        ),
        "mcp__pix__next_page" to listOf(
            "看下一页的插画",
            "翻页看看更多结果",
            "加载下一页",
            "继续翻页，看后面的内容",
        ),
        "mcp__pix__get_illust_detail" to listOf(
            "看看这张插画的详情",
            "查看作品详情",
            "读一下这条插画信息",
            "点开看看插画详情",
        ),
        "mcp__pix__get_illust_related" to listOf(
            "找找和这张插画相似的作品",
            "看看这幅画的相似推荐",
            "有没有和它类似的作品",
            "这张图的相关插画有哪些",
        ),
        "mcp__pix__download" to listOf(
            "把这张插画下载下来",
            "保存图片到本地相册",
            "下载这张原图的图片链接",
            "把喜欢的插画下载保存到本地",
        ),
        "mcp__pix__manage_download_tasks" to listOf(
            "查看下载任务进度",
            "管理一下下载任务列表",
            "刚才的下载任务完成了吗",
            "暂停并删除下载任务",
        ),
        "mcp__pix__update_setting" to listOf(
            "修改下载设置里的保存目录",
            "更新一下下载设置",
            "调整下载选项和保存路径",
            "把下载配置改成只保存原图",
        ),
        "mcp__pix__search_user" to listOf(
            "搜索一个 pixiv 画师",
            "找一位叫某某的画师",
            "搜索用户：喜欢画猫的作者",
            "查一下这个作者的主页",
        ),
        "mcp__pix__get_user_bookmarks" to listOf(
            "看看我的收藏夹",
            "我收藏了哪些作品",
            "打开用户书签列表",
            "查一下我之前保存收藏的插画",
        ),
        "mcp__pix__get_user_following" to listOf(
            "看看我关注了哪些画师",
            "我的关注列表里有哪些人",
            "查一下我关注的用户",
            "列出我关注的所有画师",
        ),
        "mcp__bendi__anime_search" to listOf(
            "搜索一部番剧",
            "帮我找部好看的动画",
            "搜一下这个动漫",
            "有没有好看的番剧推荐",
        ),
        "mcp__bendi__anime_detail" to listOf(
            "查看这部番剧的详情",
            "这部动画的信息是什么",
            "介绍下这个动漫的详细资料",
            "看看番剧页面讲了什么",
        ),
        "mcp__bendi__anime_play" to listOf(
            "播放这部番剧",
            "我想在线看番",
            "打开 anime 播放",
            "继续播放上次没看完的动画",
        ),
        "mcp__bendi__calculate" to listOf(
            "帮我计算 23 乘 47",
            "算一下这个数学表达式",
            "用计算器算这个方程",
            "计算 18 的平方",
        ),
        "mcp__bendi__jf_search" to listOf(
            "search jf records",
            "jf search page",
            "please search jf logs",
            "search jf entries",
        ),
        "mcp__bendi__n100_health" to listOf(
            "看看 n100 的健康状态",
            "N100 软路由现在温度多少",
            "检查一下 n100 的负载",
            "n100 运行正常吗",
        ),
        "mcp__bendi__view_image" to listOf(
            "帮我打开图片看看",
            "图片预览一下",
            "查看图片里的内容",
            "看看这张图片的详情",
        ),
        "mcp__wiki__wiki_search" to listOf(
            "搜索百科里的人工智能",
            "帮我做一次维基搜索",
            "在百科搜索这个人物",
            "百科搜索这个关键词",
        ),
        "mcp__wiki__wiki_page" to listOf(
            "读一下这个维基百科词条",
            "打开百科页面看看内容",
            "看看这个词条讲了什么",
            "读维基页面上的资料",
        ),
        "mcp__wiki__bgm_search" to listOf(
            "在维基百科搜番剧",
            "搜索百科里的番剧条目",
            "帮我查一下番剧的百科资料",
            "搜一下动画的维基词条",
        ),
        "mcp__wiki__bgm_detail" to listOf(
            "查看这部番剧的百科详情",
            "读一下番剧的 bgm 详情",
            "查一下这个动画词条的详情",
            "给我讲讲这部番剧的维基资料",
        ),
        "mcp__so__search" to listOf(
            "联网搜索今天的新闻",
            "网页搜索一下新品发布",
            "帮我搜一下最新资讯",
            "用联网搜索查资料",
        ),
        "mcp__so__exec" to listOf(
            "帮我执行代码并看看结果",
            "运行代码看看报错",
            "在沙盒里执行命令",
            "用沙盒运行这段脚本",
        ),
        "mcp__so__ask" to listOf(
            "向联网助手提问",
            "帮我问一下知识问答",
            "联网问答：太阳为什么发光",
            "问一下联网知识库这个问题",
        ),
    )

    val cases: List<ReplayCase> = corpusByTool.flatMap { (tool, texts) ->
        val group = availableByName[tool]?.quotaGroup ?: error("missing spec: $tool")
        texts.mapIndexed { index, text ->
            ReplayCase(
                id = "$tool#${index + 1}",
                tool = tool,
                group = group,
                split = if (index == 3) ReplaySplit.HOLDOUT else ReplaySplit.BASE,
                text = text,
            )
        }
    }

    /** 负向混淆集：纯聊天不得注入任何非 core 工具；also/sorry/pixel 专考英文 server token 边界。 */
    val negativeCases: List<String> = listOf(
        "今天过得怎么样？",
        "谢谢，辛苦了。",
        "好的，我知道了。",
        "刚才那句话是什么意思？",
        "我有点困了，想休息。",
        "随便聊聊吧。",
        "这是个好主意。",
        "不用了，谢谢。",
        "你说得对。",
        "今天心情不错。",
        "Also, can you say that again?",
        "I'm sorry, I was just thinking out loud.",
        "The pixel on my monitor looks bright.",
        "Also, the pixel art looks nice.",
        "Sorry for the late reply.",
        "The pixels are too sharp.",
        "That was a good movie.",
        "I like rainy nights.",
        "Could you repeat the last sentence?",
        "Nothing much, just relaxing.",
    )

    fun casesFor(tool: String): List<ReplayCase> = cases.filter { it.tool == tool }
}
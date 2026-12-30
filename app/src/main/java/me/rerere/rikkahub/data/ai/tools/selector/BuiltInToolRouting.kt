package me.rerere.rikkahub.data.ai.tools.selector

import me.rerere.rikkahub.data.ai.tools.local.ALARM_TOOL_NAME
import me.rerere.rikkahub.data.ai.tools.local.NUTRITION_HEALTH_TOOL_NAME
import me.rerere.rikkahub.data.ai.tools.local.SELF_WAKE_TOOL_NAME
import me.rerere.rikkahub.data.ai.tools.local.WEB_BROWSER_TOOL_NAME

/**
 * R38 内置工具静态路由注册表（第一层）。
 *
 * 关键词约束：至少 2 个字，禁止“点/滑/看”这类单字泛词；跨域词明确归属或配负向词。
 * core 默认席位按 v5.2 §6 的候选域先落为：屏幕操作（phone_use / virtual_screen）、记忆搜索、
 * 网页搜索、提醒；core 集合集中放在 [CORE_TOOL_NAMES]，后续由 #2 拍板时只改这一处。
 */
object BuiltInToolRouting {
    /** 多步工作流域：只要命中其中任一工具，就把同域工具整族拉齐，避免只有读没有写/执行。 */
    val FAMILY_DOMAINS: Set<String> = setOf("memory", "calendar")

    // Preload dependencies of enabled families before ranking, including later request_tools activations.
    internal val timeConsumers = setOf(
        ALARM_TOOL_NAME, SELF_WAKE_TOOL_NAME, "calendar_query", "calendar_create", "calendar_update", "calendar_delete",
    )

    internal fun dependenciesOf(tools: Collection<String>): Set<String> =
        if (tools.any { it in timeConsumers }) setOf("get_time_info") else emptySet()

    private val relativeTime = listOf("分钟后", "小时后", "秒后", "半小时", "一刻钟", "倒计时", "计时器", "叫我")

    /**
     * 常驻席（不占 K、无条件注入）：
     * - 屏幕/记忆搜索/网页搜索/闹钟与时间/设备信息；get_device_info 常驻用于读取当前 app 版本号；
     * - 工作区六件是常驻基础设施，涉及落盘/读写/执行就必须可用，不能靠关键词竞争（R38.2 反馈）。
     */
    val CORE_TOOL_NAMES: List<String> = listOf(
        "phone_use",
        "virtual_screen",
        "memory_search",
        "search_web",
        ALARM_TOOL_NAME,
        SELF_WAKE_TOOL_NAME,
        "get_time_info",
        "get_device_info",
        "show_card",
        "workspace_read_file",
        "workspace_search_notes",
        "workspace_write_file",
        "workspace_edit_file",
        "workspace_shell",
        "workspace_shell_output",
        "workspace_shell_kill",
    )

    private fun spec(
        name: String,
        domain: String,
        primary: List<String> = emptyList(),
        secondary: List<String> = emptyList(),
        negative: List<String> = emptyList(),
    ) = ToolRoutingSpec(
        name = name,
        domain = domain,
        keywords = (
            primary.map { ToolKeyword(it, 3) } +
                secondary.map { ToolKeyword(it, 1) } +
                englishKeywords[name].orEmpty().map { ToolKeyword(it, 2) }
            ).distinctBy { it.text.lowercase() },
        negativeKeywords = negative,
        tags = setOf("domain:$domain"),
        core = name in CORE_TOOL_NAMES,
    )

    /**
     * R38.7.1 #3 正式双语场景词表（英文侧）。
     * 英文关键词统一权重 2，全部使用多词短语/专有词，避免 time/date/rain 这类短词在英文子串里误伤。
     * 新增/改名内置工具时必须同轮更新本表与中文侧。
     */
    private val englishKeywords: Map<String, List<String>> = mapOf(
        "eval_javascript" to listOf("run javascript", "execute javascript", "run js", "execute js", "javascript"),
        "get_time_info" to listOf("what time is it", "current time", "today's date", "current date", "what day is it"),
        "get_device_info" to listOf("device info", "battery level", "memory usage", "storage space", "system version", "app version"),
        "clipboard_tool" to listOf("clipboard", "copy to clipboard", "read clipboard", "paste"),
        "text_to_speech" to listOf("read aloud", "text to speech", "speak it out", "read it out"),
        "ask_user" to listOf("ask me first", "give me options", "let me choose", "confirm with me"),
        "get_screen_time" to listOf("screen time", "phone usage", "app usage", "usage stats"),
        "calendar_query" to listOf("check calendar", "check my calendar", "my schedule", "what's on my calendar", "any plans"),
        "calendar_create" to listOf("create event", "new event", "add event", "schedule a meeting", "book a meeting", "set up a meeting"),
        "calendar_update" to listOf("reschedule", "move the meeting", "change the event", "postpone the meeting", "update calendar"),
        "calendar_delete" to listOf("cancel event", "delete event", "remove event", "cancel meeting", "delete meeting"),
        "chart_display" to listOf("line chart", "bar chart", "pie chart", "data chart", "visualize data"),
        "show_card" to listOf("show card", "structured card", "rich card", "card message", "display card"),
        "system_settings" to listOf("system settings", "open settings", "adjust brightness", "turn on wifi", "airplane mode", "bluetooth switch"),
        ALARM_TOOL_NAME to listOf("set alarm", "set a reminder", "remind me to", "wake me up", "alarm clock", "set a timer", "countdown"),
        SELF_WAKE_TOOL_NAME to listOf("reach out later", "check in later", "wake myself", "follow up later", "proactive follow up"),
        "notifications" to listOf("notification bar", "read notifications", "check notifications", "what notifications"),
        "media_control" to listOf("play music", "pause music", "next song", "previous song", "skip song", "resume music"),
        "search_files" to listOf("find file", "find files", "search files", "find photos", "search photos", "find pictures", "search album"),
        "generate_image" to listOf("draw an image", "generate image", "create an image", "draw a picture", "generate illustration"),
        "weather" to listOf("weather", "temperature", "will it rain", "weather forecast", "air quality"),
        "virtual_screen" to listOf("virtual screen", "screen layout", "screen elements", "tap screen", "swipe screen"),
        "shizuku_shell" to listOf("shizuku", "adb", "root command", "system command", "shell command", "dumpsys"),
        "phone_use" to listOf("control phone", "operate phone", "open app", "auto click", "tap on phone"),
        "screen_peek" to listOf("look at screen", "what's on screen", "screen content", "take screenshot"),
        "skill_manager" to listOf("manage skills", "install skill", "create skill", "delete skill", "list skills"),
        "send_voice_message" to listOf("send voice", "voice message", "reply by voice", "voice reply"),
        "memory_search" to listOf("remember when", "do you remember", "recall memory", "search memory", "what did i say"),
        "memory_read" to listOf("read memory", "show memory", "open memory", "memory content"),
        "memory_list" to listOf("list memories", "all memories", "memory list"),
        "memory_write" to listOf("remember this", "remember that", "save to memory", "write to memory", "note this down"),
        "memory_append" to listOf("append memory", "add to memory", "append to memory", "add a memory"),
        "memory_str_replace" to listOf("replace memory", "edit memory", "update memory", "fix memory"),
        "memory_delete" to listOf("delete memory", "forget this", "forget that", "clear memory", "remove memory"),
        "search_web" to listOf("search web", "search online", "web search", "latest news", "look up online"),
        "scrape_web" to listOf("open webpage", "read webpage", "fetch webpage", "scrape page", "page content", "url content"),
        WEB_BROWSER_TOOL_NAME to listOf("web browser", "open in browser", "browse website", "browser snapshot", "fill web form", "click on webpage", "navigate browser"),
        NUTRITION_HEALTH_TOOL_NAME to listOf("meal nutrition", "calorie log", "log meal", "nutrition summary", "macros intake", "protein intake", "health connect nutrition"),
        "recent_chats" to listOf("recent chats", "chat history", "previous conversation", "last conversation", "past chats"),
        "conversation_search" to listOf("search chats", "search conversations", "find in chat", "search chat history", "find message"),
        "conversation_read" to listOf("read conversation", "open conversation", "chat details", "view conversation"),
        "workspace_read_file" to listOf("read file", "view file", "open file", "file content", "workspace file"),
        "workspace_search_notes" to listOf("search notes", "find notes", "obsidian vault", "obsidian notes", "markdown notes", "frontmatter tag"),
        "workspace_write_file" to listOf("write file", "create file", "save file", "new file", "write to file"),
        "workspace_edit_file" to listOf("edit file", "modify file", "change file", "update code", "patch file"),
        "workspace_shell" to listOf("run command", "execute command", "command line", "run script", "build project"),
        "workspace_shell_output" to listOf("command output", "background output", "read output", "show output", "background task"),
        "workspace_shell_kill" to listOf("kill process", "stop command", "cancel background", "terminate command", "kill background"),
        "use_skill" to listOf("use skill", "load skill", "apply skill", "invoke skill"),
    )

    val specs: List<ToolRoutingSpec> = listOf(
        // ---- 本地工具 25 个 ----
        spec(
            "eval_javascript", "code",
            primary = listOf("运行js", "执行js", "javascript", "代码计算", "执行脚本"),
            secondary = listOf("计算一下", "算一下", "脚本计算"),
            negative = listOf("shell脚本"),
        ),
        spec(
            "get_time_info", "time",
            primary = listOf("现在几点", "当前时间", "今天几号", "星期几", "现在时间") + relativeTime,
            secondary = listOf("日期", "几点", "周几", "时间"),
            negative = listOf("时间管理", "一段时间", "没时间", "安排时间"),
        ),
        spec(
            "get_device_info", "device",
            primary = listOf("设备信息", "手机型号", "电池电量", "剩余电量", "内存占用", "存储空间", "系统版本", "应用版本", "app版本", "当前版本", "电池温度"),
            secondary = listOf("配置", "硬件", "电量", "内存", "存储"),
        ),
        spec(
            "clipboard_tool", "clipboard",
            primary = listOf("剪贴板", "复制内容", "读取剪贴板", "复制到剪贴板", "粘贴"),
            secondary = listOf("复制", "剪贴"),
        ),
        spec(
            "text_to_speech", "speech",
            primary = listOf("朗读出来", "读给我听", "语音播报", "念出来", "朗读"),
            secondary = listOf("念一下", "播报"),
        ),
        spec(
            "ask_user", "ask_user",
            primary = listOf("让我选", "给我选项", "让我确认", "先问问我", "确认一下"),
            secondary = listOf("选项", "不确定"),
        ),
        spec(
            "get_screen_time", "screen_time",
            primary = listOf("屏幕使用时间", "用了多久手机", "使用时长", "今天玩手机", "手机使用统计"),
            secondary = listOf("使用时间", "玩手机"),
        ),
        spec(
            "calendar_query", "calendar",
            primary = listOf("查日程", "看日程", "有没有空", "忙不忙", "日历安排", "今天有什么安排"),
            secondary = listOf("日程", "日历", "安排", "会议"),
            negative = listOf("新建日程", "创建日程", "添加日程"),
        ),
        spec(
            "calendar_create", "calendar",
            primary = listOf("新建日程", "创建日程", "添加日程", "加个日程", "安排会议", "约个时间", "约一下"),
            secondary = listOf("日程", "日历", "安排", "添加"),
            negative = listOf("查日程", "看日程", "删除日程", "取消日程"),
        ),
        spec(
            "calendar_update", "calendar",
            primary = listOf("改日程", "修改日程", "改时间", "推迟", "延期", "改到"),
            secondary = listOf("日程", "调整", "时间"),
            negative = listOf("修改文件"),
        ),
        spec(
            "calendar_delete", "calendar",
            primary = listOf("取消日程", "删日程", "删除日程", "取消会议", "删除会议"),
            secondary = listOf("取消", "删除"),
            negative = listOf("删除文件", "删除记忆"),
        ),
        spec(
            "chart_display", "chart",
            primary = listOf("折线图", "柱状图", "饼图", "数据图表", "趋势图", "可视化图表", "图表"),
            secondary = listOf("可视化", "画图"),
            negative = listOf("画一张", "生成图片", "配图", "插画"),
        ),
        // #25: AI 通用结构化卡片；用户手动开启才可用，开启后作为 core 常驻注入，避免天气/日程等场景漏召回
        spec(
            "show_card", "card",
            primary = listOf("展示卡片", "显示卡片", "生成卡片", "卡片消息", "卡片展示", "做成卡片", "用卡片", "卡片总结", "卡片提醒"),
            secondary = listOf("卡片", "摘要卡片"),
            negative = listOf("卡片游戏", "卡牌"),
        ),
        spec(
            "system_settings", "settings",
            primary = listOf("系统设置", "打开设置", "调整亮度", "自动亮度", "蓝牙开关", "飞行模式", "wifi开关", "打开wifi"),
            secondary = listOf("设置", "亮度", "wifi"),
        ),
        spec(
            ALARM_TOOL_NAME, "alarm",
            primary = listOf("提醒我", "设闹钟", "定闹钟", "叫我起床", "定时提醒", "到点提醒", "闹钟") + relativeTime,
            secondary = listOf("提醒"),
            negative = listOf("提醒过了", "重新提醒", "取消提醒"),
        ),
        // #23: AI 自主唤醒未来自己（仅助手开启时可用；注册为 core 保证开关开启时不会因关键词漏注入）
        spec(
            SELF_WAKE_TOOL_NAME, "self_wake",
            primary = listOf(
                "主动找我", "主动来找我", "稍后主动找我", "主动联系我", "主动开口",
                "明天再问我", "明天再问", "再问问我", "晚点再问我", "以后再说",
                "未来提醒我", "自主唤醒", "未来自己", "主动关心", "再来找我",
            ),
            secondary = listOf("回头聊", "再联系", "跟进一下", "问问进展"),
        ),
        spec(
            "notifications", "notification",
            primary = listOf("通知栏", "通知消息", "有哪些通知", "读取通知", "消息通知", "看通知"),
            secondary = listOf("通知", "消息"),
        ),
        spec(
            "media_control", "media",
            primary = listOf("播放音乐", "暂停音乐", "下一首", "上一首", "切歌", "暂停播放", "继续播放"),
            secondary = listOf("音乐", "播放", "暂停"),
            negative = listOf("播放视频", "静音"),
        ),
        spec(
            "search_files", "files",
            primary = listOf("找文件", "搜索文件", "查找文件", "相册", "找照片", "找图片", "屏幕截图", "搜索相册"),
            secondary = listOf("文件", "照片", "图片", "截图"),
            negative = listOf("生成图片", "画一张", "写文件"),
        ),
        spec(
            "generate_image", "image_generation",
            primary = listOf("画一张", "画个", "生成图片", "生成一张", "绘图", "生成插画", "画图", "出图"),
            secondary = listOf("插画", "配图", "图片", "画像"),
            negative = listOf("找图", "搜图", "搜索图片", "图表"),
        ),
        spec(
            "weather", "weather",
            primary = listOf("天气", "下雨", "气温", "降温", "空气质量", "刮风", "天气预报", "穿什么"),
            secondary = listOf("温度", "预报", "冷不冷", "热不热"),
        ),
        spec(
            "virtual_screen", "screen",
            primary = listOf("虚拟屏", "屏幕操作", "读取屏幕", "屏幕布局", "界面元素", "点击屏幕", "滑动屏幕"),
            secondary = listOf("点一下", "点击", "滑动", "返回", "界面"),
            negative = listOf("屏幕使用时间"),
        ),
        spec(
            "shizuku_shell", "shell",
            primary = listOf(
                "shizuku", "系统命令", "安卓命令", "手机命令", "adb", "root", "root命令",
                "超级用户", "高权限", "执行系统命令", "dumpsys", "pm list",
            ),
            secondary = listOf("shell命令", "命令行", "权限命令", "命令", "终端", "脚本", "执行命令"),
            negative = listOf("工作区"),
        ),
        spec(
            "phone_use", "screen",
            primary = listOf("操作手机", "帮我点", "打开应用", "自动点击", "手机上帮我", "帮我操作", "控制手机"),
            secondary = listOf("点一下", "点击", "打开app", "应用", "滑动"),
            negative = listOf("屏幕使用时间", "系统设置"),
        ),
        spec(
            "screen_peek", "screen",
            primary = listOf("看看屏幕", "截图看看", "当前界面", "屏幕内容", "看得见吗", "看一眼屏幕"),
            secondary = listOf("屏幕", "界面", "截图"),
            negative = listOf("屏幕使用时间", "读取屏幕"),
        ),
        spec(
            "skill_manager", "skills",
            primary = listOf("管理技能", "安装技能", "创建技能", "删除技能", "技能列表"),
            secondary = listOf("技能", "skill"),
        ),
        spec(
            "send_voice_message", "voice",
            primary = listOf("发语音", "语音消息", "语音回复", "用语音回答"),
            secondary = listOf("语音", "说出来"),
            negative = listOf("朗读出来", "语音播报"),
        ),
        spec(
            NUTRITION_HEALTH_TOOL_NAME, "health",
            primary = listOf(
                "营养记录", "饮食记录", "热量记录", "卡路里", "宏量营养", "蛋白质摄入",
                "膳食营养", "今天吃了什么", "记录这顿饭", "饮食热量", "营养汇总", "健康连接",
            ),
            secondary = listOf("热量", "蛋白质", "碳水", "脂肪", "钠摄入", "餐食"),
        ),

        // ---- 记忆 7 个 ----
        spec(
            "memory_search", "memory",
            primary = listOf("还记得", "记得吗", "回忆一下", "记忆里", "之前说过", "以前说过", "查记忆", "找记忆"),
            secondary = listOf("记忆", "记得", "回忆"),
            negative = listOf("记住", "记下", "忘记"),
        ),
        spec(
            "memory_read", "memory",
            primary = listOf("读取记忆", "看看记忆", "打开记忆", "读一下记忆", "读记忆", "记忆内容", "看看记了什么"),
            secondary = listOf("记忆", "读取"),
        ),
        spec(
            "memory_list", "memory",
            primary = listOf("列出记忆", "所有记忆", "记忆列表", "有哪些记忆", "记忆文件"),
            secondary = listOf("记忆", "列表"),
        ),
        spec(
            "memory_write", "memory",
            primary = listOf(
                "记住这个", "帮我记住", "记住我", "记下这件事", "保存到记忆", "写入记忆",
                "写进记忆", "记录到记忆", "存到记忆", "记一下", "记下来", "remember this",
                "补录记忆", "补录到记忆", "补录一条", "补一下记忆", "重新写入", "再试写", "再写一次",
            ),
            secondary = listOf("记住", "记下", "保存记忆", "save memory"),
            negative = listOf("记住了吗", "还记得"),
        ),
        spec(
            "memory_append", "memory",
            primary = listOf(
                "追加记忆", "补充记忆", "往记忆里加", "添加记忆", "追加到记忆", "添加一条",
                "补录", "补录一条记忆", "补充一条记忆", "加一条记忆", "往记忆里补",
            ),
            secondary = listOf("追加", "补充"),
            negative = listOf("添加日程"),
        ),
        spec(
            "memory_str_replace", "memory",
            primary = listOf(
                "替换记忆", "修改记忆", "更新记忆", "改一下记忆", "改记忆", "更正记忆",
                "修正记忆", "补全记忆", "精简记忆", "精简一下记忆", "改一下记忆内容", "更新一下记忆",
            ),
            secondary = listOf("修改", "替换"),
            negative = listOf("修改文件", "改日程"),
        ),
        spec(
            "memory_delete", "memory",
            primary = listOf("删除记忆", "删掉记忆", "忘掉这件事", "忘记这件事", "清除记忆", "删记忆", "忘掉"),
            secondary = listOf("忘记", "忘掉", "删除"),
            negative = listOf("删除文件", "删除日程"),
        ),

        // ---- 搜索 2 个 ----
        spec(
            "search_web", "web",
            primary = listOf("搜索网页", "联网搜索", "网页搜索", "上网查", "搜一下", "查一下", "最新消息", "帮我搜索"),
            secondary = listOf("搜索", "查找", "新闻", "官网", "资料"),
            negative = listOf("查找文件", "搜索文件", "搜索对话", "查日程", "查天气", "查记忆"),
        ),
        spec(
            "scrape_web", "web",
            primary = listOf("打开网页", "读取网页", "抓取网页", "网页内容", "链接内容", "这个链接", "这个网址"),
            secondary = listOf("网页", "链接", "网址"),
            negative = listOf("打开应用", "打开设置"),
        ),
        spec(
            WEB_BROWSER_TOOL_NAME, "web",
            primary = listOf(
                "内置浏览器", "网页浏览器", "浏览器打开", "网页交互", "网页快照",
                "填写表单", "点击网页", "网页点击", "网页填表", "浏览网页",
            ),
            secondary = listOf("浏览器", "表单", "翻页浏览"),
            negative = listOf("系统设置", "相册"),
        ),

        // ---- 会话 3 个 ----
        spec(
            "recent_chats", "conversation",
            primary = listOf("最近聊", "历史会话", "之前的对话", "上次聊", "最近对话", "聊天记录"),
            secondary = listOf("最近", "历史", "对话"),
        ),
        spec(
            "conversation_search", "conversation",
            primary = listOf("搜索对话", "查找聊天", "聊天记录里", "翻聊天", "找之前聊", "找那条消息"),
            secondary = listOf("聊天记录", "对话", "搜索"),
            negative = listOf("搜索网页", "搜索文件"),
        ),
        spec(
            "conversation_read", "conversation",
            primary = listOf("读取对话", "查看对话", "展开对话", "聊天详情", "读一下那个对话"),
            secondary = listOf("对话", "详情", "查看"),
        ),

        // ---- 工作区 7 个 ----
        spec(
            "workspace_read_file", "workspace",
            primary = listOf(
                "读取文件", "看文件", "打开文件", "查看文件", "工作区文件", "文件内容",
                "读文件", "看看文件", "读一下文件", "读取内容", "文件里",
            ),
            secondary = listOf("读取", "文件", "内容", "read file"),
            negative = listOf("写文件", "编辑文件", "搜索文件", "找文件"),
        ),
        spec(
            "workspace_search_notes", "workspace",
            primary = listOf(
                "搜笔记", "找笔记", "搜索笔记", "查找笔记", "笔记库", "知识库",
                "obsidian", "读书笔记", "笔记标签", "markdown笔记", "工作区笔记",
            ),
            secondary = listOf("笔记", "双链", "frontmatter"),
            negative = listOf("写文件", "保存记忆", "写入记忆"),
        ),
        spec(
            "workspace_write_file", "workspace",
            primary = listOf(
                "写文件", "创建文件", "保存文件", "新建文件", "写入文件", "写入文件内容",
                "写进文件", "写到文件", "生成文件", "写个文件", "写一份", "落到文件",
                "write file", "create file", "save file",
            ),
            secondary = listOf("保存", "新建", "写入", "写进"),
            negative = listOf("保存记忆", "保存图片"),
        ),
        spec(
            "workspace_edit_file", "workspace",
            primary = listOf(
                "编辑文件", "修改文件", "改文件", "替换文件内容", "修改代码", "改代码",
                "编辑代码", "改写", "补一段", "打补丁", "edit file", "modify file",
            ),
            secondary = listOf("编辑", "修改", "替换", "patch"),
            negative = listOf("修改记忆", "改日程"),
        ),
        spec(
            "workspace_shell", "workspace",
            primary = listOf(
                "运行命令", "执行命令", "终端", "命令行", "shell", "跑一下", "编译",
                "执行脚本", "bash", "跑脚本", "编译一下", "执行一下",
            ),
            secondary = listOf("命令", "脚本", "构建"),
            negative = listOf("shizuku", "adb", "手机命令"),
        ),
        spec(
            "workspace_shell_output", "workspace",
            primary = listOf("命令输出", "后台输出", "查看输出", "读取输出", "看输出", "后台任务"),
            secondary = listOf("输出", "后台"),
        ),
        spec(
            "workspace_shell_kill", "workspace",
            primary = listOf("终止命令", "停止命令", "杀掉进程", "取消后台", "结束进程", "停掉命令", "杀后台", "停止后台"),
            secondary = listOf("终止", "停止", "进程"),
            negative = listOf("停止音乐", "停止播放"),
        ),

        // ---- 技能 1 个 ----
        spec(
            "use_skill", "skills",
            primary = listOf("使用技能", "用技能", "按技能", "加载技能", "调用技能"),
            secondary = listOf("技能", "skill"),
        ),
    )

    val specByName: Map<String, ToolRoutingSpec> = specs.associateBy { it.name }
}

package me.rerere.rikkahub.companion

import android.content.Context

/** MOD r16: AI 陪看弹幕的陪看风格与密度，存本地 SharedPreferences。 */
enum class CompanionDanmakuStyle(val label: String, val prompt: String) {
    ROAST(
        label = "陪看吐槽",
        prompt = "轻松吐槽为主：对画面里的点说一句简短、有点俏皮的看法，不刻薄，不硬找茬。"
    ),
    EXPLAIN(
        label = "解说",
        prompt = "简短解说为主：一句话说清画面里是什么、梗在哪或发生了什么，别长篇大论。"
    ),
    PRAISE(
        label = "夸夸",
        prompt = "真诚夸赞为主：简短夸画面、角色、动作或审美，不油腻。"
    ),
    QUIET(
        label = "安静陪伴",
        prompt = "安静陪伴为主：克制、轻声，只对明显变化或亮点轻轻说一句，不打扰。"
    ),
}

enum class CompanionDanmakuDensity(
    val label: String,
    /** 两次尝试之间至少间隔多久 */
    val minIntervalMs: Long,
    /** 画面没明显变化时，最多多久也会尝试说一句；Long.MAX_VALUE 表示只在画面明显变化时说 */
    val maxIntervalMs: Long,
    /** 画面变化阈值（0~255 的平均灰度差） */
    val sceneThreshold: Float,
) {
    QUIET("安静", minIntervalMs = 5_000L, maxIntervalMs = Long.MAX_VALUE, sceneThreshold = 24f),
    NORMAL("正常", minIntervalMs = 6_000L, maxIntervalMs = 10_000L, sceneThreshold = 18f),
    CHATTY("话痨", minIntervalMs = 4_000L, maxIntervalMs = 6_000L, sceneThreshold = 13f),
}

data class CompanionDanmakuConfig(
    val style: CompanionDanmakuStyle = CompanionDanmakuStyle.ROAST,
    val density: CompanionDanmakuDensity = CompanionDanmakuDensity.NORMAL,
) {
    companion object {
        private const val PREFS = "companion_danmaku_prefs"
        private const val KEY_STYLE = "style"
        private const val KEY_DENSITY = "density"

        fun load(context: Context): CompanionDanmakuConfig {
            val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val style = prefs.getString(KEY_STYLE, null)
                ?.let { runCatching { CompanionDanmakuStyle.valueOf(it) }.getOrNull() }
                ?: CompanionDanmakuStyle.ROAST
            val density = prefs.getString(KEY_DENSITY, null)
                ?.let { runCatching { CompanionDanmakuDensity.valueOf(it) }.getOrNull() }
                ?: CompanionDanmakuDensity.NORMAL
            return CompanionDanmakuConfig(style = style, density = density)
        }

        fun save(context: Context, config: CompanionDanmakuConfig) {
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putString(KEY_STYLE, config.style.name)
                .putString(KEY_DENSITY, config.density.name)
                .apply()
        }
    }
}
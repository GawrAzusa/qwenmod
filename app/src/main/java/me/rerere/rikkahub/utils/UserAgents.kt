package me.rerere.rikkahub.utils

import me.rerere.rikkahub.BuildConfig

/**
 * 默认 HTTP User-Agent。
 *
 * OkHttp 的 header 校验只接受可见 ASCII，带中文（例如「千问大小姐」）会直接抛
 * IllegalArgumentException: Unexpected char 0x... at 0 in User-Agent value，请求线程崩溃。
 * 所以这里统一用拼音品牌名。
 */
val DEFAULT_USER_AGENT = "QianwenDaxiajie-Android/${BuildConfig.VERSION_NAME}"

/** 把任意输入清洗成合法的 header 值：去掉非可见 ASCII 字符（含中文、换行、控制字符）。 */
fun sanitizeUserAgent(raw: String): String = raw.filter { it in ' '..'~' }.trim()
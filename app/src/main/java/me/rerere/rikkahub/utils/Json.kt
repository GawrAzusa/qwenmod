package me.rerere.rikkahub.utils

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive

// 设置、备份、provider 导入和会话都用它解码，里面常有 API key 和令牌。
// 默认的解码异常会附上 JSON 原文，随日志和安全模式界面泄露，这里只保留出错位置和路径
@OptIn(ExperimentalSerializationApi::class)
val JsonInstant by lazy {
    Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        exceptionsWithDebugInfo = false
    }
}

val JsonInstantPretty by lazy {
    Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        prettyPrint = true
    }
}

val JsonElement.jsonPrimitiveOrNull: JsonPrimitive?
    get() = this as? JsonPrimitive

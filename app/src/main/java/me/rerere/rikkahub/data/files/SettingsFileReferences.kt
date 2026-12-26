package me.rerere.rikkahub.data.files

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.encodeToJsonElement
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.utils.JsonInstant

/**
 * 设置里长期引用的本地文件地址：用户和助手的头像、聊天背景、预设消息的附件等。
 * 扫描整份设置序列化结果里的 file: 地址，不逐个列举字段
 */
internal fun Settings.referencedFileUrls(): Set<String> = buildSet {
    collectFileUrls(JsonInstant.encodeToJsonElement(this@referencedFileUrls))
}

/** 被 [settings] 引用的托管文件在 filesDir 下的相对路径，批量清理时必须跳过 */
internal fun FilesManager.pathsReferencedBy(settings: Settings): Set<String> =
    settings.referencedFileUrls().mapNotNullTo(HashSet(), ::managedRelativePath)

private fun MutableSet<String>.collectFileUrls(element: JsonElement) {
    when (element) {
        is JsonObject -> element.values.forEach { collectFileUrls(it) }
        is JsonArray -> element.forEach { collectFileUrls(it) }
        is JsonPrimitive -> if (element.isString && element.content.startsWith("file:")) add(element.content)
    }
}

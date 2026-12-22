package me.rerere.rikkahub.data.files

internal data class Base64DataUrl(
    val mimeType: String,
    val base64: String,
)

/**
 * 解析 `data:image/...;base64,<payload>`。
 * 非图片、非 base64、缺分隔符或 payload 为空时返回 null，由调用方决定降级（F-CXG1-1）。
 */
internal fun parseBase64ImageDataUrl(url: String): Base64DataUrl? {
    if (!url.startsWith("data:", ignoreCase = true)) return null
    val commaIndex = url.indexOf(',')
    if (commaIndex <= "data:".length) return null
    val metadata = url.substring("data:".length, commaIndex)
    val tokens = metadata.split(';')
    val mimeType = tokens.firstOrNull()?.trim()?.lowercase().orEmpty()
    if (!mimeType.startsWith("image/")) return null
    if (tokens.drop(1).none { it.trim().equals("base64", ignoreCase = true) }) return null
    val payload = url.substring(commaIndex + 1).trim()
    if (payload.isEmpty()) return null
    return Base64DataUrl(mimeType = mimeType, base64 = payload)
}
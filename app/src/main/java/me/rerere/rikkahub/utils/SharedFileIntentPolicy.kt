package me.rerere.rikkahub.utils

/**
 * MOD r27 (F-CXG2-2): 系统分享 Intent 的文件来源白名单。
 *
 * 外部 App 可以用 EXTRA_STREAM / ClipData 塞入任意 `file://` 路径；
 * RikkaHub 以自身 uid 读取时能读到自己的私有目录（数据库、设置、技能等），
 * 一旦被预填成附件再发给模型，就等于泄露应用私有文件。
 * 这里只接受其他 App 通过 ContentProvider 授权分享的 `content://`，
 * 并拒绝指向本应用自身 provider 的 URI（外部 App 可伪造本应用 authority 让本应用自读）。
 */
object SharedFileIntentPolicy {
    private const val CONTENT_SCHEME = "content"

    fun isAllowedScheme(scheme: String?): Boolean =
        CONTENT_SCHEME.equals(scheme, ignoreCase = true)

    fun isOwnAuthority(authority: String?, packageName: String): Boolean {
        if (authority.isNullOrBlank() || packageName.isBlank()) return false
        return authority.equals(packageName, ignoreCase = true) ||
            authority.startsWith("$packageName.", ignoreCase = true)
    }

    fun isAllowed(scheme: String?, authority: String?, packageName: String): Boolean =
        isAllowedScheme(scheme) && !isOwnAuthority(authority, packageName)

    /** 兼容部分 App 把 `content://...` 直接放进字符串 EXTRA_STREAM 的情况；其余 scheme 一律丢弃。 */
    fun normalizeContentUriString(value: String?): String? {
        val trimmed = value?.trim().orEmpty()
        if (!trimmed.startsWith("$CONTENT_SCHEME://", ignoreCase = true)) return null
        return trimmed
    }
}
package me.rerere.rikkahub.utils

import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build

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

    /**
     * MOD: authority 可以带 `userId@` 前缀（跨用户 URI），ContentResolver 找 provider 前会把它剥掉，
     * 所以先按同样规则剥掉再判断，否则 `0@<本应用>.fileprovider` 能绕过前缀比较
     * 除了按包名前缀比较，还用 [providerPackageOf] 查 provider 的归属包，覆盖不以包名开头的自有 provider
     */
    fun isOwnAuthority(
        authority: String?,
        packageName: String,
        providerPackageOf: (String) -> String?,
    ): Boolean {
        if (authority.isNullOrBlank() || packageName.isBlank()) return false
        val target = authorityWithoutUserId(authority)
        if (target.equals(packageName, ignoreCase = true) || target.startsWith("$packageName.", ignoreCase = true)) {
            return true
        }
        return providerPackageOf(target) == packageName
    }

    fun isAllowed(
        scheme: String?,
        authority: String?,
        packageName: String,
        providerPackageOf: (String) -> String?,
    ): Boolean {
        if (!isAllowedScheme(scheme) || authority.isNullOrBlank()) return false
        return !isOwnAuthority(authority, packageName, providerPackageOf)
    }

    /** 兼容部分 App 把 `content://...` 直接放进字符串 EXTRA_STREAM 的情况；其余 scheme 一律丢弃。 */
    fun normalizeContentUriString(value: String?): String? {
        val trimmed = value?.trim().orEmpty()
        if (!trimmed.startsWith("$CONTENT_SCHEME://", ignoreCase = true)) return null
        return trimmed
    }

    // 与 ContentProvider.getAuthorityWithoutUserId 相同：去掉最后一个 '@' 及之前的部分
    private fun authorityWithoutUserId(authority: String): String =
        authority.substring(authority.lastIndexOf('@') + 1)
}

/**
 * MOD: 本应用自己产生、需要借分享入口带进会话的文件（桌面快捷方式拍的照片）
 *
 * 这类文件走本应用自己的 provider，会被上面的过滤拒绝。放行依据只存在进程内存里：
 * 外部应用写不进这个集合，而登记的 URI 带随机 UUID 文件名，外部应用也猜不到，
 * 所以无法借它让本应用读别的私有文件，也无法冒用这一张照片。只按完整 URI 字符串精确匹配
 */
class SharedFileGrants {
    private val granted = mutableSetOf<String>()

    @Synchronized
    fun grant(uri: String) {
        granted += uri
    }

    @Synchronized
    fun isGranted(uri: String): Boolean = uri in granted

    /** 文件已被复制进会话，不再需要放行 */
    @Synchronized
    fun release(uri: String) {
        granted -= uri
    }

    companion object {
        /** 进程内唯一的一份；进程被杀后随之清空，这时待处理的照片会被当成普通分享拒绝 */
        val process = SharedFileGrants()
    }
}

/** 判断分享进来的 [uri] 能否作为附件读取，自有 provider 通过 PackageManager 识别 */
fun Context.isAllowedSharedFileUri(uri: Uri, grants: SharedFileGrants = SharedFileGrants.process): Boolean =
    grants.isGranted(uri.toString()) ||
        SharedFileIntentPolicy.isAllowed(uri.scheme, uri.authority, packageName) { authority ->
            resolveProviderPackage(packageManager, authority)
        }

private fun resolveProviderPackage(packageManager: PackageManager, authority: String): String? =
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        packageManager.resolveContentProvider(authority, PackageManager.ComponentInfoFlags.of(0))
    } else {
        packageManager.resolveContentProvider(authority, 0)
    }?.packageName

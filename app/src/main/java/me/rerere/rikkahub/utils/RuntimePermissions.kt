package me.rerere.rikkahub.utils

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.ContextCompat

/** MOD r18.7: 启动时申请和「权限检查」页共用的普通运行时权限分组。 */
enum class RuntimePermissionGroupKey {
    NOTIFICATION,
    CAMERA,
    MICROPHONE,
    MEDIA,
    CALENDAR,
    LOCAL_NETWORK,
}

data class RuntimePermissionGroup(
    val key: RuntimePermissionGroupKey,
    /** 实际向系统请求的权限；媒体权限在 Android 14+ 会同时请求「部分访问」权限 */
    val permissions: List<String>,
)

enum class RuntimePermissionState { GRANTED, PARTIAL, MISSING }

fun runtimePermissionGroups(): List<RuntimePermissionGroup> = buildList {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        add(RuntimePermissionGroup(RuntimePermissionGroupKey.NOTIFICATION, listOf(Manifest.permission.POST_NOTIFICATIONS)))
    }
    add(RuntimePermissionGroup(RuntimePermissionGroupKey.CAMERA, listOf(Manifest.permission.CAMERA)))
    add(RuntimePermissionGroup(RuntimePermissionGroupKey.MICROPHONE, listOf(Manifest.permission.RECORD_AUDIO)))
    add(RuntimePermissionGroup(RuntimePermissionGroupKey.MEDIA, mediaRequestPermissions()))
    add(
        RuntimePermissionGroup(
            RuntimePermissionGroupKey.CALENDAR,
            listOf(Manifest.permission.READ_CALENDAR, Manifest.permission.WRITE_CALENDAR),
        )
    )
    if (Build.VERSION.SDK_INT >= 37) {
        add(RuntimePermissionGroup(RuntimePermissionGroupKey.LOCAL_NETWORK, listOf(Manifest.permission.ACCESS_LOCAL_NETWORK)))
    }
}

private fun mediaRequestPermissions(): List<String> = when {
    Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE -> listOf(
        Manifest.permission.READ_MEDIA_IMAGES,
        Manifest.permission.READ_MEDIA_VIDEO,
        Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED,
    )
    Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU -> listOf(
        Manifest.permission.READ_MEDIA_IMAGES,
        Manifest.permission.READ_MEDIA_VIDEO,
    )
    Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q -> listOf(Manifest.permission.READ_EXTERNAL_STORAGE)
    else -> listOf(Manifest.permission.READ_EXTERNAL_STORAGE, Manifest.permission.WRITE_EXTERNAL_STORAGE)
}

private fun fullMediaPermissions(): List<String> = when {
    Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU -> listOf(
        Manifest.permission.READ_MEDIA_IMAGES,
        Manifest.permission.READ_MEDIA_VIDEO,
    )
    Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q -> listOf(Manifest.permission.READ_EXTERNAL_STORAGE)
    else -> listOf(Manifest.permission.READ_EXTERNAL_STORAGE, Manifest.permission.WRITE_EXTERNAL_STORAGE)
}

fun Context.runtimePermissionState(group: RuntimePermissionGroup): RuntimePermissionState {
    if (group.key == RuntimePermissionGroupKey.MEDIA) {
        if (fullMediaPermissions().all { isRuntimePermissionGranted(it) }) {
            return RuntimePermissionState.GRANTED
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE &&
            isRuntimePermissionGranted(Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED)
        ) {
            return RuntimePermissionState.PARTIAL
        }
        return RuntimePermissionState.MISSING
    }
    return if (group.permissions.all { isRuntimePermissionGranted(it) }) {
        RuntimePermissionState.GRANTED
    } else {
        RuntimePermissionState.MISSING
    }
}

fun Context.isRuntimePermissionGranted(permission: String): Boolean =
    ContextCompat.checkSelfPermission(this, permission) == PackageManager.PERMISSION_GRANTED

/** 启动时自动申请：只申请完全未授权的组；用户已选择「部分照片和视频」时不再反复打扰。 */
fun Context.missingStartupRuntimePermissions(): Array<String> =
    runtimePermissionGroups()
        .filter { runtimePermissionState(it) == RuntimePermissionState.MISSING }
        .flatMap { it.permissions }
        .distinct()
        .filterNot { isRuntimePermissionGranted(it) }
        .toTypedArray()
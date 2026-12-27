package me.rerere.rikkahub.vscreen

/** DisplayManager.VIRTUAL_DISPLAY_FLAG_*（部分是隐藏常量）以及被系统拒绝时的降级顺序 */
internal object VirtualDisplayFlags {
    const val PUBLIC = 1 shl 0
    const val OWN_CONTENT_ONLY = 1 shl 3
    const val SUPPORTS_TOUCH = 1 shl 6
    const val ROTATES_WITH_CONTENT = 1 shl 7
    const val DESTROY_CONTENT_ON_REMOVAL = 1 shl 8
    const val TRUSTED = 1 shl 10
    const val OWN_DISPLAY_GROUP = 1 shl 11
    const val ALWAYS_UNLOCKED = 1 shl 12
    const val TOUCH_FEEDBACK_DISABLED = 1 shl 13
    const val OWN_FOCUS = 1 shl 14
    const val STEAL_TOP_FOCUS_DISABLED = 1 shl 16

    /**
     * 由强到弱的 flag 组合。
     * OWN_DISPLAY_GROUP 决定虚拟屏有没有自己的电源组，没有它主屏一熄虚拟屏也跟着睡，所以最后才放弃。
     * AOSP 里 TRUSTED 和 OWN_DISPLAY_GROUP 要 ADD_TRUSTED_DISPLAY，ALWAYS_UNLOCKED 要 ADD_ALWAYS_UNLOCKED_DISPLAY，
     * shell 从 Android 13 起才有这两个权限，更早的版本请求了也会被拒
     */
    fun attempts(sdkInt: Int): List<Int> {
        val base = PUBLIC or OWN_CONTENT_ONLY or SUPPORTS_TOUCH or ROTATES_WITH_CONTENT or DESTROY_CONTENT_ON_REMOVAL
        if (sdkInt < 33) return listOf(base)
        // 独立焦点只对受信任的屏有效
        val trusted = if (sdkInt >= 34) TRUSTED or OWN_FOCUS or STEAL_TOP_FOCUS_DISABLED else TRUSTED
        return listOf(
            trusted or OWN_DISPLAY_GROUP or ALWAYS_UNLOCKED,
            trusted or OWN_DISPLAY_GROUP,
            OWN_DISPLAY_GROUP or ALWAYS_UNLOCKED,
            OWN_DISPLAY_GROUP,
            trusted,
            0,
        ).map { base or TOUCH_FEEDBACK_DISABLED or it }
    }

    /** 依次用 [attempts] 调用 [create]，只有被 SecurityException 拒绝才换下一组；最后一组的异常原样抛出 */
    fun <T> createFirstAllowed(
        attempts: List<Int>,
        onDenied: (flags: Int, cause: SecurityException) -> Unit,
        create: (flags: Int) -> T,
    ): T {
        for (flags in attempts.dropLast(1)) {
            try {
                return create(flags)
            } catch (e: SecurityException) {
                onDenied(flags, e)
            }
        }
        return create(attempts.last())
    }
}

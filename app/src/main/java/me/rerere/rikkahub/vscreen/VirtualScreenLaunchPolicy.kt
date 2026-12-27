package me.rerere.rikkahub.vscreen

/**
 * #31: 虚拟屏 launch 复用主屏后台旧任务时，旧任务可能把上一次屏幕的朝向带进新屏。
 * 这里只做纯逻辑判定：新屏按 create 宽高起步（rotation=0）；旧任务朝向与新屏几何冲突时，
 * 需要丢弃旧任务并按干净任务重开。App manifest 明确固定为另一种朝向时属于应用自身行为，不重置。
 */
internal object VirtualScreenLaunchPolicy {
    const val ORIENTATION_UNDEFINED = 0
    const val ORIENTATION_PORTRAIT = 1
    const val ORIENTATION_LANDSCAPE = 2

    // ActivityInfo.SCREEN_ORIENTATION_* 数值（避免纯逻辑依赖 Android 类）
    private const val SCREEN_ORIENTATION_LANDSCAPE = 0
    private const val SCREEN_ORIENTATION_PORTRAIT = 1
    private const val SCREEN_ORIENTATION_SENSOR_LANDSCAPE = 6
    private const val SCREEN_ORIENTATION_SENSOR_PORTRAIT = 7
    private const val SCREEN_ORIENTATION_REVERSE_LANDSCAPE = 8
    private const val SCREEN_ORIENTATION_REVERSE_PORTRAIT = 9
    private const val SCREEN_ORIENTATION_USER_LANDSCAPE = 11
    private const val SCREEN_ORIENTATION_USER_PORTRAIT = 12

    fun expectedLandscape(width: Int, height: Int): Boolean? = when {
        width > height -> true
        width < height -> false
        else -> null
    }

    fun orientationLandscape(orientation: Int): Boolean? = when (orientation) {
        ORIENTATION_LANDSCAPE -> true
        ORIENTATION_PORTRAIT -> false
        else -> null
    }

    /** 仅识别 manifest 中固定横/竖的方向；unspecified/sensor/user 等视为可跟随屏幕。 */
    fun fixedManifestLandscape(screenOrientation: Int): Boolean? = when (screenOrientation) {
        SCREEN_ORIENTATION_LANDSCAPE,
        SCREEN_ORIENTATION_SENSOR_LANDSCAPE,
        SCREEN_ORIENTATION_REVERSE_LANDSCAPE,
        SCREEN_ORIENTATION_USER_LANDSCAPE -> true

        SCREEN_ORIENTATION_PORTRAIT,
        SCREEN_ORIENTATION_SENSOR_PORTRAIT,
        SCREEN_ORIENTATION_REVERSE_PORTRAIT,
        SCREEN_ORIENTATION_USER_PORTRAIT -> false

        else -> null
    }

    /**
     * 旧任务当前朝向 != 新屏创建几何，且应用没有固定为相反朝向时，认为旧朝向状态是残留。
     * 未知朝向或正方形屏保持原有行为（不重置）。
     */
    fun shouldResetStaleOrientation(
        taskLandscape: Boolean?,
        expectedLandscape: Boolean?,
        manifestLandscape: Boolean?,
    ): Boolean {
        if (taskLandscape == null || expectedLandscape == null) return false
        if (taskLandscape == expectedLandscape) return false
        if (manifestLandscape != null && manifestLandscape != expectedLandscape) return false
        return true
    }
}
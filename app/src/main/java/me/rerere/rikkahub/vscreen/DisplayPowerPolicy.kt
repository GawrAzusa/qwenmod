package me.rerere.rikkahub.vscreen

import android.os.Build
import android.view.Display

/** 唤醒尝试的结论；[notice] 直接给模型看，说明 display_state 和失败原因 */
internal data class DisplayWakeOutcome(val awake: Boolean, val notice: String)

/** 只读取、没有尝试唤醒时的状态；[note] 在睡着时说明原因，没睡为 null */
internal data class DisplayPowerStatus(val label: String, val note: String?)

/** 虚拟屏电源状态的纯逻辑判据，系统信号由 [VirtualScreenUserService] 采集 */
internal object DisplayPowerPolicy {
    /**
     * 综合各路信号得出虚拟屏的真实状态。
     * Android 15 及以下 Display.getState() 对虚拟屏只表示有没有挂 Surface，熄灭后仍是 ON，不能单独采信。
     *
     * @param reported Display.getState()
     * @param projectionPaused 系统是否已通过 VirtualDisplay.Callback.onPaused 停止投影
     * @param groupInteractive 虚拟屏所在电源组是否亮着，Android 14 之前查不到，为 null
     * @param globalInteractive 是否有任一电源组亮着，读取失败为 null
     */
    fun resolveState(
        sdkInt: Int,
        reported: Int,
        projectionPaused: Boolean,
        groupInteractive: Boolean?,
        globalInteractive: Boolean?,
    ): Int {
        val asleep = when {
            groupInteractive == false || globalInteractive == false -> true
            // Android 11 只有一个全局电源状态。通话贴耳熄屏也会暂停投影，但系统没有睡、输入照常送达
            sdkInt < Build.VERSION_CODES.S && globalInteractive == true -> false
            else -> projectionPaused
        }
        return if (asleep && !isAsleep(reported)) Display.STATE_OFF else reported
    }

    /** 操作前检查、等待唤醒和唤醒结论共用这个判据；UNKNOWN 没有睡眠迹象，算醒着 */
    fun isAsleep(state: Int): Boolean =
        state == Display.STATE_OFF || state == Display.STATE_DOZE || state == Display.STATE_DOZE_SUSPEND

    /** 唤醒后仍睡着就是失败，此时注入会被系统静默丢弃 */
    fun wakeOutcome(before: Int, after: Int, hasOwnDisplayGroup: Boolean): DisplayWakeOutcome =
        if (isAsleep(after)) {
            DisplayWakeOutcome(false, "display_state=${stateLabel(after)} (${asleepReason(hasOwnDisplayGroup)})")
        } else {
            DisplayWakeOutcome(true, "display_state=${stateLabel(after)} (woke from ${stateLabel(before)})")
        }

    /** 共享主屏电源组时原因和操作失败时一致；独立电源组还没试过唤醒，不能说成唤不醒 */
    fun readOnlyStatus(state: Int, hasOwnDisplayGroup: Boolean): DisplayPowerStatus {
        val note = when {
            !isAsleep(state) -> null
            hasOwnDisplayGroup ->
                "the virtual display is asleep; status does not wake it, " +
                    "the next launch/screenshot/inspect/tap/swipe/key/text will try to"
            else -> asleepReason(hasOwnDisplayGroup = false)
        }
        return DisplayPowerStatus(stateLabel(state), note)
    }

    fun asleepReason(hasOwnDisplayGroup: Boolean): String =
        if (hasOwnDisplayGroup) {
            "the virtual display is asleep and could not be woken, nothing was sent to it; " +
                "destroy it, create a new one and retry"
        } else {
            "this system keeps the virtual display in the main screen's power group, so it sleeps whenever the phone " +
                "screen is off; it was not woken because that would light up the user's screen. " +
                "Ask the user to turn the phone screen on and keep it on, then retry"
        }

    fun stateLabel(state: Int): String = when (state) {
        Display.STATE_ON -> "ON"
        Display.STATE_OFF -> "OFF"
        Display.STATE_DOZE, Display.STATE_DOZE_SUSPEND -> "DOZE"
        else -> "UNKNOWN($state)"
    }
}

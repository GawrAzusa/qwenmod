package me.rerere.rikkahub.vscreen

import android.annotation.SuppressLint
import android.content.ComponentName
import android.content.Context
import android.content.pm.ActivityInfo
import android.util.Log
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.view.Display
import android.view.InputDevice
import android.view.InputEvent
import android.view.KeyCharacterMap
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.Surface
import java.util.concurrent.TimeUnit

private const val TAG = "VscreenService"

// android.view.Display 的隐藏常量
private const val DEFAULT_DISPLAY_GROUP = 0
private const val INVALID_DISPLAY_GROUP = -1

private const val WAKE_TIMEOUT_MS = 1_000L
private const val WAKE_POLL_MS = 40L

/**
 * MOD: runs inside a Shizuku UserService process (shell uid, or root when Shizuku runs as root).
 * Creates an invisible virtual display and injects input targeted at it, so the AI can operate
 * apps on a background screen while the user keeps using the main screen.
 * Recipes ported from Mika (Apache-2.0, github.com/wangzan101/Mika): display flags, fullscreen
 * windowing mode, IME policy, InputManager injection with displayId + targeted-uid fallbacks.
 */
@androidx.annotation.Keep
class VirtualScreenUserService @androidx.annotation.Keep constructor(
    @Suppress("UNUSED_PARAMETER") ignored: Context?,
) : IVirtualScreen.Stub() {
    init {
        ensureMainLooper()
    }

    @androidx.annotation.Keep
    constructor() : this(null)

    // shell-uid process: report com.android.shell so system services accept our calls (Mika/scrcpy pattern)
    private val context: Context = ShellContext.create()
    private val displays = HashMap<Int, VirtualDisplay>()
    // r41 #12: 只有带 FLAG_OWN_DISPLAY_GROUP 的虚拟屏才独立受控，避免误操作主屏显示组
    private val ownDisplayGroup = java.util.concurrent.ConcurrentHashMap<Int, Boolean>()
    private val pauseSignals = java.util.concurrent.ConcurrentHashMap<Int, PauseSignal>()
    // r32 VR-4: 建屏时主屏前台包名；finish 时对比，未变化则静默销毁、不移交
    private val mainForegroundAtCreate = java.util.concurrent.ConcurrentHashMap<Int, String>()
    // r32 VR-3: startApp 之前主屏 recents 里已存在的包名（用户在用的 App，保留现场）
    private val preExistingPackages = java.util.concurrent.ConcurrentHashMap<Int, MutableSet<String>>()
    // #31: 新屏按 create 宽高起步，记录每块屏的自然横竖（正方形不记录）
    private val displayLandscape = java.util.concurrent.ConcurrentHashMap<Int, Boolean>()
    // r15: 方向同步（Mika DisplayOrientationWatch 移植）
    @Volatile private var orientationWatch: DisplayOrientationWatch? = null
    private val requestedOrientations = java.util.concurrent.ConcurrentHashMap<Int, Int>()
    private val displayManager: DisplayManager by lazy {
        // getSystemService would bind the system context (package/uid mismatch); construct with ShellContext
        runCatching {
            DisplayManager::class.java.getDeclaredConstructor(Context::class.java)
                .apply { isAccessible = true }.newInstance(context)
        }.getOrElse {
            context.getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
        }
    }

    private fun ensureMainLooper() {
        if (Looper.getMainLooper() == null) {
            @Suppress("DEPRECATION")
            Looper.prepareMainLooper()
        }
    }

    /** 记录系统是否因熄灭虚拟屏而停止投影 */
    private class PauseSignal : VirtualDisplay.Callback() {
        @Volatile
        var isPaused = false
            private set

        override fun onPaused() {
            isPaused = true
        }

        override fun onResumed() {
            isPaused = false
        }
    }

    override fun createDisplay(surface: Surface, width: Int, height: Int, dpi: Int): Int {
        val pauseSignal = PauseSignal()
        val callbackHandler = Handler(Looper.getMainLooper())
        var grantedFlags = 0
        // let non-security exceptions propagate across binder so the client sees the real cause
        val vd = VirtualDisplayFlags.createFirstAllowed(
            attempts = VirtualDisplayFlags.attempts(Build.VERSION.SDK_INT),
            onDenied = { flags, cause ->
                Log.w(TAG, "virtual display flags 0x${flags.toString(16)} denied: ${cause.message}")
            },
        ) { flags ->
            grantedFlags = flags
            displayManager.createVirtualDisplay(
                "qianwen-vscreen", width, height, dpi, surface, flags, pauseSignal, callbackHandler
            )
        }
        val id = vd.display.displayId
        synchronized(displays) { displays[id] = vd }
        pauseSignals[id] = pauseSignal
        ownDisplayGroup[id] = isInOwnDisplayGroup(vd.display, grantedFlags)
        VirtualScreenLaunchPolicy.expectedLandscape(width, height)?.let { displayLandscape[id] = it }
        Log.i(TAG, "display $id created: flags=0x${grantedFlags.toString(16)} ownGroup=${ownDisplayGroup[id]}")
        mainForegroundAtCreate[id] = mainForegroundPackage()
        setFullscreenWindowingMode(id)
        ensureOrientationWatch()
        setImePolicy(id)
        pokeDisplay(id)
        return id
    }

    /** 以系统实际分配的显示组为准，读不到（Android 12 之前没有显示组）时按建屏成功的 flag 判断 */
    private fun isInOwnDisplayGroup(display: Display, grantedFlags: Int): Boolean {
        val groupId = runCatching {
            val infoClass = Class.forName("android.view.DisplayInfo")
            val info = infoClass.getConstructor().newInstance()
            Display::class.java.getMethod("getDisplayInfo", infoClass).invoke(display, info)
            infoClass.getField("displayGroupId").getInt(info)
        }.onFailure { Log.w(TAG, "read display group failed", it) }.getOrDefault(INVALID_DISPLAY_GROUP)
        return if (groupId == INVALID_DISPLAY_GROUP) {
            grantedFlags and VirtualDisplayFlags.OWN_DISPLAY_GROUP != 0
        } else {
            groupId != DEFAULT_DISPLAY_GROUP
        }
    }

    override fun hasOwnDisplayGroup(displayId: Int): Boolean = ownDisplayGroup[displayId] == true

    override fun releaseDisplay(displayId: Int) {
        ownDisplayGroup.remove(displayId)
        displayLandscape.remove(displayId)
        pauseSignals.remove(displayId)
        synchronized(displays) { displays.remove(displayId) }?.release()
        mainForegroundAtCreate.remove(displayId)
        preExistingPackages.remove(displayId)
        val empty = synchronized(displays) { displays.isEmpty() }
        if (empty) closeOrientationWatch()
    }

    override fun getDisplayRotation(displayId: Int): Int =
        runCatching { displayManager.getDisplay(displayId)?.rotation ?: 0 }.getOrDefault(0)

    override fun inspectDisplay(displayId: Int): String {
        if (!ownDisplay(displayId)) {
            return "{\"status\":\"error\",\"code\":\"unknown_display\"}"
        }
        return ScreenInspect.inspect(
            displayId, getDisplayRotation(displayId), getDisplayState(displayId), hasOwnDisplayGroup(displayId)
        )
    }

    override fun inspectFocus(displayId: Int): String {
        if (!ownDisplay(displayId)) {
            return "{\"status\":\"error\",\"code\":\"unknown_display\"}"
        }
        return ScreenInspect.focusInfo(displayId)
    }

    private fun ensureOrientationWatch() {
        if (Build.VERSION.SDK_INT < 34 || synchronized(displays) { orientationWatch != null }) return
        val watch = runCatching {
            DisplayOrientationWatch(
                taskManager = taskManager,
                active = { synchronized(displays) { displays.isNotEmpty() } },
                onRequestedOrientation = { taskId, orientation -> requestedOrientations[taskId] = orientation },
                onTaskRemoved = { taskId -> requestedOrientations.remove(taskId) },
                sync = ::syncDisplayOrientations,
            )
        }.onFailure { Log.w(TAG, "display orientation watcher unavailable", it) }.getOrNull() ?: return
        val spare = synchronized(displays) {
            if (orientationWatch == null && displays.isNotEmpty()) {
                orientationWatch = watch
                null
            } else {
                watch
            }
        }
        spare?.close()
    }

    private fun closeOrientationWatch() {
        val watch = synchronized(displays) { orientationWatch.also { orientationWatch = null } }
        runCatching { watch?.close() }
        requestedOrientations.clear()
    }

    /**
     * Ported from Mika ShellDisplayOps.syncDisplayOrientations:
     * 按各屏最上面任务的应用窗口比例纠正虚拟屏方向（只改自己创建的屏）。
     */
    @SuppressLint("PrivateApi")
    private fun syncDisplayOrientations() {
        val ours = synchronized(displays) { displays.toMap() }
        if (ours.isEmpty()) return
        val top = try {
            tasksOn(-1).groupBy { taskInfo.getField("displayId").getInt(it) }
        } catch (t: Throwable) {
            Log.w(TAG, "orientation sync list tasks failed", t)
            return
        }
        for ((id, vd) in ours) runCatching {
            val task = top[id]?.firstOrNull() ?: return@runCatching
            val taskId = taskInfo.getField("taskId").getInt(task)
            val compat = runCatching { taskInfo.getField("appCompatTaskInfo").get(task) }.getOrNull() ?: task
            val cls = compat.javaClass
            if (runCatching { cls.getField("topActivityBoundsLetterboxed").getBoolean(compat) }
                    .getOrDefault(true).not()) return@runCatching
            val width = runCatching { cls.getField("topActivityLetterboxWidth").getInt(compat) }.getOrDefault(0)
            val height = runCatching { cls.getField("topActivityLetterboxHeight").getInt(compat) }.getOrDefault(0)
            val display = runCatching { displayManager.getDisplay(id) }.getOrNull() ?: return@runCatching
            val mode = display.mode
            val rotation = DisplayOrientation.rotation(
                mode.physicalWidth,
                mode.physicalHeight,
                display.rotation,
                width,
                height,
                requestedOrientations[taskId] ?: ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED,
            ) ?: return@runCatching
            if (!ownDisplay(id)) return@runCatching
            val ok = applyDisplayRotation(id, rotation)
            Log.i(TAG, "display $id orientation synced -> $rotation (task=$taskId ${width}x$height) ok=$ok")
        }.onFailure { Log.w(TAG, "orientation sync failed on display $id", it) }
    }

    @SuppressLint("PrivateApi")
    private fun applyDisplayRotation(displayId: Int, rotation: Int): Boolean {
        val ok = runCatching {
            val wm = Class.forName("android.view.WindowManagerGlobal")
                .getMethod("getWindowManagerService").invoke(null)!!
            val method = wm.javaClass.methods.first { it.name == "freezeDisplayRotation" }
            if (method.parameterTypes.size == 3) method.invoke(wm, displayId, rotation, "qianwen")
            else method.invoke(wm, displayId, rotation)
        }.isSuccess
        if (!ok) exec(arrayOf("wm", "user-rotation", "-d", "$displayId", "lock", "$rotation"))
        return ok
    }

    /** r41 #12: 绑定到虚拟屏 displayId 的 PowerManager（公开 userActivity 会按 context 的 displayId 上报）。 */
    private fun powerManagerForDisplay(displayId: Int): PowerManager? {
        val display = synchronized(displays) { displays[displayId] }
            ?.let { runCatching { it.display }.getOrNull() }
        if (display == null) {
            Log.w(TAG, "display power manager($displayId) unavailable: virtual display missing")
            return null
        }
        return runCatching {
            val displayContext = context.createDisplayContext(display)
            displayContext.getSystemService(Context.POWER_SERVICE) as? PowerManager
        }.onFailure { Log.w(TAG, "display power manager($displayId) unavailable", it) }.getOrNull()
            ?: run {
                Log.w(TAG, "display power manager($displayId) unavailable: service lookup returned null")
                null
            }
    }

    @SuppressLint("PrivateApi", "DiscouragedPrivateApi")
    private fun newWakeLockForDisplay(
        pm: PowerManager, flags: Int, tag: String, displayId: Int,
    ): PowerManager.WakeLock {
        val method = pm.javaClass.getMethod(
            "newWakeLock",
            Int::class.javaPrimitiveType,
            String::class.java,
            Int::class.javaPrimitiveType,
        )
        return method.invoke(pm, flags, tag, displayId) as PowerManager.WakeLock
    }

    /** Keep the virtual display awake: userActivity on a PowerManager bound to its displayId. */
    override fun pokeDisplay(displayId: Int) {
        // 非独立显示组与主屏共享电源组，不能替主屏重置 idle 计时
        if (!hasOwnDisplayGroup(displayId)) return
        runCatching {
            val pm = powerManagerForDisplay(displayId) ?: return
            // 3 参公开版 userActivity(long when, int event, int flags)：按 PM 绑定 context 的 displayId 上报
            pm.javaClass.getMethod(
                "userActivity",
                Long::class.javaPrimitiveType,
                Int::class.javaPrimitiveType,
                Int::class.javaPrimitiveType,
            ).invoke(pm, SystemClock.uptimeMillis(), 1 /* USER_ACTIVITY_EVENT_TOUCH */, 0)
        }.onFailure { Log.w(TAG, "pokeDisplay($displayId) failed", it) }
    }

    override fun getDisplayState(displayId: Int): Int {
        val vd = synchronized(displays) { displays[displayId] } ?: return Display.STATE_UNKNOWN
        // r41 #12: 直接读自己的 VirtualDisplay；DisplayManager.getDisplay 对虚拟屏可能拿不到而恒返回 UNKNOWN
        val reported = runCatching { vd.display?.state ?: Display.STATE_UNKNOWN }
            .getOrDefault(Display.STATE_UNKNOWN)
        // 每次都要新建 PowerManager：Android 14、15 按实例缓存 isInteractive 的结果，单个电源组睡醒时缓存不会失效
        val pm = powerManagerForDisplay(displayId)
        return DisplayPowerPolicy.resolveState(
            sdkInt = Build.VERSION.SDK_INT,
            reported = reported,
            projectionPaused = pauseSignals[displayId]?.isPaused == true,
            groupInteractive = pm?.let { isGroupInteractive(it, displayId) },
            globalInteractive = runCatching { pm?.isInteractive }
                .onFailure { Log.w(TAG, "read interactive state failed", it) }
                .getOrNull(),
        )
    }

    private fun isGroupInteractive(pm: PowerManager, displayId: Int): Boolean? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) return null
        return runCatching {
            PowerManager::class.java.getMethod("isInteractive", Int::class.javaPrimitiveType)
                .invoke(pm, displayId) as Boolean
        }.onFailure { Log.w(TAG, "read power group state($displayId) failed", it) }.getOrNull()
    }

    /** r41 #12: 输入/截图前唤醒虚拟屏；返回唤醒尝试后的 display state。 */
    override fun wakeDisplay(displayId: Int): Int {
        if (!ownDisplay(displayId)) return Display.STATE_UNKNOWN
        val before = getDisplayState(displayId)
        // 和主屏同一个电源组时，唤醒锁会把用户的主屏点亮，只如实返回睡眠状态
        if (!DisplayPowerPolicy.isAsleep(before) || !hasOwnDisplayGroup(displayId)) return before
        // 睡着后 userActivity 不起作用，用带 ACQUIRE_CAUSES_WAKEUP 的 wake lock 只唤醒这块屏所在的显示组
        runCatching {
            val pm = powerManagerForDisplay(displayId) ?: run {
                Log.w(TAG, "wake lock($displayId) skipped: no display PowerManager")
                return before
            }
            @Suppress("DEPRECATION")
            val flags = PowerManager.SCREEN_BRIGHT_WAKE_LOCK or PowerManager.ACQUIRE_CAUSES_WAKEUP
            val lock = newWakeLockForDisplay(pm, flags, "qianwen:vscreen-wake:$displayId", displayId)
            lock.setReferenceCounted(false)
            try {
                lock.acquire(WAKE_TIMEOUT_MS)
                // 点亮是异步的，等睡眠迹象消失
                val deadline = SystemClock.uptimeMillis() + WAKE_TIMEOUT_MS
                while (
                    DisplayPowerPolicy.isAsleep(getDisplayState(displayId)) && SystemClock.uptimeMillis() < deadline
                ) {
                    SystemClock.sleep(WAKE_POLL_MS)
                }
            } finally {
                runCatching { lock.release() }
                    .onFailure { Log.w(TAG, "release wake lock($displayId) failed", it) }
            }
        }.onFailure { Log.w(TAG, "wake lock($displayId) failed", it) }
        pokeDisplay(displayId)
        val after = getDisplayState(displayId)
        Log.i(TAG, "display $displayId wake requested: state=$before -> $after")
        return after
    }

    private fun ownDisplay(displayId: Int): Boolean = synchronized(displays) { displayId in displays }

    @SuppressLint("PrivateApi")
    private fun setFullscreenWindowingMode(displayId: Int) {
        runCatching {
            val wm = Class.forName("android.view.WindowManagerGlobal")
                .getMethod("getWindowManagerService").invoke(null)!!
            wm.javaClass.getMethod("setWindowingMode", Int::class.javaPrimitiveType, Int::class.javaPrimitiveType)
                .invoke(wm, displayId, 1) // WINDOWING_MODE_FULLSCREEN
        }.onFailure {
            exec(arrayOf("wm", "set-display-windowing-mode", "-d", "$displayId", "1"))
        }
    }

    @SuppressLint("PrivateApi")
    private fun setImePolicy(displayId: Int) {
        runCatching {
            val wm = Class.forName("android.view.WindowManagerGlobal")
                .getMethod("getWindowManagerService").invoke(null)!!
            // DISPLAY_IME_POLICY_LOCAL: IME shows on the virtual display, not on the user's main screen
            wm.javaClass.getMethod("setDisplayImePolicy", Int::class.javaPrimitiveType, Int::class.javaPrimitiveType)
                .invoke(wm, displayId, 0)
        }
    }

    @SuppressLint("PrivateApi")
    private fun inputManager(): Any = runCatching {
        Class.forName("android.hardware.input.InputManagerGlobal").getMethod("getInstance").invoke(null)
    }.getOrNull() ?: Class.forName("android.hardware.input.InputManager").getMethod("getInstance").invoke(null)!!

    private fun inject(event: InputEvent, displayId: Int, mode: Int, targetUid: Int? = null): Boolean = try {
        pokeDisplay(displayId)
        event.javaClass.getMethod("setDisplayId", Int::class.javaPrimitiveType).invoke(event, displayId)
        val manager = inputManager()
        if (targetUid != null && Build.VERSION.SDK_INT >= 33) {
            try {
                manager.javaClass.getMethod(
                    "injectInputEvent", InputEvent::class.java, Int::class.javaPrimitiveType, Int::class.javaPrimitiveType
                ).invoke(manager, event, mode, targetUid) as Boolean
            } catch (e: NoSuchMethodException) {
                manager.javaClass.getMethod("injectInputEvent", InputEvent::class.java, Int::class.javaPrimitiveType)
                    .invoke(manager, event, mode) as Boolean
            }
        } else {
            manager.javaClass.getMethod("injectInputEvent", InputEvent::class.java, Int::class.javaPrimitiveType)
                .invoke(manager, event, mode) as Boolean
        }
    } catch (t: Throwable) {
        false
    }

    private fun targetUid(packageName: String?): Int? {
        if (Build.VERSION.SDK_INT < 33 || packageName.isNullOrEmpty()) return null
        return runCatching { context.packageManager.getPackageUid(packageName, 0) }.getOrNull()?.takeIf { it >= 0 }
    }

    override fun injectTap(displayId: Int, x: Int, y: Int): Boolean {
        if (!ownDisplay(displayId)) return false
        val now = SystemClock.uptimeMillis()
        val down = MotionEvent.obtain(now, now, MotionEvent.ACTION_DOWN, x.toFloat(), y.toFloat(), 0)
        val up = MotionEvent.obtain(now, now + 50, MotionEvent.ACTION_UP, x.toFloat(), y.toFloat(), 0)
        return try {
            down.source = InputDevice.SOURCE_TOUCHSCREEN
            up.source = InputDevice.SOURCE_TOUCHSCREEN
            if (!inject(down, displayId, 0)) {
                exec(arrayOf("input", "-d", "$displayId", "tap", "$x", "$y")).startsWith("exit=0")
            } else {
                val upOk = inject(up, displayId, 0)
                // r13: UP 注入失败时补发 CANCEL，避免虚拟屏留下一直按住的指针
                if (!upOk) injectCancel(displayId, now, SystemClock.uptimeMillis(), x.toFloat(), y.toFloat())
                upOk
            }
        } finally {
            down.recycle()
            up.recycle()
        }
    }

    private fun injectCancel(displayId: Int, downTime: Long, eventTime: Long, x: Float, y: Float) {
        val cancel = MotionEvent.obtain(downTime, eventTime, MotionEvent.ACTION_CANCEL, x, y, 0)
        try {
            cancel.source = InputDevice.SOURCE_TOUCHSCREEN
            inject(cancel, displayId, 0)
        } finally {
            cancel.recycle()
        }
    }

    override fun injectStroke(displayId: Int, xs: IntArray, ys: IntArray, times: LongArray): Boolean {
        if (!ownDisplay(displayId)) return false
        val n = times.size
        if (n < 2 || n > 1024 || xs.size != n || ys.size != n || times[0] != 0L || times.last() > 10_000L) return false
        val down = SystemClock.uptimeMillis()
        fun event(i: Int, action: Int): MotionEvent {
            val props = MotionEvent.PointerProperties().apply { id = 0; toolType = MotionEvent.TOOL_TYPE_FINGER }
            val coords = MotionEvent.PointerCoords().apply {
                x = xs[i].toFloat(); y = ys[i].toFloat(); pressure = 1f; size = 1f
            }
            return MotionEvent.obtain(
                down, down + times[i], action, 1, arrayOf(props), arrayOf(coords),
                0, 0, 1f, 1f, 0, 0, InputDevice.SOURCE_TOUCHSCREEN, 0
            )
        }
        fun send(i: Int, action: Int): Boolean {
            val wait = down + times[i] - SystemClock.uptimeMillis()
            if (wait > 0) SystemClock.sleep(wait)
            val e = event(i, action)
            return try { inject(e, displayId, 0) } finally { e.recycle() }
        }
        if (!send(0, MotionEvent.ACTION_DOWN)) {
            return exec(
                arrayOf("input", "-d", "$displayId", "swipe", "${xs[0]}", "${ys[0]}", "${xs[n - 1]}", "${ys[n - 1]}", "${times.last()}")
            ).startsWith("exit=0")
        }
        for (i in 1 until n - 1) send(i, MotionEvent.ACTION_MOVE)
        val upOk = send(n - 1, MotionEvent.ACTION_UP)
        if (!upOk) injectCancel(displayId, down, SystemClock.uptimeMillis(), xs[n - 1].toFloat(), ys[n - 1].toFloat())
        return upOk
    }

    override fun injectKey(displayId: Int, keyCode: Int, packageName: String?): Boolean {
        if (!ownDisplay(displayId)) return false
        val uid = targetUid(packageName)
        val now = SystemClock.uptimeMillis()
        val down = KeyEvent(now, now, KeyEvent.ACTION_DOWN, keyCode, 0, 0, -1, 0, 0, InputDevice.SOURCE_KEYBOARD)
        // keys route by input focus: target the launched app's uid so BACK reaches the virtual screen
        if (!inject(down, displayId, 1, uid)) {
            return exec(arrayOf("input", "-d", "$displayId", "keyevent", "$keyCode")).startsWith("exit=0")
        }
        if (inject(KeyEvent.changeAction(down, KeyEvent.ACTION_UP), displayId, 1, uid)) return true
        // r13: 用新的 KeyEvent 重试一次 UP，不要复用已经注入过的事件对象
        return inject(KeyEvent.changeAction(down, KeyEvent.ACTION_UP), displayId, 1, uid)
    }

    override fun injectCtrlV(displayId: Int, packageName: String?): Boolean {
        if (!ownDisplay(displayId)) return false
        val uid = targetUid(packageName)
        val now = SystemClock.uptimeMillis()
        val meta = KeyEvent.META_CTRL_ON or KeyEvent.META_CTRL_LEFT_ON
        fun event(code: Int, action: Int, modifiers: Int) = KeyEvent(
            now, SystemClock.uptimeMillis(), action, code, 0, modifiers, -1, 0, 0, InputDevice.SOURCE_KEYBOARD
        )
        var ctrlDown = false
        return try {
            if (!inject(event(KeyEvent.KEYCODE_CTRL_LEFT, KeyEvent.ACTION_DOWN, 0), displayId, 1, uid)) return false
            ctrlDown = true
            if (!inject(event(KeyEvent.KEYCODE_V, KeyEvent.ACTION_DOWN, meta), displayId, 1, uid)) return false
            inject(event(KeyEvent.KEYCODE_V, KeyEvent.ACTION_UP, meta), displayId, 1, uid)
        } finally {
            if (ctrlDown) inject(event(KeyEvent.KEYCODE_CTRL_LEFT, KeyEvent.ACTION_UP, 0), displayId, 1, uid)
        }
    }

    override fun injectText(displayId: Int, text: String, packageName: String?): Boolean {
        if (!ownDisplay(displayId)) return false
        if (text.any { it.code > 127 }) return false // non-ASCII handled app-side via clipboard paste
        val events = KeyCharacterMap.load(KeyCharacterMap.VIRTUAL_KEYBOARD).getEvents(text.toCharArray())
            ?: return false
        if (events.isEmpty()) return false
        val uid = targetUid(packageName)
        for (event in events) {
            event.source = InputDevice.SOURCE_KEYBOARD
            if (!inject(event, displayId, 2, uid)) return false
        }
        return true
    }

    // ---- r8: task-level launch + move-back to main (Mika ShellLaunchOps/ShellTaskOps parity) ----

    private val taskManager: Any by lazy {
        Class.forName("android.app.ActivityTaskManager").getMethod("getService").invoke(null)!!
    }
    private val taskInfo: Class<*> by lazy { Class.forName("android.app.TaskInfo") }
    private val wctClass: Class<*> by lazy { Class.forName("android.window.WindowContainerTransaction") }

    /** IActivityTaskManager.getTasks; API33+ has a displayId overload, older: filter by TaskInfo.displayId. */
    private fun tasksOn(displayId: Int): List<Any> {
        val methods = taskManager.javaClass.methods.filter { it.name == "getTasks" }
        val withDisplay = methods.firstOrNull { it.parameterTypes.size == 4 }
        val rows = (
            if (withDisplay != null) withDisplay.invoke(taskManager, 64, false, false, displayId)
            else methods.first { it.parameterTypes.size == 3 }.invoke(taskManager, 64, false, false)
            ) as List<*>
        val displayField = taskInfo.getField("displayId")
        val all = rows.filterNotNull()
        if (displayId < 0) return all
        return all.filter { displayField.getInt(it) == displayId }
    }

    private fun packagesOf(row: Any): List<String> =
        listOf("topActivity", "baseActivity").mapNotNull {
            runCatching { (taskInfo.getField(it).get(row) as? ComponentName)?.packageName }.getOrNull()
        }.distinct()

    private fun taskToken(row: Any): Any? = runCatching { taskInfo.getField("token").get(row) }.getOrNull()

    /** The package has a visible task on the main screen: the user is using it, never disturb. */
    private fun inUseOnMainScreen(packageName: String): Boolean {
        val visibleField = runCatching { taskInfo.getField("isVisible") }.getOrNull()
        return tasksOn(0).withIndex().any { (index, row) ->
            packageName in packagesOf(row) && (visibleField?.getBoolean(row) ?: (index == 0))
        }
    }

    /** WindowContainerTransaction via IWindowOrganizerController.applyTransaction (Mika transact). */
    private fun transact(build: (Any) -> Unit): Boolean = try {
        val wct = wctClass.getConstructor().newInstance()
        build(wct)
        val controller = taskManager.javaClass.getMethod("getWindowOrganizerController").invoke(taskManager)!!
        controller.javaClass.methods.first { it.name == "applyTransaction" && it.parameterTypes.size == 1 }
            .invoke(controller, wct)
        true
    } catch (t: Throwable) {
        false
    }

    private fun wctCall(wct: Any, method: String, token: Any, flag: Boolean) {
        wctClass.getMethod(method, IBinder::class.java, Boolean::class.javaPrimitiveType).invoke(wct, token, flag)
    }

    /** IActivityTaskManager.moveRootTaskToDisplay; fallback am display move-stack (same call). */
    private fun moveRoot(taskId: Int, displayId: Int): Boolean = try {
        taskManager.javaClass.getMethod(
            "moveRootTaskToDisplay", Int::class.javaPrimitiveType, Int::class.javaPrimitiveType
        ).invoke(taskManager, taskId, displayId)
        true
    } catch (t: Throwable) {
        exec(arrayOf("am", "display", "move-stack", "$taskId", "$displayId")).startsWith("exit=0")
    }

    /**
     * Mika keepBehind: hide the task, move it to the main display (system always puts it on top,
     * hidden means no focus / no pause of the user's foreground app), then reorder to back and
     * unhide in ONE transaction. The task stays in recents: opening the app resumes the AI's page.
     * r9: if the WCT hide path is unavailable on this ROM, fall back to a PLAIN move so the task
     * still survives (it pops to front once) instead of dying with the display.
     * Returns kept / moved_plain / closed.
     */
    private fun keepBehind(row: Any): String {
        val id = taskInfo.getField("taskId").getInt(row)
        val token = taskToken(row)
        val hidden = token != null && transact { w -> wctCall(w, "setHidden", token, true) }
        if (!moveRoot(id, 0)) {
            if (hidden) transact { w -> wctCall(w, "setHidden", token!!, false) }
            return "closed"
        }
        if (hidden) {
            val placed = transact { w ->
                wctCall(w, "reorder", token!!, false)
                wctCall(w, "setHidden", token, false)
            }
            if (!placed) transact { w -> wctCall(w, "setHidden", token!!, false) }
            return "kept"
        }
        if (token != null) transact { w -> wctCall(w, "reorder", token, false) }
        return "moved_plain"
    }

    /** r9: after moving, make sure the task really settled at the back of the main screen. */
    private fun settleBehind(ids: List<Int>) {
        val idField = taskInfo.getField("taskId")
        val visibleField = runCatching { taskInfo.getField("isVisible") }.getOrNull()
        repeat(3) {
            val front = tasksOn(0).filter { row ->
                idField.getInt(row) in ids && (visibleField?.getBoolean(row) ?: false)
            }
            if (front.isEmpty()) return
            for (row in front) {
                taskToken(row)?.let { t -> transact { w -> wctCall(w, "reorder", t, false) } }
            }
            SystemClock.sleep(300)
        }
    }

    private fun taskLandscape(row: Any): Boolean? {
        // 先看应用窗口实际 letterbox 比例（横屏显示里竖排内容也能识别出来），再退回 task 配置朝向
        val compatLandscape = runCatching {
            val compat = taskInfo.getField("appCompatTaskInfo").get(row) ?: return@runCatching null
            val cls = compat.javaClass
            val letterboxed = cls.getField("topActivityBoundsLetterboxed").getBoolean(compat)
            if (!letterboxed) return@runCatching null
            val width = cls.getField("topActivityLetterboxWidth").getInt(compat)
            val height = cls.getField("topActivityLetterboxHeight").getInt(compat)
            if (width > 0 && height > 0 && width != height) width > height else null
        }.getOrNull()
        if (compatLandscape != null) return compatLandscape
        val configOrientation = runCatching {
            val config = taskInfo.getField("configuration").get(row)
            config.javaClass.getField("orientation").getInt(config)
        }.getOrNull()
        return VirtualScreenLaunchPolicy.orientationLandscape(configOrientation ?: -1)
    }

    private fun manifestLandscape(row: Any): Boolean? {
        val info = runCatching { taskInfo.getField("topActivityInfo").get(row) as? ActivityInfo }.getOrNull()
            ?: return null
        return VirtualScreenLaunchPolicy.fixedManifestLandscape(info.screenOrientation)
    }

    private fun shouldResetTaskForDisplay(row: Any, expectedLandscape: Boolean?): Boolean =
        VirtualScreenLaunchPolicy.shouldResetStaleOrientation(
            taskLandscape = taskLandscape(row),
            expectedLandscape = expectedLandscape,
            manifestLandscape = manifestLandscape(row),
        )

    private fun removeTaskForReset(row: Any, reason: String): Boolean {
        val id = runCatching { taskInfo.getField("taskId").getInt(row) }.getOrNull() ?: return false
        val ok = removeTaskById(id)
        requestedOrientations.remove(id)
        Log.i(TAG, "reset stale task $id ($reason): removed=$ok")
        return ok
    }

    private fun startOnDisplay(displayId: Int, component: ComponentName): String = exec(
        arrayOf(
            "am", "start", "--display", "$displayId",
            "-n", component.flattenToString(),
            "-f", "0x10000000",
            "--windowingMode", "1",
        )
    )

    private fun waitForTask(displayId: Int, packageName: String, timeoutMs: Long): Any? {
        val deadline = SystemClock.uptimeMillis() + timeoutMs
        while (true) {
            val row = tasksOn(displayId).firstOrNull { packageName in packagesOf(it) }
            if (row != null) return row
            if (SystemClock.uptimeMillis() >= deadline) return null
            SystemClock.sleep(40)
        }
    }

    /**
     * #31: launch 复用旧 task 后，如果旧任务仍把上一次屏幕的朝向带进新屏，就移除它、
     * 把屏旋回 create 朝向，再用干净 task 重开一次；应用自己固定为另一朝向时不动。
     */
    private fun resetStaleLaunchIfNeeded(
        displayId: Int,
        packageName: String,
        expectedLandscape: Boolean?,
    ): Boolean {
        if (expectedLandscape == null) return false
        var row = waitForTask(displayId, packageName, 350)
        var mismatch = row != null && shouldResetTaskForDisplay(row, expectedLandscape)
        if (!mismatch) {
            // 任务配置更新/转屏可能稍晚一拍；再看一次系统实际 rotation，横竖翻转也算残留
            SystemClock.sleep(140)
            row = tasksOn(displayId).firstOrNull { packageName in packagesOf(it) } ?: row
            if (row != null) {
                mismatch = shouldResetTaskForDisplay(row, expectedLandscape)
                if (!mismatch) {
                    val displayedLandscape = runCatching {
                        val display = displayManager.getDisplay(displayId)
                        val rotation = display?.rotation ?: 0
                        if (rotation % 2 == 0) expectedLandscape else !expectedLandscape
                    }.getOrNull()
                    mismatch = VirtualScreenLaunchPolicy.shouldResetStaleOrientation(
                        taskLandscape = displayedLandscape,
                        expectedLandscape = expectedLandscape,
                        manifestLandscape = manifestLandscape(row),
                    )
                }
            }
        }
        if (!mismatch || row == null) return false
        val target = if (expectedLandscape) "landscape" else "portrait"
        if (!removeTaskForReset(row, "orientation!=$target display=$displayId")) return false
        applyDisplayRotation(displayId, 0)
        val goneDeadline = SystemClock.uptimeMillis() + 400
        while (SystemClock.uptimeMillis() < goneDeadline) {
            if (tasksOn(displayId).none { packageName in packagesOf(it) }) break
            SystemClock.sleep(40)
        }
        SystemClock.sleep(80)
        return true
    }

    override fun startApp(displayId: Int, packageName: String): Int {
        if (!ownDisplay(displayId)) return 3
        return try {
            if (inUseOnMainScreen(packageName)) return 1
            val expectedLandscape = displayLandscape[displayId]
            val existingOnMain = tasksOn(0).filter { packageName in packagesOf(it) }
            // r32 VR-3: 记录该包在 Agent 启动前是否已在主屏 recents/后台存在（用户本来就在用）
            val existedBeforeLaunch = existingOnMain.isNotEmpty()
            // #31: 旧任务方向与新屏 create 几何冲突时先丢掉，避免把上次屏幕朝向带进来
            if (expectedLandscape != null) {
                for (row in existingOnMain) {
                    if (shouldResetTaskForDisplay(row, expectedLandscape)) {
                        removeTaskForReset(
                            row,
                            "pre-launch orientation!=${if (expectedLandscape) "landscape" else "portrait"} display=$displayId",
                        )
                    }
                }
            }
            val reusedExisting = tasksOn(0).any { packageName in packagesOf(it) }
            // unhide tasks a previous finish left hidden on main (Mika resumeKept equivalent)
            for (row in tasksOn(0)) {
                if (packageName in packagesOf(row)) {
                    taskToken(row)?.let { t -> transact { w -> wctCall(w, "setHidden", t, false) } }
                }
            }
            val component = context.packageManager.getLaunchIntentForPackage(packageName)?.component ?: return 2
            // NEW_TASK only (no MULTIPLE_TASK): an existing background task reparents to this display,
            // so there is exactly one task and finishDisplay can hand it back to the main screen.
            var out = startOnDisplay(displayId, component)
            if (out.startsWith("exit=0") && reusedExisting) {
                if (resetStaleLaunchIfNeeded(displayId, packageName, expectedLandscape)) {
                    out = startOnDisplay(displayId, component)
                }
            }
            if (out.startsWith("exit=0")) {
                if (existedBeforeLaunch) {
                    val set = preExistingPackages.computeIfAbsent(displayId) {
                        java.util.Collections.newSetFromMap(java.util.concurrent.ConcurrentHashMap<String, Boolean>())
                    }
                    set.add(packageName)
                }
                0
            } else 3
        } catch (t: Throwable) {
            3
        }
    }

    /** r32 VR-4: 主屏当前最顶层可见任务的包名，用于比较用户是否切走了 App。 */
    private fun mainForegroundPackage(): String {
        val rows = runCatching { tasksOn(0) }.getOrDefault(emptyList())
        val visibleField = runCatching { taskInfo.getField("isVisible") }.getOrNull()
        val row = rows.firstOrNull { visibleField?.getBoolean(it) != false } ?: rows.firstOrNull()
        return row?.let { packagesOf(it).firstOrNull() }.orEmpty()
    }

    /** r32 VR-3: 从 recents 移除/结束 task；反射 removeTask 失败再用 am 兜底。 */
    private fun removeTaskById(taskId: Int): Boolean {
        val methods = runCatching {
            taskManager.javaClass.methods.filter {
                it.name == "removeTask" || it.name == "removeTaskWithFlags"
            }
        }.getOrDefault(emptyList())
        for (method in methods) {
            val ok = runCatching {
                method.isAccessible = true
                when (method.parameterTypes.size) {
                    1 -> method.invoke(taskManager, taskId)
                    2 -> method.invoke(taskManager, taskId, 0)
                    else -> return@runCatching false
                }
                true
            }.getOrDefault(false)
            if (ok) return true
        }
        return exec(arrayOf("am", "stack", "remove", "$taskId")).startsWith("exit=0") ||
            exec(arrayOf("am", "task", "remove", "$taskId")).startsWith("exit=0")
    }

    /**
     * r32 VR-3: Agent 新开的跑腿 App 先按 keepBehind 挪到主屏后台再 finish，不留在 recents；
     * remove 失败则送回虚拟屏随 release 销毁，保证不污染用户最近任务。
     */
    private fun retireTask(row: Any, displayId: Int): String {
        val id = taskInfo.getField("taskId").getInt(row)
        val kept = keepBehind(row)
        if (kept == "closed") return "closed"
        if (removeTaskById(id)) return "finished"
        val token = taskToken(row)
        if (token != null) transact { w -> wctCall(w, "setHidden", token, true) }
        moveRoot(id, displayId)
        return "closed"
    }

    /** r36 VR-9: 主屏当前可见任务数；拿不到任务信息时返回 0，由调用方按分屏歧义 fail-closed。 */
    private fun mainVisibleTaskCount(): Int {
        val rows = tasksOn(0)
        if (rows.isEmpty()) return 0
        val visibleField = runCatching { taskInfo.getField("isVisible") }.getOrNull() ?: return 1
        return rows.count { runCatching { visibleField.getBoolean(it) }.getOrDefault(true) }
    }

    override fun finishDisplay(displayId: Int, flags: Int): String {
        if (!ownDisplay(displayId)) return "display not owned"
        val mainFgBefore = mainForegroundAtCreate[displayId].orEmpty()
        val guardOn = (flags and HandoffPolicy.FLAG_FOCUS_GUARD) != 0
        // r36 VR-9: topResumedActivity 切换期会抖动——双采样，中间隔 300ms；两次不一致直接 fail-closed
        val sample1 = runCatching { mainForegroundPackage() }.getOrDefault("")
        val sample2 = if (guardOn) {
            runCatching { Thread.sleep(300L) }
            runCatching { mainForegroundPackage() }.getOrDefault("")
        } else {
            sample1
        }
        val mainFgSamples = if (guardOn) listOf(sample1, sample2) else listOf(sample1)
        val targetPackages = runCatching {
            tasksOn(displayId).flatMap { packagesOf(it) }.toSet()
        }.getOrDefault(emptySet())
        // r41 #8: 先用空 MainState 做纯逻辑预判；只有可能移交时才去读主屏节点树，
        // 避免主线程被卡死，也避免主屏没被切走时还要读 RikkaHub 自己的窗口。
        val predecision = HandoffPolicy.decideHandoff(
            mainForegroundAtCreate = mainFgBefore,
            foregroundSamples = mainFgSamples,
            handoffPackages = targetPackages,
            mainState = HandoffPolicy.MainState(),
            flags = flags,
        )
        val mainState = if (guardOn && predecision.allow) {
            val visibleTasks = runCatching { mainVisibleTaskCount() }.getOrDefault(0)
            ScreenInspect.mainScreenState().copy(splitAmbiguous = visibleTasks != 1)
        } else {
            HandoffPolicy.MainState()
        }
        val decision = if (guardOn && predecision.allow) {
            HandoffPolicy.decideHandoff(
                mainForegroundAtCreate = mainFgBefore,
                foregroundSamples = mainFgSamples,
                handoffPackages = targetPackages,
                mainState = mainState,
                flags = flags,
            )
        } else {
            predecision
        }
        val fates = mutableListOf<String>()
        if (!decision.allow) {
            // VR-4 / VR-9: 静默销毁；VR-8: app 任务同样走 retire 出口，不能只在 recents 里留个 discarded
            val preExisting = preExistingPackages[displayId]?.toSet().orEmpty()
            val movedIds = mutableListOf<Int>()
            try {
                val idField = taskInfo.getField("taskId")
                val typeField = runCatching { taskInfo.getField("topActivityType") }.getOrNull()
                for (row in tasksOn(displayId)) {
                    val id = idField.getInt(row)
                    val packages = packagesOf(row)
                    val pkgs = packages.joinToString("/").ifEmpty { "task$id" }
                    val type = runCatching { typeField?.getInt(row) }.getOrNull()
                    val standard = type == null || type == 0 || type == 1
                    // r41 #7: 主屏原本在用、只是被 AI 借来在副屏打开的应用，跳过移交也要还给主屏后台
                    val wasOnMainBeforeLaunch = packages.any { it in preExisting }
                    val exit = HandoffPolicy.taskExit(
                        handoff = false, standard = standard,
                        wasOnMainBeforeLaunch = wasOnMainBeforeLaunch, flags = flags,
                    )
                    val op = when (exit) {
                        HandoffPolicy.TaskExit.KEEP_BEHIND -> keepBehind(row)
                        HandoffPolicy.TaskExit.RETIRE_FINISH,
                        HandoffPolicy.TaskExit.DISCARD_RETIRE -> retireTask(row, displayId)
                        HandoffPolicy.TaskExit.CLOSE -> ""
                    }
                    val fate = HandoffPolicy.taskFateLabel(exit, op)
                    fates += "$pkgs#$id:$fate"
                    if (exit == HandoffPolicy.TaskExit.KEEP_BEHIND && fate != "closed") movedIds += id
                }
                settleBehind(movedIds)
            } catch (t: Throwable) {
                fates += "inspect_failed:${t.javaClass.simpleName}"
            }
            releaseDisplay(displayId)
            val reason = decision.reason.name.lowercase()
            return "handoff=skipped($reason:${mainFgBefore.ifEmpty { "?" }}->" +
                "${decision.mainForegroundNow.ifEmpty { "?" }}); " +
                "fates=${fates.joinToString(",").ifEmpty { "-" }}"
        }
        // VR-2: 销毁前整理落地页——等 idle、关弹窗/权限框/广告、滚回顶部
        var cleanupSummary = ""
        val cleanupFlags = flags and HandoffPolicy.FLAGS_CLEANUP
        if (cleanupFlags != 0) {
            val cleanup = ScreenInspect.handoffCleanup(
                displayId,
                cleanupFlags,
                back = { injectKey(displayId, KeyEvent.KEYCODE_BACK, null) },
                swipe = { x1, y1, x2, y2 ->
                    injectStroke(
                        displayId,
                        intArrayOf(x1, x2),
                        intArrayOf(y1, y2),
                        longArrayOf(0L, 300L),
                    )
                },
            )
            cleanupSummary = cleanup.summary()
        }
        val movedIds = mutableListOf<Int>()
        val notes = mutableListOf<String>()
        val preExisting = preExistingPackages[displayId]?.toSet().orEmpty()
        try {
            val idField = taskInfo.getField("taskId")
            val typeField = runCatching { taskInfo.getField("topActivityType") }.getOrNull()
            for (row in tasksOn(displayId)) {
                val id = idField.getInt(row)
                val packages = packagesOf(row)
                val pkgs = packages.joinToString("/").ifEmpty { "task$id" }
                val type = runCatching { typeField?.getInt(row) }.getOrNull()
                // undefined/standard = app pages; home/recents/assistant die with the display
                val standard = type == null || type == 0 || type == 1
                val wasOnMainBeforeLaunch = packages.any { it in preExisting }
                val exit = HandoffPolicy.taskExit(handoff = true, standard, wasOnMainBeforeLaunch, flags)
                val op = when (exit) {
                    HandoffPolicy.TaskExit.KEEP_BEHIND -> keepBehind(row)
                    HandoffPolicy.TaskExit.RETIRE_FINISH -> retireTask(row, displayId)
                    HandoffPolicy.TaskExit.DISCARD_RETIRE -> retireTask(row, displayId)
                    HandoffPolicy.TaskExit.CLOSE -> ""
                }
                val fate = HandoffPolicy.taskFateLabel(exit, op)
                fates += "$pkgs#$id:$fate"
                if (exit == HandoffPolicy.TaskExit.KEEP_BEHIND && fate != "closed") movedIds += id
            }
            settleBehind(movedIds)
        } catch (t: Throwable) {
            notes += "inspect failed: ${t.javaClass.simpleName}: ${t.message}"
        }
        releaseDisplay(displayId)
        // r9: post-verify the moved tasks survived the display removal and where they are now
        try {
            val idField = taskInfo.getField("taskId")
            val displayField = taskInfo.getField("displayId")
            val visibleField = runCatching { taskInfo.getField("isVisible") }.getOrNull()
            val alive = tasksOn(-1).filter { idField.getInt(it) in movedIds }
            // r9: belt-and-braces unhide on main; a task left hidden is skipped by launcher task
            // lookup, which would make the user's next icon tap create a fresh home-page task
            for (row in alive) {
                if (displayField.getInt(row) == 0) {
                    taskToken(row)?.let { t -> transact { w -> wctCall(w, "setHidden", t, false) } }
                }
            }
            val post = movedIds.map { id ->
                val row = alive.firstOrNull { idField.getInt(it) == id }
                if (row == null) "$id:GONE"
                else "$id@d${displayField.getInt(row)}/vis=${visibleField?.getBoolean(row) ?: "?"}"
            }
            if (post.isNotEmpty()) notes += "post=${post.joinToString(",")}"
        } catch (t: Throwable) {
            notes += "post-check failed: ${t.javaClass.simpleName}"
        }
        return "handoff=yes(main_fg=${mainFgBefore.ifEmpty { "?" }}->${decision.mainForegroundNow.ifEmpty { "?" }})" +
            (if (cleanupSummary.isEmpty()) "" else "; cleanup=$cleanupSummary") +
            "; fates=${fates.joinToString(",").ifEmpty { "-" }}" +
            if (notes.isEmpty()) "" else "; ${notes.joinToString("; ")}"
    }

    override fun listTasks(): String = try {
        val idField = taskInfo.getField("taskId")
        val displayField = taskInfo.getField("displayId")
        val visibleField = runCatching { taskInfo.getField("isVisible") }.getOrNull()
        val topField = runCatching { taskInfo.getField("topActivity") }.getOrNull()
        tasksOn(-1).joinToString("\n") { row ->
            val top = runCatching { (topField?.get(row) as? ComponentName)?.flattenToShortString() }.getOrNull()
            "display=${displayField.getInt(row)} task=${idField.getInt(row)} " +
                "pkg=${packagesOf(row).joinToString("/")} visible=${visibleField?.getBoolean(row) ?: "?"} top=$top"
        }.ifEmpty { "no tasks" }
    } catch (t: Throwable) {
        "error: ${t.javaClass.simpleName}: ${t.message}"
    }

    override fun exec(cmd: Array<String>): String {
        return try {
            val process = ProcessBuilder(cmd.toList()).redirectErrorStream(true).start()
            // r13: 后台线程持续排空输出，主线程按 10 秒超时等待；子命令卡住时不再被 readBytes() 永久阻塞
            val out = StringBuilder()
            val drain = Thread {
                runCatching {
                    process.inputStream.bufferedReader(Charsets.UTF_8).use { reader ->
                        val buf = CharArray(4096)
                        while (true) {
                            val n = reader.read(buf)
                            if (n < 0) break
                            synchronized(out) {
                                if (out.length < 8000) out.append(buf, 0, n)
                            }
                        }
                    }
                }
            }.apply {
                isDaemon = true
                start()
            }
            val finished = process.waitFor(10, TimeUnit.SECONDS)
            if (!finished) {
                process.destroyForcibly()
                process.waitFor(2, TimeUnit.SECONDS)
            }
            drain.join(500)
            val output = synchronized(out) { out.toString().take(4000) }
            if (!finished) "exit=-1\ntimeout\n$output" else "exit=${process.exitValue()}\n$output"
        } catch (t: Throwable) {
            "exit=-1\n${t.javaClass.simpleName}: ${t.message}"
        }
    }
}
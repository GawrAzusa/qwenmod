package me.rerere.rikkahub.service

import android.app.role.RoleManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import android.view.KeyEvent
import android.widget.Toast
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import me.rerere.asr.ASRProviderSetting
import me.rerere.asr.providers.SenseVoiceModelManager
import me.rerere.asr.providers.SenseVoiceModelState
import me.rerere.asr.providers.TinyAsrModelManager
import me.rerere.asr.providers.TinyAsrModelState
import me.rerere.asr.providers.prepareAndroidOnDeviceModel
import me.rerere.rikkahub.AppScope
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.datastore.Settings as AppSettings
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.datastore.getCurrentAssistant
import me.rerere.rikkahub.data.datastore.getSelectedASRProvider
import me.rerere.rikkahub.phoneuse.isPhoneUseCheckedInSystem
import rikka.shizuku.Shizuku
import kotlin.uuid.Uuid

private const val TAG = "FloatingWake"
private const val SHIZUKU_WAKE_REQUEST_CODE = 1004
internal class WakeFailure(@androidx.annotation.StringRes val reason: Int) : IllegalStateException()
private const val CHORD_HOLD_MS = 350L
private const val CHORD_TRIGGER_DEBOUNCE_MS = 1_200L
private const val SHIZUKU_RETRY_MS = 12_000L

// Shizuku.newProcess 在 api 13.x 是私有方法，和 ShizukuShellTool / VirtualScreenManager 一样反射调用
private val shizukuNewProcess by lazy {
    Shizuku::class.java.getDeclaredMethod(
        "newProcess", Array<String>::class.java, Array<String>::class.java, String::class.java
    ).apply { isAccessible = true }
}

// 只监听带音量键的 input 设备，避免 getevent 输出全屏触摸事件造成持续耗电
private const val VOLUME_EVENT_SCRIPT =
    "for d in /dev/input/event*; do " +
        "timeout 2 getevent -l -p \"\$d\" 2>/dev/null | grep -qE 'KEY_VOLUME(UP|DOWN)' && set -- \"\$@\" \"\$d\"; " +
        "done; [ \"\$#\" -gt 0 ] && exec getevent -l -t \"\$@\""

internal fun shouldAutoListenOnWake(
    autoListenPref: Boolean,
    hasSelectedAsrProvider: Boolean,
    continuousVoicePref: Boolean = false,
): Boolean = (autoListenPref || continuousVoicePref) && hasSelectedAsrProvider

/** MOD r18.6: 组合键唤起悬浮小窗的本地偏好。 */
internal object FloatingWakePrefs {
    private const val PREFS = "floating_wake_prefs"
    private const val KEY_ENABLED = "enabled"
    private const val KEY_VOICE_REPLY_ENABLED = "voice_reply_enabled"
    private const val KEY_CONTINUOUS_VOICE_ENABLED = "continuous_voice_enabled"
    private const val KEY_AUTO_LISTEN_ON_WAKE = "auto_listen_on_wake"
    private const val KEY_USE_SYSTEM_ASSISTANT = "use_system_assistant"
    private const val KEY_CUSTOM_CONVERSATION = "custom_conversation_id"
    private const val KEY_AUTO_CONVERSATION_PREFIX = "auto_conversation_"
    private const val KEY_POWER_CONVERSATION_PREFIX = "power_conversation_"

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun voiceReplyEnabled(context: Context): Boolean? = prefs(context).let {
        if (it.contains(KEY_VOICE_REPLY_ENABLED)) it.getBoolean(KEY_VOICE_REPLY_ENABLED, false) else null
    }

    fun setVoiceReplyEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_VOICE_REPLY_ENABLED, enabled).apply()
    }

    fun isContinuousVoiceEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_CONTINUOUS_VOICE_ENABLED, false)

    fun setContinuousVoiceEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_CONTINUOUS_VOICE_ENABLED, enabled).apply()
    }

    fun isAutoListenOnWake(context: Context): Boolean =
        prefs(context).getBoolean(KEY_AUTO_LISTEN_ON_WAKE, true)

    fun setAutoListenOnWake(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_AUTO_LISTEN_ON_WAKE, enabled).apply()
    }

    fun isEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_ENABLED, true)

    fun setEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_ENABLED, enabled).apply()
    }

    /** r18.8: 是否响应系统默认数字助理入口；关闭后只走音量加 + 音量减 */
    fun isSystemAssistantEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_USE_SYSTEM_ASSISTANT, true)

    fun setSystemAssistantEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_USE_SYSTEM_ASSISTANT, enabled).apply()
        FloatingWakeVoiceInteractionService.syncInvocationEffect()
    }

    /** 用户在设置里指定的任意已有对话；null 表示使用按助手固定的默认「小窗模式」对话 */
    fun customConversationId(context: Context): Uuid? =
        prefs(context).getString(KEY_CUSTOM_CONVERSATION, null)
            ?.let { runCatching { Uuid.parse(it) }.getOrNull() }

    fun setCustomConversationId(context: Context, id: Uuid?) {
        val prefs = prefs(context)
        prefs.edit().apply {
            if (id == null) remove(KEY_CUSTOM_CONVERSATION) else putString(KEY_CUSTOM_CONVERSATION, id.toString())
            // An explicit change in Settings supersedes any previous power-button rotation.
            prefs.all.keys.filter { it.startsWith(KEY_POWER_CONVERSATION_PREFIX) }.forEach { remove(it) }
        }.apply()
    }

    fun powerConversationId(context: Context, assistantId: Uuid): Uuid? =
        prefs(context).getString(KEY_POWER_CONVERSATION_PREFIX + assistantId, null)?.let { Uuid.parse(it) }

    fun setPowerConversationId(context: Context, assistantId: Uuid, id: Uuid) {
        prefs(context).edit().putString(KEY_POWER_CONVERSATION_PREFIX + assistantId, id.toString()).apply()
    }

    /** 每个助手固定一个默认小窗对话，首次用到时生成，后续复用 */
    fun autoConversationId(context: Context, assistantId: Uuid): Uuid {
        val prefs = prefs(context)
        val key = KEY_AUTO_CONVERSATION_PREFIX + assistantId
        val parsed = prefs.getString(key, null)?.let { runCatching { Uuid.parse(it) }.getOrNull() }
        if (parsed != null) return parsed
        val created = Uuid.random()
        prefs.edit().putString(key, created.toString()).apply()
        return created
    }
}

fun isShizukuServiceAlive(): Boolean =
    runCatching { Shizuku.pingBinder() }.getOrDefault(false)

fun isShizukuWakeReady(): Boolean {
    val binderAlive = isShizukuServiceAlive()
    if (!binderAlive) return false
    return runCatching {
        Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
    }.getOrDefault(false)
}

/** 在设置页开启组合键时调用：Shizuku 已运行但未授权时弹出授权框。 */
fun requestShizukuWakePermission(): Boolean {
    if (isShizukuWakeReady()) return true
    val binderAlive = isShizukuServiceAlive()
    if (binderAlive) {
        runCatching { Shizuku.requestPermission(SHIZUKU_WAKE_REQUEST_CODE) }
    }
    return false
}

fun isWakeAccessibilityFallbackEnabled(context: Context): Boolean =
    runCatching { isPhoneUseCheckedInSystem(context) }.getOrDefault(false)

/** 系统是否提供「默认数字助理」角色，以及本应用是否已被选中。ROM 阉割角色时为 UNSUPPORTED。 */
enum class AssistantRoleState { UNSUPPORTED, AVAILABLE, HELD }

fun assistantRoleState(context: Context): AssistantRoleState {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return AssistantRoleState.UNSUPPORTED
    val roleManager = context.getSystemService(RoleManager::class.java)
        ?: return AssistantRoleState.UNSUPPORTED
    val available = runCatching {
        roleManager.isRoleAvailable(RoleManager.ROLE_ASSISTANT)
    }.getOrDefault(false)
    if (!available) return AssistantRoleState.UNSUPPORTED
    val held = runCatching {
        roleManager.isRoleHeld(RoleManager.ROLE_ASSISTANT)
    }.getOrDefault(false)
    return if (held) AssistantRoleState.HELD else AssistantRoleState.AVAILABLE
}

/** 弹出系统的默认数字助理设置对话框；系统不支持该角色时返回 false，由设置页继续走音量组合键。 */
fun requestDefaultAssistantRole(context: Context): Boolean {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return false
    val roleManager = context.getSystemService(RoleManager::class.java) ?: return false
    if (!runCatching { roleManager.isRoleAvailable(RoleManager.ROLE_ASSISTANT) }.getOrDefault(false)) {
        return false
    }
    return runCatching {
        context.startActivity(roleManager.createRequestRoleIntent(RoleManager.ROLE_ASSISTANT))
        true
    }.onFailure {
        Log.w(TAG, "request assistant role failed", it)
    }.getOrDefault(false)
}

/**
 * 音量加 + 音量减同时按住约 0.35 秒触发。
 * 两条输入都喂到这里：Shizuku getevent（主）和无障碍 onKeyEvent（兜底），用时间戳去重避免一次按键触发两次。
 */
internal object VolumeChordWatcher {
    private val handler = Handler(Looper.getMainLooper())
    private val held = mutableSetOf<Int>()
    private var pending: Runnable? = null
    private var lastTriggerAt = 0L
    private var onTrigger: (() -> Unit)? = null

    fun setTrigger(block: () -> Unit) {
        onTrigger = block
    }

    fun onKey(code: Int, down: Boolean) {
        if (code != KeyEvent.KEYCODE_VOLUME_UP && code != KeyEvent.KEYCODE_VOLUME_DOWN) return
        handler.post { handleOnMain(code, down) }
    }

    private fun handleOnMain(code: Int, down: Boolean) {
        if (down) {
            if (!held.add(code)) return
            if (held.contains(KeyEvent.KEYCODE_VOLUME_UP) &&
                held.contains(KeyEvent.KEYCODE_VOLUME_DOWN) && pending == null
            ) {
                val runnable = Runnable {
                    pending = null
                    if (held.contains(KeyEvent.KEYCODE_VOLUME_UP) &&
                        held.contains(KeyEvent.KEYCODE_VOLUME_DOWN)
                    ) {
                        val now = SystemClock.elapsedRealtime()
                        if (now - lastTriggerAt >= CHORD_TRIGGER_DEBOUNCE_MS) {
                            lastTriggerAt = now
                            onTrigger?.invoke()
                        }
                    }
                }
                pending = runnable
                handler.postDelayed(runnable, CHORD_HOLD_MS)
            }
        } else {
            held.remove(code)
            if (!(held.contains(KeyEvent.KEYCODE_VOLUME_UP) &&
                    held.contains(KeyEvent.KEYCODE_VOLUME_DOWN))
            ) {
                pending?.let { handler.removeCallbacks(it) }
                pending = null
            }
        }
    }
}

/**
 * MOD r18.6: 组合键唤起现有悬浮小窗。
 * 默认进入按当前助手固定的「小窗模式」对话，设置里也可以指定任意已有对话；只做普通聊天，不自动读屏。
 */
class FloatingWakeController(
    private val context: Context,
    private val appScope: AppScope,
    private val tracker: ChatFloatingTracker,
    private val settingsStore: SettingsStore,
    private val lazyChatService: Lazy<ChatService>,
) {
    private val chatService by lazyChatService
    private val prewarmer = WakeConnectionPrewarmer()

    init {
        VolumeChordWatcher.setTrigger(::trigger)
        appScope.launch(Dispatchers.IO) { watchShizuku() }
        appScope.launch(Dispatchers.IO) {
            settingsStore.awaitLoaded()
            SenseVoiceModelManager.refresh(context)
            combine(settingsStore.settingsFlow, SenseVoiceModelManager.state) { settings, state ->
                if (state is SenseVoiceModelState.Ready) settings.getSelectedASRProvider() as? ASRProviderSetting.SenseVoice
                else null
            }.distinctUntilChanged().collectLatest { provider ->
                if (provider != null && SenseVoiceModelManager.isDownloaded(context)) {
                    try {
                        SenseVoiceModelManager.prewarm(context, provider)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        Log.w(TAG, "SenseVoice prewarm failed", e)
                    }
                }
            }
        }
        appScope.launch(Dispatchers.IO) {
            settingsStore.awaitLoaded()
            settingsStore.settingsFlow
                .map { it.getSelectedASRProvider() as? ASRProviderSetting.TinyAsr }
                .distinctUntilChanged()
                .collectLatest { provider ->
                    if (provider != null) TinyAsrModelManager.refresh(context, provider.language)
                }
        }
        appScope.launch(Dispatchers.IO) {
            settingsStore.awaitLoaded()
            combine(settingsStore.settingsFlow, TinyAsrModelManager.states) { settings, states ->
                val provider = settings.getSelectedASRProvider() as? ASRProviderSetting.TinyAsr
                if (provider != null && states[provider.language] is TinyAsrModelState.Ready) provider else null
            }.distinctUntilChanged().collectLatest { provider ->
                if (provider != null && TinyAsrModelManager.isDownloaded(context, provider.language)) {
                    try {
                        TinyAsrModelManager.prewarm(context, provider)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        Log.w(TAG, "TinyASR prewarm failed", e)
                    }
                }
            }
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) appScope.launch(Dispatchers.IO) {
            settingsStore.awaitLoaded()
            settingsStore.settingsFlow
                .map { it.getSelectedASRProvider() as? ASRProviderSetting.AndroidOnDevice }
                .distinctUntilChanged()
                .collectLatest { provider ->
                    if (provider?.preferGenAi == true) {
                        runCatching { prepareAndroidOnDeviceModel(provider) }.onFailure {
                            if (it is CancellationException) throw it
                            Log.w(TAG, "Local speech prewarm failed", it)
                        }
                    }
                }
        }
    }

    private suspend fun watchShizuku() {
        while (currentCoroutineContext().isActive) {
            val active = FloatingWakePrefs.isEnabled(context) &&
                settingsStore.awaitLoaded().displaySetting.enableFloatingChatWindow
            if (!active || !isShizukuWakeReady()) {
                delay(SHIZUKU_RETRY_MS)
                continue
            }
            val process = try {
                shizukuNewProcess.invoke(
                    null,
                    arrayOf("sh", "-c", VOLUME_EVENT_SCRIPT),
                    null,
                    null,
                ) as Process
            } catch (t: Throwable) {
                Log.w(TAG, "start volume key watcher failed", t)
                delay(SHIZUKU_RETRY_MS)
                continue
            }
            try {
                process.inputStream.bufferedReader().useLines { lines ->
                    lines.forEach(::parseGeteventLine)
                }
                process.waitFor()
            } catch (t: Throwable) {
                Log.w(TAG, "volume key watcher stopped", t)
            } finally {
                runCatching { process.destroy() }
            }
            delay(3_000)
        }
    }

    private fun parseGeteventLine(line: String) {
        val match = Regex("""KEY_(VOLUMEUP|VOLUMEDOWN)\b.*\b(DOWN|UP)\b""").find(line) ?: return
        val code = if (match.groupValues[1] == "VOLUMEUP") {
            KeyEvent.KEYCODE_VOLUME_UP
        } else {
            KeyEvent.KEYCODE_VOLUME_DOWN
        }
        VolumeChordWatcher.onKey(code, match.groupValues[2] == "DOWN")
    }

    /** Native assistant windows need neither FloatingX nor the volume chord or overlay permission. */
    suspend fun triggerFromAssistant(resumeConversationId: Uuid? = null): Uuid {
        val settings = awaitWakeSettings(
            entryEnabled = FloatingWakePrefs.isSystemAssistantEnabled(context),
            awaitLoaded = settingsStore::awaitLoaded,
        )
        prewarmer.onWake(context, settings)
        if (resumeConversationId != null) return resumeConversationId
        FloatingWakePrefs.powerConversationId(context, settings.getCurrentAssistant().id)?.let { return it }
        return FloatingWakePrefs.customConversationId(context) ?: defaultConversationId(settings).also {
            chatService.ensureFloatingWakeConversation(it, context.getString(R.string.assistant_wake_floating_title))
        }
    }

    /** Keep the volume shortcut's conversation and any pinned chat intact. */
    suspend fun startNewAssistantConversation(): Uuid {
        val settings = awaitWakeSettings(
            entryEnabled = FloatingWakePrefs.isSystemAssistantEnabled(context),
            awaitLoaded = settingsStore::awaitLoaded,
        )
        prewarmer.onWake(context, settings)
        val assistantId = settings.getCurrentAssistant().id
        return rotateAssistantConversation(
            initialize = { chatService.ensureFloatingWakeConversation(it, context.getString(R.string.assistant_wake_floating_title)) },
            select = { FloatingWakePrefs.setPowerConversationId(context, assistantId, it) },
        )
    }

    private fun defaultConversationId(settings: AppSettings) =
        FloatingWakePrefs.autoConversationId(context, settings.getCurrentAssistant().id)

    fun trigger() {
        if (!FloatingWakePrefs.isEnabled(context)) return
        appScope.launch {
            try {
                val settings = awaitWakeSettings(awaitLoaded = settingsStore::awaitLoaded)
                if (!settings.displaySetting.enableFloatingChatWindow || !Settings.canDrawOverlays(context)) {
                    Toast.makeText(context, R.string.floating_wake_need_window, Toast.LENGTH_SHORT).show()
                    return@launch
                }
                prewarmer.onWake(context, settings)
                val custom = FloatingWakePrefs.customConversationId(context)
                wakeLegacyConversation(
                    conversationId = custom ?: defaultConversationId(settings),
                    initialize = { if (custom == null) chatService.ensureFloatingWakeConversation(it, context.getString(R.string.assistant_wake_floating_title)) },
                    onFailure = { Log.w(TAG, "Failed to initialize default wake conversation", it) },
                    wake = tracker::wake,
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Volume wake failed", e)
                val reason = (e as? WakeFailure)?.reason ?: R.string.assistant_wake_floating_failed
                Toast.makeText(context, reason, Toast.LENGTH_SHORT).show()
            }
        }
    }
}

internal suspend fun rotateAssistantConversation(
    initialize: suspend (Uuid) -> Unit,
    select: (Uuid) -> Unit,
): Uuid {
    val id = Uuid.random()
    initialize(id)
    select(id)
    return id
}

internal suspend fun wakeLegacyConversation(
    conversationId: Uuid,
    initialize: suspend (Uuid) -> Unit,
    onFailure: (Exception) -> Unit,
    wake: (Uuid) -> Unit,
) {
    try {
        initialize(conversationId)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        onFailure(e)
    }
    wake(conversationId)
}

internal suspend fun awaitWakeSettings(
    entryEnabled: Boolean = true,
    awaitLoaded: suspend () -> AppSettings,
): AppSettings {
    if (!entryEnabled) throw WakeFailure(R.string.assistant_wake_entry_disabled)
    return withTimeoutOrNull(3_000L) { awaitLoaded() } ?: throw WakeFailure(R.string.assistant_wake_settings_timeout)
}
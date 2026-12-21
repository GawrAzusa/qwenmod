package me.rerere.rikkahub.data.ai.tools.local

import android.content.ComponentName
import android.content.Context
import android.media.AudioManager
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.os.SystemClock
import android.view.KeyEvent
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.service.PhoneNotificationListener

/**
 * MOD r20: 媒体控制工具。
 * 读取当前播放信息依赖「通知使用权」（NotificationListenerService 才能拿 MediaSessionManager activeSessions）；
 * 播放/暂停/上下曲/停止在没有会话或未授权时退回 AudioManager.dispatchMediaKeyEvent 媒体按键。
 */
internal fun buildMediaControlTool(context: Context): Tool = Tool(
    name = "media_control",
    description = """
        Inspect and control the music/video currently playing on the device.
        action=status returns the active media session (app, title, artist, album, playback state, position, duration, speed, supported controls).
        action=list_sessions lists all active media sessions.
        action=play/pause/toggle/next/previous/stop controls playback; action=seek requires position_ms (milliseconds).
        Reading title/state requires the special access "Notification access"; when it is not granted,
        status/list_sessions return error NO_PERMISSION and control actions fall back to system media keys.
        If there is no active session, control actions also fall back to media keys and report mechanism=media_key.
    """.trimIndent().replace("\n", " "),
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("action", buildJsonObject {
                    put("type", "string")
                    put(
                        "enum",
                        JsonArray(
                            listOf(
                                "status", "list_sessions", "play", "pause", "toggle",
                                "next", "previous", "stop", "seek",
                            ).map { JsonPrimitive(it) }
                        )
                    )
                })
                put("position_ms", buildJsonObject {
                    put("type", "integer")
                    put("description", "Target playback position in milliseconds, required for action=seek.")
                })
            },
            required = listOf("action")
        )
    },
    execute = { args ->
        val params = args.jsonObject
        val action = params["action"]?.jsonPrimitive?.contentOrNull ?: error("action is required")
        val result = when (action) {
            "status" -> mediaStatus(context)
            "list_sessions" -> mediaSessionList(context)
            "play" -> mediaControl(context, action, fallbackKeyCode = KeyEvent.KEYCODE_MEDIA_PLAY) {
                it.transportControls.play()
            }

            "pause" -> mediaControl(context, action, fallbackKeyCode = KeyEvent.KEYCODE_MEDIA_PAUSE) {
                it.transportControls.pause()
            }

            "toggle" -> {
                val controller = pickActiveController(context)
                val key = if (controller != null) {
                    val playing = controller.playbackState?.state == PlaybackState.STATE_PLAYING
                    if (playing) KeyEvent.KEYCODE_MEDIA_PAUSE else KeyEvent.KEYCODE_MEDIA_PLAY
                } else {
                    KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE
                }
                mediaControl(context, action, fallbackKeyCode = key) { c ->
                    val playing = c.playbackState?.state == PlaybackState.STATE_PLAYING
                    if (playing) c.transportControls.pause() else c.transportControls.play()
                }
            }

            "next" -> mediaControl(context, action, fallbackKeyCode = KeyEvent.KEYCODE_MEDIA_NEXT) {
                it.transportControls.skipToNext()
            }

            "previous" -> mediaControl(context, action, fallbackKeyCode = KeyEvent.KEYCODE_MEDIA_PREVIOUS) {
                it.transportControls.skipToPrevious()
            }

            "stop" -> mediaControl(context, action, fallbackKeyCode = KeyEvent.KEYCODE_MEDIA_STOP) {
                it.transportControls.stop()
            }

            "seek" -> {
                val position = params["position_ms"]?.jsonPrimitive?.contentOrNull?.toLongOrNull()
                if (position == null || position < 0) {
                    errorJson("position_ms is required for seek and must be >= 0")
                } else {
                    val controller = pickActiveController(context)
                    if (controller == null) {
                        errorJson("NO_ACTIVE_SESSION: no media session is active, cannot seek")
                    } else if ((controller.playbackState?.actions ?: 0L) and PlaybackState.ACTION_SEEK_TO == 0L) {
                        errorJson("SEEK_NOT_SUPPORTED: the active media session does not support seeking")
                    } else {
                        val duration = controller.metadata?.getLong(MediaMetadata.METADATA_KEY_DURATION) ?: 0L
                        val target = if (duration > 0) position.coerceAtMost(duration) else position
                        runCatching { controller.transportControls.seekTo(target) }.fold(
                            onSuccess = {
                                buildJsonObject {
                                    put("success", true)
                                    put("action", action)
                                    put("position_ms", target)
                                    put("mechanism", "media_session")
                                    put("package", controller.packageName)
                                    put("app", appLabel(context, controller.packageName))
                                }
                            },
                            onFailure = { errorJson("seek failed: ${it.message}") }
                        )
                    }
                }
            }

            else -> errorJson("unknown action: $action")
        }
        listOf(UIMessagePart.Text(result.toString()))
    },
)

private fun mediaSessionManager(context: Context): MediaSessionManager? =
    context.getSystemService(Context.MEDIA_SESSION_SERVICE) as? MediaSessionManager

private data class ActiveSessions(
    val controllers: List<MediaController> = emptyList(),
    val error: String? = null,
)

private fun activeControllers(context: Context): ActiveSessions {
    if (!PhoneNotificationListener.isEnabled(context)) {
        return ActiveSessions(error = "NO_PERMISSION")
    }
    val manager = mediaSessionManager(context)
        ?: return ActiveSessions(error = "MEDIA_SESSION_SERVICE_UNAVAILABLE")
    val listenerComponent = ComponentName(context, PhoneNotificationListener::class.java)
    return runCatching {
        ActiveSessions(controllers = manager.getActiveSessions(listenerComponent))
    }.getOrElse { error ->
        ActiveSessions(error = "${error.javaClass.simpleName}: ${error.message ?: "getActiveSessions failed"}")
    }
}

private fun pickActiveController(context: Context): MediaController? =
    pickActive(activeControllers(context).controllers)

private fun pickActive(controllers: List<MediaController>): MediaController? {
    if (controllers.isEmpty()) return null
    val statePriority = mapOf(
        PlaybackState.STATE_PLAYING to 0,
        PlaybackState.STATE_BUFFERING to 1,
        PlaybackState.STATE_PAUSED to 2,
        PlaybackState.STATE_CONNECTING to 3,
    )
    return controllers.minByOrNull { controller ->
        statePriority[controller.playbackState?.state] ?: 9
    }
}

private fun mediaStatus(context: Context): JsonObject {
    if (!PhoneNotificationListener.isEnabled(context)) return noNotificationPermission()
    val sessions = activeControllers(context)
    if (sessions.error == "NO_PERMISSION") return noNotificationPermission()
    if (sessions.error != null) return sessionAccessError(sessions.error)
    val controller = pickActive(sessions.controllers)
        ?: return buildJsonObject {
            put("has_active_session", false)
            put("listener_connected", PhoneNotificationListener.isConnected())
            put("message", "No active media session found. Start playback in a music/video app first.")
        }
    return buildJsonObject {
        put("has_active_session", true)
        putSessionFields(context, controller)
    }
}

private fun mediaSessionList(context: Context): JsonObject {
    if (!PhoneNotificationListener.isEnabled(context)) return noNotificationPermission()
    val sessions = activeControllers(context)
    if (sessions.error != null) return sessionAccessError(sessions.error)
    val controllers = sessions.controllers
    return buildJsonObject {
        put("count", controllers.size)
        put("listener_connected", PhoneNotificationListener.isConnected())
        put("sessions", buildJsonArray {
            controllers.forEach { controller ->
                add(buildJsonObject {
                    putSessionFields(context, controller)
                })
            }
        })
    }
}

private fun noNotificationPermission(): JsonObject = buildJsonObject {
    put("error", "NO_PERMISSION")
    put(
        "message",
        "Media status needs the special access \"Notification access\". " +
            "Ask the user to enable Notification access for this app in system settings, then retry."
    )
}

private fun sessionAccessError(detail: String): JsonObject = buildJsonObject {
    put("error", "SESSION_ACCESS_FAILED")
    put("listener_connected", PhoneNotificationListener.isConnected())
    put("detail", detail)
    put(
        "message",
        "Notification access appears granted but active media sessions could not be read. " +
            "Ask the user to toggle Notification access for this app off and on (or reopen the app), then retry."
    )
}

private fun kotlinx.serialization.json.JsonObjectBuilder.putSessionFields(
    context: Context,
    controller: MediaController,
) {
    val packageName = controller.packageName
    val state = controller.playbackState
    val metadata = controller.metadata
    put("package", packageName)
    put("app", appLabel(context, packageName))
    put("state", playbackStateName(state?.state))
    put("playing", state?.state == PlaybackState.STATE_PLAYING)
    val duration = metadata?.getLong(MediaMetadata.METADATA_KEY_DURATION) ?: 0L
    val rawPosition = currentPositionMs(state)
    put("position_ms", if (duration > 0) rawPosition.coerceAtMost(duration) else rawPosition)
    put("speed", state?.playbackSpeed ?: 0f)
    val title = metadata?.getString(MediaMetadata.METADATA_KEY_TITLE)?.takeIf { it.isNotBlank() }
        ?: metadata?.getString(MediaMetadata.METADATA_KEY_DISPLAY_TITLE).orEmpty()
    val artist = metadata?.getString(MediaMetadata.METADATA_KEY_ARTIST)?.takeIf { it.isNotBlank() }
        ?: metadata?.getString(MediaMetadata.METADATA_KEY_ALBUM_ARTIST)?.takeIf { it.isNotBlank() }
        ?: metadata?.getString(MediaMetadata.METADATA_KEY_DISPLAY_SUBTITLE).orEmpty()
    put("title", title)
    put("artist", artist)
    put("album", metadata?.getString(MediaMetadata.METADATA_KEY_ALBUM).orEmpty())
    put("duration_ms", duration)
    val actions = state?.actions ?: 0L
    put("can_play", actions and PlaybackState.ACTION_PLAY != 0L)
    put("can_pause", actions and PlaybackState.ACTION_PAUSE != 0L)
    put("can_next", actions and PlaybackState.ACTION_SKIP_TO_NEXT != 0L)
    put("can_previous", actions and PlaybackState.ACTION_SKIP_TO_PREVIOUS != 0L)
    put("can_seek", actions and PlaybackState.ACTION_SEEK_TO != 0L)
}

private fun mediaControl(
    context: Context,
    action: String,
    fallbackKeyCode: Int,
    control: (MediaController) -> Unit,
): JsonObject {
    val controller = pickActiveController(context)
    if (controller != null) {
        return runCatching {
            control(controller)
            buildJsonObject {
                put("success", true)
                put("action", action)
                put("mechanism", "media_session")
                put("package", controller.packageName)
                put("app", appLabel(context, controller.packageName))
            }
        }.getOrElse { error ->
            errorJson("media session control failed: ${error.message}")
        }
    }
    // 没有活跃会话或未授权：退回系统媒体按键，由系统分发给当前媒体按钮接收者
    return runCatching {
        val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
            ?: return@runCatching errorJson("AUDIO_SERVICE unavailable")
        audioManager.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, fallbackKeyCode))
        audioManager.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_UP, fallbackKeyCode))
        buildJsonObject {
            put("success", true)
            put("action", action)
            put("mechanism", "media_key")
            put("key_code", fallbackKeyCode)
            put("note", "No active media session; dispatched system media key instead.")
        }
    }.getOrElse { errorJson("media key dispatch failed: ${it.message}") }
}

private fun currentPositionMs(state: PlaybackState?): Long {
    if (state == null) return 0L
    val base = state.position
    if (state.state == PlaybackState.STATE_PLAYING && state.playbackSpeed > 0f) {
        val elapsed = SystemClock.elapsedRealtime() - state.lastPositionUpdateTime
        return (base + (elapsed * state.playbackSpeed).toLong()).coerceAtLeast(0L)
    }
    return base.coerceAtLeast(0L)
}

private fun playbackStateName(state: Int?): String = when (state) {
    PlaybackState.STATE_NONE -> "none"
    PlaybackState.STATE_STOPPED -> "stopped"
    PlaybackState.STATE_PAUSED -> "paused"
    PlaybackState.STATE_PLAYING -> "playing"
    PlaybackState.STATE_FAST_FORWARDING -> "fast_forwarding"
    PlaybackState.STATE_REWINDING -> "rewinding"
    PlaybackState.STATE_BUFFERING -> "buffering"
    PlaybackState.STATE_ERROR -> "error"
    PlaybackState.STATE_CONNECTING -> "connecting"
    PlaybackState.STATE_SKIPPING_TO_PREVIOUS -> "skipping_to_previous"
    PlaybackState.STATE_SKIPPING_TO_NEXT -> "skipping_to_next"
    PlaybackState.STATE_SKIPPING_TO_QUEUE_ITEM -> "skipping_to_queue_item"
    else -> "unknown"
}

private fun appLabel(context: Context, packageName: String): String = runCatching {
    context.packageManager.getApplicationLabel(
        context.packageManager.getApplicationInfo(packageName, 0)
    ).toString()
}.getOrDefault(packageName)
private fun errorJson(message: String): JsonObject = buildJsonObject { put("error", message) }

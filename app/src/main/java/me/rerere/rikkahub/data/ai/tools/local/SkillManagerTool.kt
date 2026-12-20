package me.rerere.rikkahub.data.ai.tools.local

import android.content.Context
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.skill.SkillRecorder
import me.rerere.rikkahub.skill.SkillReplayer
import me.rerere.rikkahub.skill.SkillStore
import me.rerere.rikkahub.vscreen.VirtualScreenManager

/**
 * MOD r15: 手机技能录制回放（借鉴 Mika 的示范录制 + 回放对不上交还模型）。
 * 用户口头/通知栏让 AI 开始录制，用户在主屏演示一遍（点击/长按/输入），
 * 录完保存为 Skill；之后 AI 可调用 replay 用虚拟屏自动点，遇到不一致就停下让模型接管。
 */
internal fun buildSkillManagerTool(
    context: Context,
    virtualScreenManager: VirtualScreenManager,
): Tool = Tool(
    name = "skill_manager",
    description = """
        Record and replay user-demonstrated phone skills ("you show once, AI does it next time").
        Actions:
        - start_recording(name, description?): start recording the user's manual demo on the MAIN screen
          via the Phone Use accessibility service. After this tool returns, STOP calling tools, tell the
          user to go to the target app and perform the steps normally; when done they tap the notification
          「完成保存」or come back and tell you “录完了” and you call stop_recording.
        - stop_recording: finish and save the current recording (also callable if user says 录完了).
        - discard_recording: discard current recording.
        - status: current recording state + saved skills.
        - list: list saved skills with id/name/description/package/step count/steps summary.
        - get(name_or_id): show full steps of one saved skill.
        - delete(name_or_id): delete a saved skill.
        - replay(name_or_id): automatically replay a saved skill on the background virtual screen
          (uses virtual_screen read-tree + node matching; creates a virtual screen if needed and launches
          the recorded app). On success returns status=completed. If a step does not match the screen,
          it STOPS and returns status=diverged with seen screen info + remaining_steps: then use
          virtual_screen inspect/screenshot yourself to take over and finish the task for the user.
          If the recorded app is currently open on the user's main screen, launch is refused (status=blocked):
          ask the user to switch to home/another app or finish via phone_use.
        Skills only capture taps/long-presses/text inputs done through normal Android views; for
        custom/WebView surfaces where recording misses steps, fall back to virtual_screen directly.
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
                                "start_recording", "stop_recording", "discard_recording", "status",
                                "list", "get", "delete", "replay",
                            ).map { JsonPrimitive(it) }
                        )
                    )
                })
                put("name", buildJsonObject { put("type", "string") })
                put("description", buildJsonObject { put("type", "string") })
                put("id", buildJsonObject { put("type", "string") })
            },
            required = listOf("action"),
        )
    },
    execute = { args ->
        val json = args.jsonObject
        fun text(value: String) = listOf(UIMessagePart.Text(value))
        fun err(value: String) = text(buildJsonObject { put("error", value) }.toString())
        fun str(key: String): String? = json[key]?.jsonPrimitive?.contentOrNull
        fun keyOf(): String? = str("id")?.takeIf { it.isNotBlank() } ?: str("name")?.takeIf { it.isNotBlank() }
        try {
            when (val action = str("action") ?: error("action is required")) {
                "start_recording" -> {
                    val name = str("name")?.trim().orEmpty()
                    if (name.isBlank()) return@Tool err("name is required for start_recording")
                    val result = SkillRecorder.start(context, name, str("description").orEmpty())
                    text(
                        buildJsonObject {
                            put("status", if (result.startsWith("已开始录制")) "recording" else "error")
                            put("message", result)
                        }.toString()
                    )
                }

                "stop_recording" -> {
                    val r = SkillRecorder.finish(context)
                    text(
                        buildJsonObject {
                            put("status", if (r.ok) "saved" else "error")
                            put("message", r.message.orEmpty())
                            r.skill?.let { s ->
                                put("id", s.id)
                                put("name", s.name)
                                put("package", s.packageName.orEmpty())
                                put("steps", s.steps.size)
                                put("steps_text", SkillRecorder.describeSteps(s.steps))
                            }
                        }.toString()
                    )
                }

                "discard_recording" -> {
                    SkillRecorder.discard(context)
                    text(buildJsonObject { put("status", "discarded") }.toString())
                }

                "status" -> {
                    val skills = SkillStore.load(context)
                    text(
                        buildJsonObject {
                            put("recording", SkillRecorder.isRecording())
                            put("recording_status", SkillRecorder.statusText())
                            put("skill_count", skills.size)
                            put("skills", buildJsonArray {
                                for (s in skills) add(buildJsonObject {
                                    put("id", s.id); put("name", s.name); put("steps", s.steps.size)
                                })
                            })
                        }.toString()
                    )
                }

                "list" -> {
                    val skills = SkillStore.load(context)
                    if (skills.isEmpty()) return@Tool text("还没有录制过技能。用 start_recording 开始录制。")
                    text(
                        buildJsonObject {
                            put("status", "ok")
                            put("count", skills.size)
                            put("skills", buildJsonArray {
                                for (s in skills) add(buildJsonObject {
                                    put("id", s.id)
                                    put("name", s.name)
                                    put("description", s.description)
                                    put("package", s.packageName.orEmpty())
                                    put("steps", s.steps.size)
                                    put("use_count", s.useCount)
                                    put("success_count", s.successCount)
                                    put("summary", SkillRecorder.describeSteps(s.steps))
                                })
                            })
                        }.toString()
                    )
                }

                "get" -> {
                    val key = keyOf() ?: return@Tool err("name or id is required")
                    val s = SkillStore.find(context, key) ?: return@Tool err("skill not found: $key")
                    text(
                        buildJsonObject {
                            put("status", "ok")
                            put("id", s.id)
                            put("name", s.name)
                            put("description", s.description)
                            put("package", s.packageName.orEmpty())
                            put("steps_text", SkillRecorder.describeSteps(s.steps))
                            put("steps_json", JsonArray(s.steps.map { step ->
                                buildJsonObject {
                                    put("action", step.action)
                                    put("package", step.packageName.orEmpty())
                                    put("resource_id", step.resourceId.orEmpty())
                                    put("text", step.text.orEmpty())
                                    put("desc", step.desc.orEmpty())
                                    put("class", step.className.orEmpty())
                                    put("input_text", step.inputText.orEmpty())
                                }
                            }))
                        }.toString()
                    )
                }

                "delete" -> {
                    val key = keyOf() ?: return@Tool err("name or id is required")
                    val ok = SkillStore.delete(context, key)
                    text(buildJsonObject {
                        put("status", if (ok) "deleted" else "not_found")
                        put("key", key)
                    }.toString())
                }

                "replay" -> {
                    val key = keyOf() ?: return@Tool err("name or id is required for replay")
                    val skill = SkillStore.find(context, key) ?: return@Tool err("skill not found: $key")
                    val result = SkillReplayer.replay(skill, virtualScreenManager, context)
                    text(result)
                }

                else -> err("unknown action: $action")
            }
        } catch (t: Throwable) {
            err(t.message ?: t.javaClass.simpleName)
        }
    },
)
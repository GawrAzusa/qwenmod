package me.rerere.rikkahub.data.ai.tools.local

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.vscreen.VirtualScreenManager
import me.rerere.rikkahub.vscreen.VirtualScreenTextReport

/** r31 VR-1: 虚拟屏会话被静默重建时附在工具返回末尾的提示。 */
internal fun virtualScreenRecreatedNote(displayId: Int?): String =
    displayId?.let {
        "\nsession_recreated: displayId=$it (previous screen state was lost; re-navigate if needed)"
    }.orEmpty()

/** r33 VF-1: 文本注入方式 + 回读校验结果，直接放进 text 工具返回。 */
internal fun virtualScreenTextReportDetail(report: VirtualScreenTextReport?): String {
    if (report == null) return ""
    val parts = mutableListOf<String>()
    parts += "mode=${report.mode}"
    parts += "multiline=${report.multiline?.toString() ?: "unknown"}"
    parts += "policy=${report.policy}"
    parts += "readback=${report.verify}"
    parts += "applied=${report.applied?.toString() ?: "unknown"}"
    parts += "focus_probe=${report.focusProbe}"
    parts += "injected_len=${report.injectedLength}"
    parts += "cr_normalized=${report.crNormalized}"
    if (report.crLiteralNormalized > 0) parts += "cr_literal_normalized=${report.crLiteralNormalized}"
    if (report.newlinesFlattened > 0) parts += "newlines_flattened=${report.newlinesFlattened}"
    if (report.tabsFlattened > 0) parts += "tabs_flattened=${report.tabsFlattened}"
    if (report.beforeLength != null || report.afterLength != null) {
        parts += "field_len=${report.beforeLength ?: "?"}->${report.afterLength ?: "?"}"
    }
    if (!report.field.isNullOrBlank()) parts += "field=${report.field}"
    if (!report.note.isNullOrBlank()) parts += "note=${report.note}"
    val basic = parts.joinToString(", ")
    return if (report.verify == "mismatch") {
        " [text: $basic; expected=\"${report.expectedPreview}\"; actual=\"${report.actualPreview}\"]"
    } else {
        " [text: $basic]"
    }
}

/**
 * MOD 3.4.3: background virtual screen. The AI operates apps on an invisible secondary display
 * (created through Shizuku, shell uid) while the user keeps using the main screen unaffected.
 * Vision-driven loop: screenshot -> read coordinates -> tap/swipe/key/text -> screenshot ...
 * Display/input recipes ported from Mika (Apache-2.0, github.com/wangzan101/Mika).
 */
internal fun buildVirtualScreenTool(
    manager: VirtualScreenManager,
    saveScreenshot: (ByteArray) -> String,
): Tool = Tool(
    name = "virtual_screen",
    description = """
        Operate Android apps on an INVISIBLE background virtual display while the user keeps using
        the phone normally on the main screen. Requires Shizuku (activated and permission granted).
        Workflow (tree-first): create -> launch(package_name) -> inspect (accessibility node tree with
        index i and bounds) -> tap_node(index) / tap(x,y) -> inspect again ...; use screenshot when
        the tree has no target or for visual checks. Tree inspect is faster and more reliable than
        guessing pixel coordinates from screenshots, and supports typing/reading text/labels.
        Coordinates: tap/swipe take LOGICAL PIXELS of the CURRENT virtual screen (origin top-left,
        0..width x 0..height; see screenshot's "WxH pixels"), NOT the main screen and NOT a 0..1000
        visual grid. Vision models often normalize what they see to a 1000x1000 grid: if you estimate
        a point (gx,gy) on that grid, convert it first:
        x_px = round(gx * screen_width / 1000), y_px = round(gy * screen_height / 1000).
        Tree bounds are already in the same logical pixels; tap_node(index) uses them automatically and
        needs no conversion. The virtual screen follows app orientation automatically: when an app
        switches to landscape, screenshots/tree/bounds/input all use the rotated logical size, and the
        preview window aspect follows too. A new screen starts from its create width/height; if launch
        would reuse a background task carrying the previous screen's stale orientation, that stale
        task is reset and opened fresh once so the new screen starts in its created orientation.
        launch REFUSES while the app is visible on the user's main screen (occupancy guard): ask the
        user to switch away first, then retry. At destroy / turn end, handoff only happens when the
        user's main-screen foreground app changed since the screen was created; before handing off,
        the display waits for idle, dismisses AI-opened dialogs/ads, and scrolls the page back to top.
        Apps the user already had on the main screen keep their page at the back of recents; apps the
        AI newly launched are finished out of recents after handoff. If the main foreground app did
        not change, the display is silently destroyed without moving tasks or stealing focus.
        A floating preview window shows the virtual screen live (preview_on/preview_off);
        drag to move, pinch to resize, double-tap to toggle size, long-press to hide.
        The virtual screen is AUTO-DESTROYED when the assistant turn ends: create a fresh one per task.
        Always destroy the virtual screen when done to free GPU/memory.
        If a session-requiring action (launch/screenshot/inspect/tap/tap_node/swipe/key/text) runs after the
        session was destroyed, it recreates a default-size screen instead of failing and appends
        "session_recreated: displayId=N" to the result. Re-creation resets all previous app/page state:
        launch and inspect again before continuing.
        text injection checks the focused editable field first: only inputType with
        TYPE_TEXT_FLAG_MULTI_LINE receives real newline/tab characters (via clipboard paste); a
        single-line field gets newlines/tabs flattened to spaces instead of pressing ENTER, avoiding
        accidental IME submit. Before injection all CR forms (\r, \r\n, and literal "\\r" escapes) are
        normalized to LF and reported as cr_normalized=N. After injection it reads the focused field's
        raw text back and reports mode/policy/readback (match|mismatch|suppressed|unavailable),
        applied=true|false|unknown, and field length before→after. focus_probe is
        LIVE|STALE|SKIPPED|UNAVAILABLE: LIVE/STALE are real write-and-undo probe results on the same
        path as injection; SKIPPED means not probed by design (no app-switch recovery event or field
        is not safe to probe); UNAVAILABLE means the probe was attempted but gave no reliable result.
        If no focused editable field exists
        (focus_not_found) or readback mismatches, the action returns an error with applied=false and
        escaped expected/actual previews; it never claims text was sent when focus was missing.
        Long-text acceptance must use this text action's readback, NOT inspect: inspect's node text is
        clipped (~160 chars) for structure/model efficiency and now marks clipped nodes with
        text_truncated=true plus text_len, and top-level truncated_by includes "text"; inspect is only
        for structure/node targeting.
        Diagnostics: action=tasks dumps every task on every display (display/task/pkg/visible/top)
        without needing a session; status also carries last_finish_summary (task fates at last destroy).
        The local-tools settings page has an "auto-destroy at turn end" switch: when off, the screen
        and preview stay alive after the turn so the user can keep viewing/operating in the preview;
        create() always rebuilds (destroying the previous screen first).
        r18.5 self-check: after tap/tap_node/swipe, the next screenshot has the last action drawn on the
        returned image only (magenta cross/circle, swipe arrow, or node rectangle + label) and the
        overlay is consumed by that screenshot, so call screenshot right after acting to verify the
        tap/swipe actually landed where you intended before continuing.
        create defaults (width/height/dpi omitted) match the MAIN display metrics, so moving tasks
        back to the main screen does not trigger app configuration-change restarts.
    """.trimIndent().replace("\n", " "),
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("action", buildJsonObject {
                    put("type", "string")
                    put(
                        "enum", JsonArray(
                            listOf(
                                "status", "create", "launch", "screenshot", "inspect",
                                "tap", "tap_node", "swipe", "key", "text", "destroy",
                                "preview_on", "preview_off", "tasks",
                            ).map { JsonPrimitive(it) }
                        )
                    )
                })
                put("package_name", buildJsonObject { put("type", "string") })
                put("x", buildJsonObject {
                    put("type", "integer")
                    put("description", "Logical screenshot pixel x (0..screen width), NOT 0..1000 grid; convert grid estimates first")
                })
                put("y", buildJsonObject {
                    put("type", "integer")
                    put("description", "Logical screenshot pixel y (0..screen height), NOT 0..1000 grid; convert grid estimates first")
                })
                put("index", buildJsonObject { put("type", "integer") })
                put("x1", buildJsonObject {
                    put("type", "integer")
                    put("description", "Swipe start x in logical screenshot pixels, NOT 0..1000 grid")
                })
                put("y1", buildJsonObject {
                    put("type", "integer")
                    put("description", "Swipe start y in logical screenshot pixels, NOT 0..1000 grid")
                })
                put("x2", buildJsonObject {
                    put("type", "integer")
                    put("description", "Swipe end x in logical screenshot pixels, NOT 0..1000 grid")
                })
                put("y2", buildJsonObject {
                    put("type", "integer")
                    put("description", "Swipe end y in logical screenshot pixels, NOT 0..1000 grid")
                })
                put("duration_ms", buildJsonObject { put("type", "integer") })
                put("key_code", buildJsonObject { put("type", "integer") })
                put("text", buildJsonObject { put("type", "string") })
                put("width", buildJsonObject { put("type", "integer") })
                put("height", buildJsonObject { put("type", "integer") })
                put("dpi", buildJsonObject { put("type", "integer") })
            },
            required = listOf("action")
        )
    },
    execute = { args ->
        val json = args.jsonObject
        fun text(value: String) = listOf(UIMessagePart.Text(value))
        fun err(value: String) = text(buildJsonObject { put("error", value) }.toString())
        fun int(name: String): Int? = json[name]?.jsonPrimitive?.contentOrNull?.toIntOrNull()
        try {
            when (val action = json["action"]?.jsonPrimitive?.contentOrNull ?: error("action is required")) {
                "status" -> {
                    val s = manager.refresh()
                    val session = manager.session
                    text(
                        buildJsonObject {
                            put("build", "3.5.6")
                            put("last_finish_summary", manager.lastFinishSummary ?: "")
                            put("auto_destroy", manager.autoDestroyEnabled)
                            put("handoff_cleanup", manager.handoffCleanupEnabled)
                            put("recents_hygiene", manager.recentsHygieneEnabled)
                            put("handoff_focus_guard", manager.handoffFocusGuardEnabled)
                            put("shizuku_installed", s.installed)
                            put("shizuku_running", s.running)
                            put("shizuku_granted", s.granted)
                            put("virtual_screen_active", session != null)
                            if (session != null) {
                                put("display_id", session.displayId)
                                put("size", "${session.width}x${session.height}")
                                put("foreground_app", session.launchedPackage ?: "")
                                val power = manager.readDisplayPower(session.displayId)
                                put("display_state", power.label)
                                power.note?.let { put("display_note", it) }
                            }
                        }.toString()
                    )
                }

                "create" -> {
                    val s = manager.create(int("width") ?: 0, int("height") ?: 0, int("dpi") ?: 0)
                    val preview = manager.showPreview()
                    text(
                        "Virtual screen created: displayId=${s.displayId}, ${s.width}x${s.height}. " +
                            "Floating preview window: ${if (preview) "ON (top-right)" else "off (overlay permission missing or window add failed)"}. " +
                            "The user's main screen is unaffected. Next: launch an app, then screenshot."
                    )
                }

                "launch" -> {
                    val pkg = json["package_name"]?.jsonPrimitive?.contentOrNull
                        ?: return@Tool err("package_name is required for launch")
                    val out = manager.launch(pkg)
                    text(out)
                }

                "screenshot" -> {
                    val shot = manager.screenshot()
                    val note = buildString {
                        append("Virtual screen screenshot, ${shot.width}x${shot.height} pixels (logical size, origin top-left). ")
                        append("tap/swipe take pixels in THIS ${shot.width}x${shot.height} space. ")
                        append("If your visual estimate is on a 1000x1000 normalized grid (gx,gy), convert first: ")
                        append("x = round(gx * ${shot.width} / 1000), y = round(gy * ${shot.height} / 1000); ")
                        append("never pass 0..1000 grid values directly to tap/swipe. ")
                        append("Tree bounds use the same ${shot.width}x${shot.height} pixel space; tap_node(index) needs no conversion.")
                        shot.displayNote?.let { append(" Display status: $it.") }
                        shot.actionSummary?.let {
                            append(" Last action overlay: $it (magenta mark drawn only on this returned screenshot; verify it matches the target and not the real screen).")
                        }
                        if (shot.recreatedDisplayId != null) {
                            append(virtualScreenRecreatedNote(shot.recreatedDisplayId))
                        }
                    }
                    listOf(
                        UIMessagePart.Image(url = saveScreenshot(shot.png)),
                        UIMessagePart.Text(note),
                    )
                }

                "inspect" -> {
                    val tree = manager.inspectTree()
                    text(
                        tree.raw + "\n\n(hint: use tap_node with index i from this tree; " +
                            "root_package=${tree.packageName.orEmpty()}, rotation=${tree.rotation}, " +
                            "screen_size=${tree.width}x${tree.height} pixels. " +
                            "Tree bounds and tap/swipe share these ${tree.width}x${tree.height} logical pixels (origin top-left); " +
                            "a 1000x1000 visual-grid point converts via x=round(gx*${tree.width}/1000), y=round(gy*${tree.height}/1000). " +
                            "Nodes with covered=true are behind an overlay drawn later in the same window: " +
                            "their click is false and tap_node will refuse them; tap only uncovered nodes. " +
                            "This check can be wrong: if a screenshot shows a covered node on top, tap(x,y) its bounds center. " +
                            "Covering by another window, or where the paint order is unknown, is not marked. " +
                            "Windows with overlay=true also carry z=<paint order, larger is on top, comparable only within " +
                            "the same window> on nodes. " +
                            "Collection containers expose items=<visible items> cols=<columns>; grid cells expose row/col. " +
                            "Nodes with opaque_container=true have no accessibility semantics (likely WebView/Flutter/custom view; no i) " +
                            "and recommend=screenshot: use the vision channel for that region. " +
                            "Password fields hide text. Inspect text is clipped for structure (see text_len/text_truncated); " +
                            "exact long-text verification must use the text action's readback, not inspect. " +
                            "If the tree has no usable node or recommend=screenshot, fall back to screenshot.)" +
                            virtualScreenRecreatedNote(tree.recreatedDisplayId)
                    )
                }

                "tap_node" -> {
                    val index = int("index") ?: return@Tool err("index is required for tap_node (call inspect first)")
                    val (ok, msg) = manager.tapInspectNode(index)
                    if (ok) text(msg) else err(msg)
                }

                "tap" -> {
                    val x = int("x") ?: return@Tool err("x is required for tap")
                    val y = int("y") ?: return@Tool err("y is required for tap")
                    val result = manager.tap(x, y)
                    val note = virtualScreenRecreatedNote(result.recreatedDisplayId)
                    val stateNote = result.note?.let { " [$it]" }.orEmpty()
                    if (result.ok) text("Tapped ($x, $y)$stateNote$note") else err("tap injection failed$stateNote$note")
                }

                "swipe" -> {
                    val x1 = int("x1") ?: return@Tool err("x1 is required for swipe")
                    val y1 = int("y1") ?: return@Tool err("y1 is required for swipe")
                    val x2 = int("x2") ?: return@Tool err("x2 is required for swipe")
                    val y2 = int("y2") ?: return@Tool err("y2 is required for swipe")
                    val ms = (int("duration_ms") ?: 300).toLong()
                    val result = manager.swipe(x1, y1, x2, y2, ms)
                    val note = virtualScreenRecreatedNote(result.recreatedDisplayId)
                    val stateNote = result.note?.let { " [$it]" }.orEmpty()
                    if (result.ok) {
                        text("Swiped ($x1,$y1)->($x2,$y2) in ${ms}ms$stateNote$note")
                    } else {
                        err("swipe injection failed$stateNote$note")
                    }
                }

                "key" -> {
                    val code = int("key_code") ?: return@Tool err("key_code is required for key")
                    val result = manager.key(code)
                    val note = virtualScreenRecreatedNote(result.recreatedDisplayId)
                    val detail = result.note?.let { " ($it)" }.orEmpty()
                    if (result.ok) text("Key $code sent (4=BACK, 3=HOME, 66=ENTER)$detail$note")
                    else err("key injection failed$detail$note")
                }

                "text" -> {
                    val t = json["text"]?.jsonPrimitive?.contentOrNull ?: return@Tool err("text is required")
                    val result = manager.text(t)
                    val note = virtualScreenRecreatedNote(result.recreatedDisplayId)
                    val stateNote = result.note?.let { " [$it]" }.orEmpty()
                    val detail = virtualScreenTextReportDetail(result.textReport)
                    if (result.ok) {
                        val flattenNote = if ((result.textReport?.newlinesFlattened ?: 0) > 0 ||
                            (result.textReport?.tabsFlattened ?: 0) > 0
                        ) {
                            " Single-line field: newlines/tabs were flattened to spaces instead of sending ENTER."
                        } else {
                            ""
                        }
                        val lead = when {
                            result.textReport?.note == "empty_content" ->
                                "No text sent: content is empty (no-op)."
                            result.textReport?.note?.startsWith("refocus_retry") == true ->
                                "Text applied after refocusing the stale field (retried once)."
                            result.textReport?.applied == true -> "Text applied to the focused field."
                            result.textReport?.verify == "suppressed" ->
                                "Text sent to password field (readback suppressed)."
                            else -> "Text injection attempted; readback unavailable."
                        }
                        text("$lead$detail$flattenNote$stateNote$note")
                    } else {
                        val report = result.textReport
                        val why = if (report == null) {
                            if (result.note != null) "Text NOT sent: virtual display was not ready."
                            else "text input failed; tap a text field first"
                        } else when (report.verify) {
                            "mismatch" -> when (report.note) {
                                "field_reports_focused_but_paste_not_landed" ->
                                    "Text NOT applied: the accessibility tree reports focused=true, but the paste did not land (stale input focus, often after switching apps). Tap the field to refocus and retry."
                                "focus_probe_cleanup_failed" ->
                                    "Text NOT sent: the focus probe landed but cleanup did not restore the original field text. Check the field content before retrying."
                                "focus_probe_readback_unavailable" ->
                                    "Text NOT sent: the focus probe could not read back the field, so the probe result is unknown. Retry after the field is visible."
                                "focus_probe_unexpected_change" ->
                                    "Text NOT sent: the focus probe changed the field in an unexpected way. Check the field content before retrying."
                                else ->
                                    "Text NOT applied correctly (readback mismatch); the field may have swallowed newlines or rejected input."
                            }
                            "unavailable" -> when (report.note) {
                                "focus_not_found", "focus_lost_after_injection" ->
                                    "Text NOT applied: no focused editable field detected."
                                else -> "Text NOT applied; readback unavailable."
                            }
                            "not_sent" -> "Text NOT applied: injection failed."
                            else -> "text input failed; tap a text field first"
                        }
                        err("$why$detail$stateNote$note")
                    }
                }

                "destroy" -> {
                    manager.destroy()
                    text(
                        "Virtual screen released. " + (manager.lastFinishSummary ?: "") +
                            " Summary shows handoff/cleanup/fates: kept apps stay in recents for the user; newly launched errand apps are finished."
                    )
                }

                "preview_on" -> {
                    if (manager.showPreview()) text("Floating preview ON") else err("preview failed: grant display-over-other-apps (overlay) permission and try again")
                }

                "preview_off" -> {
                    manager.hidePreview()
                    text("Floating preview OFF")
                }

                "tasks" -> text(manager.listTasks())

                else -> err("unknown action: $action")
            }
        } catch (t: Throwable) {
            err(t.message ?: t.javaClass.simpleName)
        }
    },
)
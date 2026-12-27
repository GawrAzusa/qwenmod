package me.rerere.rikkahub.data.ai.tools.selector

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.zip.ZipFile

class ToolRouterExportTest {
    private fun line(
        ts: Long,
        mode: String = "router",
        appVersion: String? = null,
    ): String = buildString {
        append("{\"ts\":$ts,\"type\":\"selection\",\"mode\":\"$mode\"")
        if (appVersion != null) append(",\"app_version\":\"$appVersion\"")
        append("}")
    }

    private fun setup(): Pair<File, List<File>> {
        val dir = Files.createTempDirectory("tool-router-export-test").toFile()
        val rotated = File(dir, "events.jsonl.1").apply {
            writeText(
                listOf(
                    line(100, appVersion = "3.6.4/224"),
                    line(50, appVersion = null),
                    "{not-json",
                ).joinToString("\n") + "\n"
            )
        }
        val current = File(dir, "events.jsonl").apply {
            writeText(
                listOf(
                    line(300, appVersion = "3.6.5/225"),
                    line(400, appVersion = "3.6.5/225"),
                    line(200, mode = "full_escape", appVersion = "3.6.4/224"),
                ).joinToString("\n") + "\n"
            )
        }
        return dir to listOf(rotated, current)
    }

    @Test
    fun `scan groups events by app version with legacy bucket and time range`() {
        val (_, files) = setup()
        val scan = ToolRouterExport.scan(files)
        assertEquals(5, scan.totalLines)
        assertEquals(1, scan.skippedLines)
        assertEquals(listOf("3.6.5/225", "3.6.4/224", "legacy"), scan.versions.map { it.appVersion })
        val legacy = scan.versions.first { it.isLegacy }
        assertEquals(1, legacy.lines)
        assertEquals(50L, legacy.minTs)
        assertEquals(50L, legacy.maxTs)
        val v364 = scan.versions.first { it.appVersion == "3.6.4/224" }
        assertEquals(2, v364.lines)
        assertEquals(100L, v364.minTs)
        assertEquals(200L, v364.maxTs)
    }

    @Test
    fun `stats can filter by app version and legacy bucket`() {
        val (_, files) = setup()
        val all = ToolRouterStats.read(files)
        assertEquals(5, all.totalSelections)
        assertEquals(null, all.appVersionFilter)

        val v365 = ToolRouterStats.read(files, "3.6.5/225")
        assertEquals(2, v365.totalSelections)
        assertEquals("3.6.5/225", v365.appVersionFilter)
        assertEquals(2, v365.selectionByMode["router"])
        assertTrue(v365.format().contains("事件版本过滤：3.6.5/225"))

        val legacy = ToolRouterStats.read(files, ToolRouterExport.LEGACY_VERSION)
        assertEquals(1, legacy.totalSelections)
        assertTrue(legacy.format().contains("legacy（无 app_version）"))

        val missing = ToolRouterStats.read(files, "9.9.9/999")
        assertEquals(0, missing.totalSelections)
    }

    @Test
    fun `export slices selected version and legacy with manifest and zip`() {
        val (dir, files) = setup()
        val out = File(dir, "out")
        val result = ToolRouterExport.export(
            files = files,
            outputDir = out,
            selectedVersions = setOf("3.6.5/225"),
            includeLegacy = true,
            exportedAt = 1_700_000_000_000L,
        )
        assertTrue(result.zipFile.isFile)
        assertEquals(ToolRouterExport.MANIFEST_FILE_NAME, result.manifestFile.name)
        assertEquals(
            setOf("events-3.6.5_225.jsonl", "events-legacy.jsonl", "events-export-manifest.json"),
            result.exportedFiles.map { it.name }.toSet(),
        )
        assertEquals(2, File(out, "events-3.6.5_225.jsonl").readLines().size)
        assertEquals(1, File(out, "events-legacy.jsonl").readLines().size)

        val manifest = result.manifest
        assertEquals(3, manifest["exported_lines"]!!.jsonPrimitive.int)
        assertEquals(5, manifest["total_source_lines"]!!.jsonPrimitive.int)
        assertEquals(1, manifest["skipped_lines"]!!.jsonPrimitive.int)
        assertTrue(manifest["include_legacy"]!!.jsonPrimitive.content.toBoolean())
        val versions = manifest["versions"]!!.jsonObject
        assertTrue("3.6.5/225" in versions)
        assertTrue(ToolRouterExport.LEGACY_VERSION in versions)
        assertFalse("3.6.4/224" in versions)
        val legacyEntry = versions[ToolRouterExport.LEGACY_VERSION]!!.jsonObject
        assertEquals("events-legacy.jsonl", legacyEntry["file"]!!.jsonPrimitive.content)
        assertEquals(1, legacyEntry["lines"]!!.jsonPrimitive.int)
        assertTrue(legacyEntry["legacy"]!!.jsonPrimitive.content.toBoolean())

        val sourceVersions = manifest["source_versions"]!!.jsonObject
        assertEquals(setOf("3.6.5/225", "3.6.4/224", "legacy"), sourceVersions.keys)

        ZipFile(result.zipFile).use { zip ->
            val names = zip.entries().asSequence().map { it.name }.toSet()
            assertEquals(
                setOf("events-3.6.5_225.jsonl", "events-legacy.jsonl", "events-export-manifest.json"),
                names,
            )
            val zipManifest = zip.getInputStream(zip.getEntry(ToolRouterExport.MANIFEST_FILE_NAME))
                .bufferedReader().use { it.readText() }
            Json.parseToJsonElement(zipManifest).jsonObject.let { parsed: JsonObject ->
                assertEquals(3, parsed["exported_lines"]!!.jsonPrimitive.int)
            }
        }
    }

    @Test
    fun `export removes user text recorded by earlier versions unless asked to keep it`() {
        val dir = Files.createTempDirectory("tool-router-export-text").toFile()
        val withText = """{"ts":1,"type":"selection","app_version":"1/1","user_text":"我的秘密","mode":"router"}"""
        val emptyText = """{"ts":2,"type":"selection","app_version":"1/1","user_text":"","mode":"router"}"""
        val noField = """{"ts":3,"type":"mcp_degraded","app_version":"1/1","reason":"timeout"}"""
        val source = File(dir, "events.jsonl").apply {
            writeText(listOf(withText, emptyText, noField).joinToString("\n"))
        }

        val stripped = ToolRouterExport.export(listOf(source), File(dir, "stripped"))
        val kept = ToolRouterExport.export(listOf(source), File(dir, "kept"), includeUserText = true)

        val strippedLines = File(dir, "stripped/events-1_1.jsonl").readLines()
        assertEquals(listOf(withText.replace("我的秘密", ""), emptyText, noField), strippedLines)
        assertEquals("false", stripped.manifest["include_user_text"]!!.jsonPrimitive.content)
        assertEquals(listOf(withText, emptyText, noField), File(dir, "kept/events-1_1.jsonl").readLines())
        assertEquals("true", kept.manifest["include_user_text"]!!.jsonPrimitive.content)
        // 清空或缺失用户消息不影响统计
        assertEquals(2, ToolRouterStats.summarize(strippedLines.asSequence()).totalSelections)
    }

    @Test
    fun `user text is recorded only when the switch is on`() {
        assertEquals("", eventUserText("我的秘密", record = false))
        assertEquals("我的秘密", eventUserText("我的秘密", record = true))
        assertEquals("", eventUserText(null, record = true))
        assertEquals(500, eventUserText("长".repeat(600), record = true).length)
    }

    @Test
    fun `export selected version without legacy omits legacy slice`() {
        val (dir, files) = setup()
        val out = File(dir, "out2")
        val result = ToolRouterExport.export(
            files = files,
            outputDir = out,
            selectedVersions = setOf("3.6.4/224"),
            includeLegacy = false,
            exportedAt = 1_700_000_000_000L,
        )
        assertEquals(
            setOf("events-3.6.4_224.jsonl", "events-export-manifest.json"),
            result.exportedFiles.map { it.name }.toSet(),
        )
        assertEquals(2, File(out, "events-3.6.4_224.jsonl").readLines().size)
        val manifest = result.manifest
        assertEquals(2, manifest["exported_lines"]!!.jsonPrimitive.int)
        assertFalse(ToolRouterExport.LEGACY_VERSION in manifest["versions"]!!.jsonObject)
        assertEquals("3.6.4/224", manifest["min_app_version"]!!.jsonPrimitive.content)
        assertEquals("3.6.5/225", manifest["max_app_version"]!!.jsonPrimitive.content)
        val selected = manifest["selected_versions"]!!.jsonArray.map { it.jsonPrimitive.content }
        assertEquals(listOf("3.6.4/224"), selected)
    }
}
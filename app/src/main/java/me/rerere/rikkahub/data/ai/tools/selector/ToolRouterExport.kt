package me.rerere.rikkahub.data.ai.tools.selector

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * R38.2 3.6.5：events.jsonl 按 app_version 切片导出。
 *
 * - 3.6.4 以前没有 app_version 的旧记录统一归入 `legacy` 桶，不丢弃；
 * - 每次导出生成 `events-export-manifest.json`，记录版本→文件、行数、时间范围与筛选条件；
 * - 事件里的用户消息默认清空，只有明确要求时才保留；
 * - 纯 JVM 逻辑，便于单测；Android 侧只负责把 ZIP 保存到下载目录或分享。
 */
object ToolRouterExport {
    const val LEGACY_VERSION = "legacy"
    const val MANIFEST_FILE_NAME = "events-export-manifest.json"

    data class EventVersionInfo(
        val appVersion: String,
        val lines: Int,
        val minTs: Long?,
        val maxTs: Long?,
    ) {
        val isLegacy: Boolean get() = appVersion == LEGACY_VERSION

        val label: String
            get() = if (isLegacy) "legacy（无 app_version）" else appVersion
    }

    data class ScanResult(
        val versions: List<EventVersionInfo>,
        val totalLines: Int,
        val skippedLines: Int,
    )

    data class ExportResult(
        val zipFile: File,
        val manifestFile: File,
        val exportedFiles: List<File>,
        val manifest: JsonObject,
    )

    fun scan(files: List<File>): ScanResult {
        val acc = linkedMapOf<String, Accumulator>()
        var total = 0
        var skipped = 0
        files.filter { it.isFile }.forEach { file ->
            file.forEachLine { raw ->
                if (raw.isBlank()) return@forEachLine
                val obj = runCatching { Json.parseToJsonElement(raw).jsonObject }.getOrNull()
                if (obj == null) {
                    skipped++
                    return@forEachLine
                }
                total++
                val version = appVersionOf(obj)
                acc.getOrPut(version) { Accumulator() }.add(tsOf(obj))
            }
        }
        return ScanResult(
            versions = sortVersions(acc.keys).map { version ->
                val a = acc.getValue(version)
                EventVersionInfo(version, a.lines, a.minTs, a.maxTs)
            },
            totalLines = total,
            skippedLines = skipped,
        )
    }

    fun export(
        files: List<File>,
        outputDir: File,
        selectedVersions: Set<String>? = null,
        includeLegacy: Boolean = true,
        exportedAt: Long = System.currentTimeMillis(),
        includeUserText: Boolean = false,
    ): ExportResult {
        outputDir.mkdirs()
        val scan = scan(files)
        val present = scan.versions.map { it.appVersion }.toSet()
        val selectedNonLegacy = (selectedVersions ?: present.filter { it != LEGACY_VERSION }).filter { it in present }
        val targets = linkedSetOf<String>().apply {
            addAll(selectedNonLegacy)
            if (includeLegacy && LEGACY_VERSION in present) add(LEGACY_VERSION)
        }

        val sliceFiles = linkedMapOf<String, File>()
        val writers = linkedMapOf<String, java.io.BufferedWriter>()
        val counts = linkedMapOf<String, Accumulator>()
        targets.forEach { version ->
            val out = File(outputDir, sliceFileName(version))
            sliceFiles[version] = out
            writers[version] = out.bufferedWriter()
            counts[version] = Accumulator()
        }
        var exportedLines = 0
        try {
            files.filter { it.isFile }.forEach { file ->
                file.forEachLine { raw ->
                    if (raw.isBlank()) return@forEachLine
                    val obj = runCatching { Json.parseToJsonElement(raw).jsonObject }.getOrNull()
                        ?: return@forEachLine
                    val version = appVersionOf(obj)
                    val writer = writers[version] ?: return@forEachLine
                    writer.write(if (includeUserText) raw else withoutUserText(raw, obj))
                    writer.newLine()
                    counts.getValue(version).add(tsOf(obj))
                    exportedLines++
                }
            }
        } finally {
            writers.values.forEach { it.close() }
        }

        val exportedInfos = targets.map { version ->
            val a = counts.getValue(version)
            EventVersionInfo(version, a.lines, a.minTs, a.maxTs)
        }
        val manifest = buildManifest(
            files = files,
            scan = scan,
            exported = exportedInfos,
            selectedVersions = selectedVersions,
            includeLegacy = includeLegacy,
            exportedLines = exportedLines,
            exportedAt = exportedAt,
            includeUserText = includeUserText,
        )
        val manifestText = Json { prettyPrint = true }.encodeToString(JsonObject.serializer(), manifest)
        val manifestFile = File(outputDir, MANIFEST_FILE_NAME)
        manifestFile.writeText(manifestText)

        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).apply {
            timeZone = TimeZone.getDefault()
        }.format(Date(exportedAt))
        var zipFile = File(outputDir, "tool-router-events-$stamp.zip")
        var suffix = 1
        while (zipFile.exists()) {
            zipFile = File(outputDir, "tool-router-events-$stamp-${suffix++}.zip")
        }
        ZipOutputStream(zipFile.outputStream().buffered()).use { zip ->
            listOf(sliceFiles.values.toList(), listOf(manifestFile)).flatten().forEach { file ->
                zip.putNextEntry(ZipEntry(file.name))
                file.inputStream().buffered().use { it.copyTo(zip) }
                zip.closeEntry()
            }
        }
        return ExportResult(
            zipFile = zipFile,
            manifestFile = manifestFile,
            exportedFiles = sliceFiles.values.toList() + manifestFile,
            manifest = manifest,
        )
    }

    fun appVersionOf(obj: JsonObject): String =
        (obj["app_version"] as? JsonPrimitive)?.contentOrNull
            ?.takeIf { it.isNotBlank() && it != "null" }
            ?: LEGACY_VERSION

    fun sliceFileName(appVersion: String): String =
        if (appVersion == LEGACY_VERSION) {
            "events-legacy.jsonl"
        } else {
            "events-${appVersion.replace('/', '_').replace(' ', '_')}.jsonl"
        }

    // 没有内容可清的行原样写出
    private fun withoutUserText(raw: String, obj: JsonObject): String {
        val text = (obj[USER_TEXT_FIELD] as? JsonPrimitive)?.contentOrNull
        if (text.isNullOrEmpty()) return raw
        return JsonObject(obj + (USER_TEXT_FIELD to JsonPrimitive(""))).toString()
    }

    private fun buildManifest(
        files: List<File>,
        scan: ScanResult,
        exported: List<EventVersionInfo>,
        selectedVersions: Set<String>?,
        includeLegacy: Boolean,
        exportedLines: Int,
        exportedAt: Long,
        includeUserText: Boolean,
    ): JsonObject {
        val versionsObj = buildJsonObject {
            exported.forEach { info ->
                put(info.appVersion, buildJsonObject {
                    put("file", sliceFileName(info.appVersion))
                    put("lines", info.lines)
                    put("min_ts", info.minTs?.let { JsonPrimitive(it) } ?: JsonNull)
                    put("max_ts", info.maxTs?.let { JsonPrimitive(it) } ?: JsonNull)
                    put("legacy", info.isLegacy)
                })
            }
        }
        val sourceVersionsObj = buildJsonObject {
            scan.versions.forEach { info ->
                put(info.appVersion, JsonPrimitive(info.lines))
            }
        }
        val nonLegacy = scan.versions.filterNot { it.isLegacy }.map { it.appVersion }
        val minVersion = nonLegacy.lastOrNull()
        val maxVersion = nonLegacy.firstOrNull()
        return buildJsonObject {
            put("exported_at", exportedAt)
            put("exported_at_iso", SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ssXXX", Locale.US).apply {
                timeZone = TimeZone.getDefault()
            }.format(Date(exportedAt)))
            put("source_files", JsonArray(files.map { JsonPrimitive(it.name) }))
            put("selected_versions", JsonArray((selectedVersions?.toList() ?: nonLegacy).map { JsonPrimitive(it) }))
            put("include_legacy", includeLegacy)
            put("include_user_text", includeUserText)
            put("total_source_lines", scan.totalLines)
            put("exported_lines", exportedLines)
            put("skipped_lines", scan.skippedLines)
            put("source_versions", sourceVersionsObj)
            put("versions", versionsObj)
            put("version_order", JsonArray(scan.versions.map { JsonPrimitive(it.appVersion) }))
            put("min_app_version", minVersion?.let { JsonPrimitive(it) } ?: JsonNull)
            put("max_app_version", maxVersion?.let { JsonPrimitive(it) } ?: JsonNull)
        }
    }

    private fun sortVersions(versions: Collection<String>): List<String> =
        versions.sortedWith(
            compareByDescending<String> { versionSortKey(it) }
                .thenByDescending { it }
        )

    private fun versionSortKey(version: String): Long {
        if (version == LEGACY_VERSION) return Long.MIN_VALUE
        return version.substringAfter('/', missingDelimiterValue = "")
            .toLongOrNull()
            ?: version.filter { it.isDigit() }.toLongOrNull()
            ?: 0L
    }

    private fun tsOf(obj: JsonObject): Long? =
        (obj["ts"] as? JsonPrimitive)?.contentOrNull?.toLongOrNull()

    private class Accumulator {
        var lines: Int = 0
        var minTs: Long? = null
        var maxTs: Long? = null

        fun add(ts: Long?) {
            lines++
            if (ts != null) {
                minTs = minTs?.let { minOf(it, ts) } ?: ts
                maxTs = maxTs?.let { maxOf(it, ts) } ?: ts
            }
        }
    }
}
package me.rerere.rikkahub.health

import android.content.Context
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.round

/**
 * Reliable, atomic local Nutrition Ledger stored under `filesDir/nutrition_health/`.
 *
 * All mutations write to a sibling temporary file, fsync the file descriptor, and atomically
 * replace the destination file so interrupted writes never corrupt existing nutrition records.
 */
class NutritionLedger(
    val directory: File,
) {
    val ledgerFile: File = File(directory, LEDGER_FILE_NAME)

    private val mutex: Mutex = directoryLocks.computeIfAbsent(directory.absolutePath) { Mutex() }

    suspend fun recordMeal(
        entry: MealNutritionEntry,
        syncer: NutritionHealthSyncer? = null,
    ): Pair<MealNutritionEntry, HealthConnectSyncOutcome> = mutex.withLock {
        val current = readEntriesLocked().toMutableList()
        val initialEntry = entry.copy(healthConnectSynced = false, healthConnectRecordId = null)
        val replaceIdx = current.indexOfFirst { it.entryId == initialEntry.entryId }
        if (replaceIdx >= 0) {
            current[replaceIdx] = initialEntry
        } else {
            current += initialEntry
        }
        writeEntriesLocked(current)

        val outcome = syncer?.syncMeal(initialEntry)
            ?: HealthConnectSyncOutcome.Fallback("syncer_unavailable")

        if (outcome is HealthConnectSyncOutcome.Synced) {
            val syncedEntry = initialEntry.copy(
                healthConnectSynced = true,
                healthConnectRecordId = outcome.recordId,
            )
            val idx = current.indexOfFirst { it.entryId == initialEntry.entryId }
            if (idx >= 0) {
                current[idx] = syncedEntry
                writeEntriesLocked(current)
            }
            return@withLock syncedEntry to outcome
        }

        initialEntry to outcome
    }

    suspend fun listAll(): List<MealNutritionEntry> = mutex.withLock {
        readEntriesLocked().sortedWith(compareBy<MealNutritionEntry> { it.timestampEpochMillis }.thenBy { it.entryId })
    }

    suspend fun querySummary(
        startDate: LocalDate,
        endDate: LocalDate,
        zoneId: ZoneId,
    ): NutritionQueryResult = mutex.withLock {
        require(!endDate.isBefore(startDate)) { "endDate ($endDate) must not be before startDate ($startDate)" }
        val entriesWithDate = readEntriesLocked()
            .map { entry -> entry to entryDateInZone(entry, zoneId) }
            .filter { (_, date) -> !date.isBefore(startDate) && !date.isAfter(endDate) }
            .sortedWith(compareBy<Pair<MealNutritionEntry, LocalDate>> { it.first.timestampEpochMillis }.thenBy { it.first.entryId })

        val matchingEntries = entriesWithDate.map { it.first }
        val grouped = entriesWithDate.groupBy({ it.second }, { it.first }).toSortedMap()

        val dailySummaries = grouped.map { (date, dayEntries) ->
            DailyNutritionSummary(
                date = date.toString(),
                mealCount = dayEntries.size,
                caloriesKcal = round2(dayEntries.sumOf { it.caloriesKcal }),
                proteinG = round2(dayEntries.sumOf { it.proteinG }),
                carbsG = round2(dayEntries.sumOf { it.carbsG }),
                fatG = round2(dayEntries.sumOf { it.fatG }),
                fiberG = round2(dayEntries.sumOf { it.fiberG ?: 0.0 }),
                sugarG = round2(dayEntries.sumOf { it.sugarG ?: 0.0 }),
                sodiumMg = round2(dayEntries.sumOf { it.sodiumMg ?: 0.0 }),
                entries = dayEntries,
            )
        }

        NutritionQueryResult(
            startDate = startDate.toString(),
            endDate = endDate.toString(),
            totalMeals = matchingEntries.size,
            totalCaloriesKcal = round2(matchingEntries.sumOf { it.caloriesKcal }),
            totalProteinG = round2(matchingEntries.sumOf { it.proteinG }),
            totalCarbsG = round2(matchingEntries.sumOf { it.carbsG }),
            totalFatG = round2(matchingEntries.sumOf { it.fatG }),
            totalFiberG = round2(matchingEntries.sumOf { it.fiberG ?: 0.0 }),
            totalSugarG = round2(matchingEntries.sumOf { it.sugarG ?: 0.0 }),
            totalSodiumMg = round2(matchingEntries.sumOf { it.sodiumMg ?: 0.0 }),
            dailySummaries = dailySummaries,
            entries = matchingEntries,
        )
    }

    suspend fun export(
        format: NutritionExportFormat,
        startDate: LocalDate? = null,
        endDate: LocalDate? = null,
        zoneId: ZoneId,
    ): NutritionExportResult = mutex.withLock {
        if (startDate != null && endDate != null) {
            require(!endDate.isBefore(startDate)) { "endDate ($endDate) must not be before startDate ($startDate)" }
        }
        val filtered = readEntriesLocked()
            .filter { entry ->
                val date = entryDateInZone(entry, zoneId)
                (startDate == null || !date.isBefore(startDate)) &&
                    (endDate == null || !date.isAfter(endDate))
            }
            .sortedWith(compareBy<MealNutritionEntry> { it.timestampEpochMillis }.thenBy { it.entryId })

        val content = when (format) {
            NutritionExportFormat.CSV -> renderCsv(filtered)
            NutritionExportFormat.MARKDOWN -> renderMarkdown(filtered)
        }
        val exportFile = File(directory, "nutrition_export.${format.fileExtension}")
        writeTextAtomically(exportFile, content)
        NutritionExportResult(
            format = format,
            exportPath = exportFile.absolutePath,
            entryCount = filtered.size,
            content = content,
        )
    }

    suspend fun deleteEntry(
        entryId: String,
        syncer: NutritionHealthSyncer? = null,
    ): DeleteMealOutcome? = mutex.withLock {
        val targetId = entryId.trim()
        if (targetId.isEmpty()) return@withLock null
        val current = readEntriesLocked()
        val existing = current.firstOrNull { it.entryId == targetId } ?: return@withLock null
        val remaining = current.filterNot { it.entryId == targetId }
        writeEntriesLocked(remaining)

        val hcDeleted = if (existing.healthConnectSynced && syncer != null) {
            syncer.deleteMeal(existing)
        } else {
            false
        }
        DeleteMealOutcome(deletedEntry = existing, healthConnectDeleted = hcDeleted)
    }

    private fun readEntriesLocked(): List<MealNutritionEntry> {
        if (!ledgerFile.exists()) return emptyList()
        val raw = ledgerFile.readText(Charsets.UTF_8)
        if (raw.isBlank()) {
            throw IOException("Corrupted nutrition ledger: ${ledgerFile.absolutePath} is empty")
        }
        return ledgerJson.decodeFromString<LedgerDocument>(raw).entries
    }

    private fun writeEntriesLocked(entries: List<MealNutritionEntry>) {
        val sorted = entries.sortedWith(compareBy<MealNutritionEntry> { it.timestampEpochMillis }.thenBy { it.entryId })
        val encoded = ledgerJson.encodeToString(LedgerDocument(version = CURRENT_VERSION, entries = sorted))
        writeTextAtomically(ledgerFile, encoded)
    }

    @Serializable
    private data class LedgerDocument(
        @SerialName("version")
        val version: Int = CURRENT_VERSION,
        @SerialName("entries")
        val entries: List<MealNutritionEntry> = emptyList(),
    )

    companion object {
        const val DIRECTORY_NAME = "nutrition_health"
        const val LEDGER_FILE_NAME = "ledger.json"
        private const val CURRENT_VERSION = 1

        private val directoryLocks = ConcurrentHashMap<String, Mutex>()

        private val ledgerJson = Json {
            prettyPrint = true
            encodeDefaults = true
            ignoreUnknownKeys = true
        }

        fun forContext(context: Context): NutritionLedger =
            NutritionLedger(File(context.filesDir, DIRECTORY_NAME))

        internal fun entryDateInZone(entry: MealNutritionEntry, zoneId: ZoneId): LocalDate =
            Instant.ofEpochMilli(entry.timestampEpochMillis).atZone(zoneId).toLocalDate()

        internal fun round2(value: Double): Double =
            round(value * 100.0) / 100.0

        internal fun formatNumber(value: Double): String {
            val rounded = round2(value)
            val asLong = rounded.toLong()
            return if (rounded == asLong.toDouble()) {
                asLong.toString()
            } else {
                String.format(Locale.US, "%.2f", rounded).trimEnd('0').trimEnd('.')
            }
        }

        internal fun renderCsv(entries: List<MealNutritionEntry>): String = buildString {
            appendLine(
                "entry_id,timestamp,date,meal_type,dishes,calories_kcal,protein_g,carbs_g,fat_g,fiber_g,sugar_g,sodium_mg,notes,health_connect_synced"
            )
            for (entry in entries) {
                val cols = listOf(
                    csvCell(entry.entryId),
                    csvCell(entry.timestampIso),
                    csvCell(entry.localDate),
                    csvCell(entry.mealType),
                    csvCell(entry.dishesSummary),
                    formatNumber(entry.caloriesKcal),
                    formatNumber(entry.proteinG),
                    formatNumber(entry.carbsG),
                    formatNumber(entry.fatG),
                    entry.fiberG?.let(::formatNumber).orEmpty(),
                    entry.sugarG?.let(::formatNumber).orEmpty(),
                    entry.sodiumMg?.let(::formatNumber).orEmpty(),
                    csvCell(entry.notes.orEmpty()),
                    entry.healthConnectSynced.toString(),
                )
                appendLine(cols.joinToString(","))
            }
        }

        internal fun renderMarkdown(entries: List<MealNutritionEntry>): String = buildString {
            appendLine("# Nutrition Health Export")
            appendLine()
            appendLine("- **Total Meals**: ${entries.size}")
            appendLine("- **Total Calories (kcal)**: ${formatNumber(entries.sumOf { it.caloriesKcal })}")
            appendLine("- **Total Protein (g)**: ${formatNumber(entries.sumOf { it.proteinG })}")
            appendLine("- **Total Carbs (g)**: ${formatNumber(entries.sumOf { it.carbsG })}")
            appendLine("- **Total Fat (g)**: ${formatNumber(entries.sumOf { it.fatG })}")
            appendLine()
            appendLine("| Entry ID | Timestamp | Meal | Dishes | Calories (kcal) | Protein (g) | Carbs (g) | Fat (g) | Fiber (g) | Sugar (g) | Sodium (mg) | Notes | Health Connect |")
            appendLine("| --- | --- | --- | --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | --- | --- |")
            for (entry in entries) {
                append("| ").append(mdCell(entry.entryId))
                append(" | ").append(mdCell(entry.timestampIso))
                append(" | ").append(mdCell(entry.mealType))
                append(" | ").append(mdCell(entry.dishesSummary))
                append(" | ").append(formatNumber(entry.caloriesKcal))
                append(" | ").append(formatNumber(entry.proteinG))
                append(" | ").append(formatNumber(entry.carbsG))
                append(" | ").append(formatNumber(entry.fatG))
                append(" | ").append(entry.fiberG?.let(::formatNumber) ?: "-")
                append(" | ").append(entry.sugarG?.let(::formatNumber) ?: "-")
                append(" | ").append(entry.sodiumMg?.let(::formatNumber) ?: "-")
                append(" | ").append(entry.notes?.takeIf { it.isNotBlank() }?.let(::mdCell) ?: "-")
                append(" | ").append(if (entry.healthConnectSynced) "synced" else "local")
                appendLine(" |")
            }
        }

        private fun csvCell(raw: String): String {
            if (raw.isEmpty()) return ""
            val needsQuotes = raw.any { it == ',' || it == '"' || it == '\n' || it == '\r' } ||
                raw.first().isWhitespace() ||
                raw.last().isWhitespace()
            return if (needsQuotes) {
                "\"${raw.replace("\"", "\"\"")}\""
            } else {
                raw
            }
        }

        private fun mdCell(raw: String): String =
            raw.replace("\\", "\\\\")
                .replace("|", "\\|")
                .replace("\r\n", "<br>")
                .replace("\n", "<br>")
                .replace("\r", "<br>")
                .trim()

        internal fun writeTextAtomically(target: File, content: String) {
            val parent = target.parentFile
                ?: throw IOException("Target file has no parent directory: ${target.path}")
            if (!parent.exists() && !parent.mkdirs() && !parent.exists()) {
                throw IOException("Failed to create nutrition ledger directory: ${parent.absolutePath}")
            }
            val tmpFile = File(parent, ".${target.name}.tmp.${UUID.randomUUID()}")
            try {
                FileOutputStream(tmpFile).use { fos ->
                    fos.write(content.toByteArray(Charsets.UTF_8))
                    fos.flush()
                    fos.fd.sync()
                }
                try {
                    Files.move(
                        tmpFile.toPath(),
                        target.toPath(),
                        StandardCopyOption.REPLACE_EXISTING,
                        StandardCopyOption.ATOMIC_MOVE,
                    )
                } catch (_: AtomicMoveNotSupportedException) {
                    Files.move(
                        tmpFile.toPath(),
                        target.toPath(),
                        StandardCopyOption.REPLACE_EXISTING,
                    )
                }
            } finally {
                if (tmpFile.exists()) {
                    tmpFile.delete()
                }
            }
        }
    }
}
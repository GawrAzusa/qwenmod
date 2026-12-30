package me.rerere.rikkahub.data.ai.tools.local

import android.content.Context
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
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
import me.rerere.rikkahub.health.DailyNutritionSummary
import me.rerere.rikkahub.health.HealthConnectSyncOutcome
import me.rerere.rikkahub.health.MealNutritionEntry
import me.rerere.rikkahub.health.NutritionExportFormat
import me.rerere.rikkahub.health.NutritionHealthSyncer
import me.rerere.rikkahub.health.NutritionHealthSyncers
import me.rerere.rikkahub.health.NutritionLedger
import me.rerere.rikkahub.health.NutritionMealType
import java.io.IOException
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeParseException
import java.util.UUID

const val NUTRITION_HEALTH_TOOL_NAME = "nutrition_health"

private const val MAX_CALORIES_KCAL = 20_000.0
private const val MAX_MACRO_GRAMS = 5_000.0
private const val MAX_SODIUM_MG = 100_000.0
private const val MAX_NOTES_CHARS = 500
private const val MAX_DISH_ITEMS = 30
private const val MAX_DISH_CHARS = 120

fun buildNutritionHealthTool(
    context: Context,
    ledger: NutritionLedger = NutritionLedger.forContext(context),
    syncer: NutritionHealthSyncer = NutritionHealthSyncers.create(context),
    clockProvider: () -> Clock = { Clock.systemDefaultZone() },
): Tool = Tool(
    name = NUTRITION_HEALTH_TOOL_NAME,
    description = """
        Record and query meal nutrition logs after multimodal vision analyzes a meal photo or user describes a meal.
        Persists every meal atomically in the local nutrition ledger and syncs to Android 14+ Health Connect when
        WRITE_NUTRITION permission and Health Connect service are available.
        Supported actions:
        - log_meal: record a meal (meal_type: breakfast|lunch|dinner|snack, optional timestamp ISO-8601, dishes array or summary,
          calories_kcal, protein_g, carbs_g, fat_g, optional fiber_g, sugar_g, sodium_mg, notes).
        - query_summary: query daily macro totals and meal entries for a single date (YYYY-MM-DD) or start_date..end_date range.
        - export: render and save clean csv or markdown export under filesDir/nutrition_health/ and return export_path + content.
        - delete_entry: delete a recorded meal by entry_id (for user edits/corrections).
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
                                JsonPrimitive("log_meal"),
                                JsonPrimitive("query_summary"),
                                JsonPrimitive("export"),
                                JsonPrimitive("delete_entry"),
                            )
                        ),
                    )
                    put("description", "Operation to execute: log_meal, query_summary, export, or delete_entry.")
                })
                put("meal_type", buildJsonObject {
                    put("type", "string")
                    put(
                        "enum",
                        JsonArray(
                            listOf(
                                JsonPrimitive("breakfast"),
                                JsonPrimitive("lunch"),
                                JsonPrimitive("dinner"),
                                JsonPrimitive("snack"),
                            )
                        ),
                    )
                    put("description", "Required for log_meal: breakfast, lunch, dinner, or snack.")
                })
                put("timestamp", buildJsonObject {
                    put("type", "string")
                    put("description", "Optional ISO-8601 timestamp for log_meal (e.g. 2026-12-30T12:30:00+08:00). Defaults to current time if omitted.")
                })
                put("dishes", buildJsonObject {
                    put("type", "array")
                    put("items", buildJsonObject { put("type", "string") })
                    put("description", "Required for log_meal: list of dish names/portions (or pass a comma-separated string).")
                })
                put("calories_kcal", buildJsonObject {
                    put("type", "number")
                    put("description", "Required for log_meal: estimated total energy in kilocalories (kcal), >= 0.")
                })
                put("protein_g", buildJsonObject {
                    put("type", "number")
                    put("description", "Required for log_meal: protein in grams (g), >= 0.")
                })
                put("carbs_g", buildJsonObject {
                    put("type", "number")
                    put("description", "Required for log_meal: total carbohydrates in grams (g), >= 0.")
                })
                put("fat_g", buildJsonObject {
                    put("type", "number")
                    put("description", "Required for log_meal: total fat in grams (g), >= 0.")
                })
                put("fiber_g", buildJsonObject {
                    put("type", "number")
                    put("description", "Optional for log_meal: dietary fiber in grams (g), >= 0.")
                })
                put("sugar_g", buildJsonObject {
                    put("type", "number")
                    put("description", "Optional for log_meal: sugar in grams (g), >= 0.")
                })
                put("sodium_mg", buildJsonObject {
                    put("type", "number")
                    put("description", "Optional for log_meal: sodium in milligrams (mg), >= 0.")
                })
                put("notes", buildJsonObject {
                    put("type", "string")
                    put("description", "Optional notes or estimation remarks for log_meal.")
                })
                put("date", buildJsonObject {
                    put("type", "string")
                    put("description", "Optional single date (YYYY-MM-DD) for query_summary or export.")
                })
                put("start_date", buildJsonObject {
                    put("type", "string")
                    put("description", "Optional start date (YYYY-MM-DD, inclusive) for query_summary or export.")
                })
                put("end_date", buildJsonObject {
                    put("type", "string")
                    put("description", "Optional end date (YYYY-MM-DD, inclusive) for query_summary or export.")
                })
                put("format", buildJsonObject {
                    put("type", "string")
                    put("enum", JsonArray(listOf(JsonPrimitive("csv"), JsonPrimitive("markdown"))))
                    put("description", "Required for export: csv or markdown.")
                })
                put("entry_id", buildJsonObject {
                    put("type", "string")
                    put("description", "Required for delete_entry: exact entry_id returned by log_meal or query_summary.")
                })
            },
            required = listOf("action"),
        )
    },
    execute = { rawArgs ->
        val args = rawArgs.jsonObject
        val clock = clockProvider()
        val action = args["action"]?.asNonBlankString()
        val payload = try {
            when (action) {
                "log_meal" -> executeLogMeal(args, ledger, syncer, clock)
                "query_summary" -> executeQuerySummary(args, ledger, clock)
                "export" -> executeExport(args, ledger, clock)
                "delete_entry" -> executeDeleteEntry(args, ledger, syncer)
                null -> errorJson("INVALID_ACTION: action is required")
                else -> errorJson("INVALID_ACTION: unknown action '$action'")
            }
        } catch (e: IOException) {
            errorJson("LEDGER_IO_ERROR: ${e.message ?: "failed to access local nutrition ledger"}")
        } catch (e: kotlinx.serialization.SerializationException) {
            errorJson("LEDGER_CORRUPTED: ${e.message ?: "local nutrition ledger JSON is corrupted"}")
        }
        listOf(UIMessagePart.Text(payload.toString()))
    },
)

private suspend fun executeLogMeal(
    args: JsonObject,
    ledger: NutritionLedger,
    syncer: NutritionHealthSyncer,
    clock: Clock,
): JsonObject {
    val rawMealType = args["meal_type"]?.asNonBlankString()
        ?: return errorJson("INVALID_MEAL_TYPE: meal_type is required (breakfast, lunch, dinner, or snack)")
    val mealType = NutritionMealType.fromWire(rawMealType)
        ?: return errorJson("INVALID_MEAL_TYPE: unsupported meal_type '$rawMealType' (must be breakfast, lunch, dinner, or snack)")

    val zone = clock.zone
    val instant = when (val ts = parseMealTimestamp(args["timestamp"], clock)) {
        is ParsedResult.Ok -> ts.value
        is ParsedResult.Err -> return errorJson(ts.message)
    }

    val dishes = parseDishes(args["dishes"] ?: args["dishes_summary"])
    if (dishes.isEmpty()) {
        return errorJson("MISSING_DISHES: dishes array or non-empty dish summary is required for log_meal")
    }

    val calories = when (val r = parseRequiredNumber(args, "calories_kcal", MAX_CALORIES_KCAL)) {
        is ParsedResult.Ok -> r.value
        is ParsedResult.Err -> return errorJson(r.message)
    }
    val protein = when (val r = parseRequiredNumber(args, "protein_g", MAX_MACRO_GRAMS)) {
        is ParsedResult.Ok -> r.value
        is ParsedResult.Err -> return errorJson(r.message)
    }
    val carbs = when (val r = parseRequiredNumber(args, "carbs_g", MAX_MACRO_GRAMS)) {
        is ParsedResult.Ok -> r.value
        is ParsedResult.Err -> return errorJson(r.message)
    }
    val fat = when (val r = parseRequiredNumber(args, "fat_g", MAX_MACRO_GRAMS)) {
        is ParsedResult.Ok -> r.value
        is ParsedResult.Err -> return errorJson(r.message)
    }
    val fiber = when (val r = parseOptionalNumber(args, "fiber_g", MAX_MACRO_GRAMS)) {
        is ParsedResult.Ok -> r.value
        is ParsedResult.Err -> return errorJson(r.message)
    }
    val sugar = when (val r = parseOptionalNumber(args, "sugar_g", MAX_MACRO_GRAMS)) {
        is ParsedResult.Ok -> r.value
        is ParsedResult.Err -> return errorJson(r.message)
    }
    val sodium = when (val r = parseOptionalNumber(args, "sodium_mg", MAX_SODIUM_MG)) {
        is ParsedResult.Ok -> r.value
        is ParsedResult.Err -> return errorJson(r.message)
    }

    val notes = args["notes"]?.asNonBlankString()?.take(MAX_NOTES_CHARS)
    val zoned = instant.atZone(zone)
    val entryId = "meal_${instant.toEpochMilli()}_${UUID.randomUUID().toString().replace("-", "").take(8)}"

    val draft = MealNutritionEntry(
        entryId = entryId,
        mealType = mealType.wireName,
        timestampEpochMillis = instant.toEpochMilli(),
        timestampIso = zoned.toOffsetDateTime().format(DateTimeFormatter.ISO_OFFSET_DATE_TIME),
        localDate = zoned.toLocalDate().toString(),
        dishes = dishes,
        caloriesKcal = calories,
        proteinG = protein,
        carbsG = carbs,
        fatG = fat,
        fiberG = fiber,
        sugarG = sugar,
        sodiumMg = sodium,
        notes = notes,
    )

    val (saved, syncOutcome) = ledger.recordMeal(draft, syncer)
    val status = if (syncOutcome.synced) "synced_to_health_connect" else "saved_to_local_ledger"
    val hcStatus = when (syncOutcome) {
        is HealthConnectSyncOutcome.Synced -> "synced"
        is HealthConnectSyncOutcome.Fallback -> syncOutcome.reason
    }

    return buildJsonObject {
        put("status", status)
        put("saved_to_local_ledger", true)
        put("health_connect_synced", saved.healthConnectSynced)
        put("health_connect_status", hcStatus)
        put("entry_id", saved.entryId)
        put("entry", saved.toJsonObject())
    }
}

private suspend fun executeQuerySummary(
    args: JsonObject,
    ledger: NutritionLedger,
    clock: Clock,
): JsonObject {
    val zone = clock.zone
    val (startDate, endDate) = when (val range = resolveDateRange(args, clock, defaultToToday = true)) {
        is ParsedResult.Ok -> checkNotNull(range.value)
        is ParsedResult.Err -> return errorJson(range.message)
    }

    val result = ledger.querySummary(startDate = startDate, endDate = endDate, zoneId = zone)
    return buildJsonObject {
        put("start_date", result.startDate)
        put("end_date", result.endDate)
        put("total_meals", result.totalMeals)
        put("totals", buildJsonObject {
            put("calories_kcal", result.totalCaloriesKcal)
            put("protein_g", result.totalProteinG)
            put("carbs_g", result.totalCarbsG)
            put("fat_g", result.totalFatG)
            put("fiber_g", result.totalFiberG)
            put("sugar_g", result.totalSugarG)
            put("sodium_mg", result.totalSodiumMg)
        })
        put("daily_summaries", JsonArray(result.dailySummaries.map { it.toJsonObject() }))
        put("entries", JsonArray(result.entries.map { it.toJsonObject() }))
    }
}

private suspend fun executeExport(
    args: JsonObject,
    ledger: NutritionLedger,
    clock: Clock,
): JsonObject {
    val rawFormat = args["format"]?.asNonBlankString()
        ?: return errorJson("INVALID_FORMAT: format is required and must be 'csv' or 'markdown'")
    val format = NutritionExportFormat.fromWire(rawFormat)
        ?: return errorJson("INVALID_FORMAT: unsupported export format '$rawFormat' (must be 'csv' or 'markdown')")

    val range = when (val parsed = resolveDateRange(args, clock, defaultToToday = false)) {
        is ParsedResult.Ok -> parsed.value
        is ParsedResult.Err -> return errorJson(parsed.message)
    }

    val exported = ledger.export(
        format = format,
        startDate = range?.first,
        endDate = range?.second,
        zoneId = clock.zone,
    )
    return buildJsonObject {
        put("format", exported.format.wireName)
        put("export_path", exported.exportPath)
        put("entry_count", exported.entryCount)
        put("content", exported.content)
    }
}

private suspend fun executeDeleteEntry(
    args: JsonObject,
    ledger: NutritionLedger,
    syncer: NutritionHealthSyncer,
): JsonObject {
    val entryId = args["entry_id"]?.asNonBlankString()
        ?: return errorJson("MISSING_ENTRY_ID: entry_id is required for delete_entry")
    val outcome = ledger.deleteEntry(entryId, syncer)
        ?: return errorJson("ENTRY_NOT_FOUND: no meal entry found with entry_id '$entryId'")

    return buildJsonObject {
        put("deleted", true)
        put("entry_id", outcome.deletedEntry.entryId)
        put("health_connect_deleted", outcome.healthConnectDeleted)
    }
}

private sealed interface ParsedResult<out T> {
    data class Ok<T>(val value: T) : ParsedResult<T>
    data class Err(val message: String) : ParsedResult<Nothing>
}

private fun parseMealTimestamp(rawElement: JsonElement?, clock: Clock): ParsedResult<Instant> {
    if (rawElement == null || rawElement is JsonNull) return ParsedResult.Ok(clock.instant())
    val raw = (rawElement as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
    if (raw.isEmpty()) return ParsedResult.Ok(clock.instant())

    raw.toLongOrNull()?.let { numeric ->
        val epochMs = if (numeric in 1_000_000_000L..9_999_999_999L) numeric * 1_000L else numeric
        return ParsedResult.Ok(Instant.ofEpochMilli(epochMs))
    }

    val zone: ZoneId = clock.zone
    return try {
        val instant = try {
            Instant.parse(raw)
        } catch (_: DateTimeParseException) {
            try {
                OffsetDateTime.parse(raw).toInstant()
            } catch (_: DateTimeParseException) {
                try {
                    ZonedDateTime.parse(raw).toInstant()
                } catch (_: DateTimeParseException) {
                    val normalizedLocal = raw.replace(' ', 'T')
                    LocalDateTime.parse(normalizedLocal).atZone(zone).toInstant()
                }
            }
        }
        ParsedResult.Ok(instant)
    } catch (_: DateTimeParseException) {
        ParsedResult.Err("INVALID_TIMESTAMP: cannot parse timestamp '$raw' (expected ISO-8601 datetime or epoch millis)")
    }
}

private fun resolveDateRange(
    args: JsonObject,
    clock: Clock,
    defaultToToday: Boolean,
): ParsedResult<Pair<LocalDate, LocalDate>?> {
    val singleDateRaw = args["date"]?.asNonBlankString()
    val startDateRaw = args["start_date"]?.asNonBlankString()
    val endDateRaw = args["end_date"]?.asNonBlankString()

    if (singleDateRaw != null) {
        val date = parseIsoDate(singleDateRaw, "date")
            ?: return ParsedResult.Err("INVALID_DATE: date '$singleDateRaw' must be YYYY-MM-DD")
        return ParsedResult.Ok(date to date)
    }

    if (startDateRaw == null && endDateRaw == null) {
        if (!defaultToToday) return ParsedResult.Ok(null)
        val today = LocalDate.now(clock)
        return ParsedResult.Ok(today to today)
    }

    val today = LocalDate.now(clock)
    val startDate = if (startDateRaw != null) {
        parseIsoDate(startDateRaw, "start_date")
            ?: return ParsedResult.Err("INVALID_DATE: start_date '$startDateRaw' must be YYYY-MM-DD")
    } else {
        checkNotNull(endDateRaw)
        parseIsoDate(endDateRaw, "end_date")
            ?: return ParsedResult.Err("INVALID_DATE: end_date '$endDateRaw' must be YYYY-MM-DD")
    }

    val endDate = if (endDateRaw != null) {
        parseIsoDate(endDateRaw, "end_date")
            ?: return ParsedResult.Err("INVALID_DATE: end_date '$endDateRaw' must be YYYY-MM-DD")
    } else {
        maxOf(startDate, today)
    }

    if (endDate.isBefore(startDate)) {
        return ParsedResult.Err("INVALID_DATE_RANGE: end_date ($endDate) cannot be before start_date ($startDate)")
    }
    return ParsedResult.Ok(startDate to endDate)
}

private fun parseIsoDate(raw: String, @Suppress("UNUSED_PARAMETER") fieldName: String): LocalDate? =
    try {
        LocalDate.parse(raw.trim(), DateTimeFormatter.ISO_LOCAL_DATE)
    } catch (_: DateTimeParseException) {
        null
    }

private fun parseDishes(element: JsonElement?): List<String> {
    if (element == null || element is JsonNull) return emptyList()
    val items = when (element) {
        is JsonArray -> element.mapNotNull { item ->
            when (item) {
                is JsonPrimitive -> item.contentOrNull
                is JsonObject -> (item["name"] ?: item["dish"] ?: item["title"])?.asNonBlankString()
                else -> null
            }
        }
        is JsonPrimitive -> {
            val text = element.contentOrNull.orEmpty()
            text.split(',', '，', '、', ';', '；', '\n')
        }
        else -> emptyList()
    }
    return items.asSequence()
        .map { it.trim().replace(Regex("""\s+"""), " ").take(MAX_DISH_CHARS) }
        .filter { it.isNotEmpty() }
        .take(MAX_DISH_ITEMS)
        .toList()
}

private fun parseRequiredNumber(args: JsonObject, key: String, maxAllowed: Double): ParsedResult<Double> {
    val element = args[key]
    if (element == null || element is JsonNull) {
        return ParsedResult.Err("MISSING_MACRO: '$key' is required for log_meal")
    }
    val value = (element as? JsonPrimitive)?.contentOrNull?.trim()?.toDoubleOrNull()
        ?: return ParsedResult.Err("INVALID_MACRO: '$key' must be a valid number")
    if (!value.isFinite() || value < 0.0 || value > maxAllowed) {
        return ParsedResult.Err("INVALID_MACRO: '$key' ($value) must be between 0 and ${maxAllowed.toInt()}")
    }
    return ParsedResult.Ok(NutritionLedger.round2(value))
}

private fun parseOptionalNumber(args: JsonObject, key: String, maxAllowed: Double): ParsedResult<Double?> {
    val element = args[key] ?: return ParsedResult.Ok(null)
    if (element is JsonNull) return ParsedResult.Ok(null)
    val raw = (element as? JsonPrimitive)?.contentOrNull?.trim()
        ?: return ParsedResult.Err("INVALID_MACRO: '$key' must be a valid number")
    if (raw.isEmpty()) return ParsedResult.Ok(null)
    val value = raw.toDoubleOrNull()
        ?: return ParsedResult.Err("INVALID_MACRO: '$key' must be a valid number")
    if (!value.isFinite() || value < 0.0 || value > maxAllowed) {
        return ParsedResult.Err("INVALID_MACRO: '$key' ($value) must be between 0 and ${maxAllowed.toInt()}")
    }
    return ParsedResult.Ok(NutritionLedger.round2(value))
}

private fun JsonElement.asNonBlankString(): String? =
    if (this is JsonNull) null else (this as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }

private fun MealNutritionEntry.toJsonObject(): JsonObject = buildJsonObject {
    put("entry_id", entryId)
    put("meal_type", mealType)
    put("timestamp", timestampIso)
    put("timestamp_epoch_ms", timestampEpochMillis)
    put("date", localDate)
    put("dishes", JsonArray(dishes.map(::JsonPrimitive)))
    put("dishes_summary", dishesSummary)
    put("calories_kcal", caloriesKcal)
    put("protein_g", proteinG)
    put("carbs_g", carbsG)
    put("fat_g", fatG)
    fiberG?.let { put("fiber_g", it) }
    sugarG?.let { put("sugar_g", it) }
    sodiumMg?.let { put("sodium_mg", it) }
    notes?.let { put("notes", it) }
    put("health_connect_synced", healthConnectSynced)
    healthConnectRecordId?.let { put("health_connect_record_id", it) }
}

private fun DailyNutritionSummary.toJsonObject(): JsonObject = buildJsonObject {
    put("date", date)
    put("meal_count", mealCount)
    put("calories_kcal", caloriesKcal)
    put("protein_g", proteinG)
    put("carbs_g", carbsG)
    put("fat_g", fatG)
    put("fiber_g", fiberG)
    put("sugar_g", sugarG)
    put("sodium_mg", sodiumMg)
}

private fun errorJson(message: String): JsonObject =
    buildJsonObject { put("error", message) }

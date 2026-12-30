package me.rerere.rikkahub.health

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import java.util.Locale

enum class NutritionMealType(val wireName: String) {
    BREAKFAST("breakfast"),
    LUNCH("lunch"),
    DINNER("dinner"),
    SNACK("snack");

    companion object {
        fun fromWire(raw: String): NutritionMealType? {
            val normalized = raw.trim().lowercase(Locale.ROOT)
            return entries.firstOrNull { it.wireName == normalized }
        }
    }
}

enum class NutritionExportFormat(val wireName: String, val fileExtension: String) {
    CSV("csv", "csv"),
    MARKDOWN("markdown", "md");

    companion object {
        fun fromWire(raw: String): NutritionExportFormat? {
            val normalized = raw.trim().lowercase(Locale.ROOT)
            return entries.firstOrNull { it.wireName == normalized }
        }
    }
}

@Serializable
data class MealNutritionEntry(
    @SerialName("entry_id")
    val entryId: String,
    @SerialName("meal_type")
    val mealType: String,
    @SerialName("timestamp_epoch_ms")
    val timestampEpochMillis: Long,
    @SerialName("timestamp")
    val timestampIso: String,
    @SerialName("date")
    val localDate: String,
    @SerialName("dishes")
    val dishes: List<String>,
    @SerialName("calories_kcal")
    val caloriesKcal: Double,
    @SerialName("protein_g")
    val proteinG: Double,
    @SerialName("carbs_g")
    val carbsG: Double,
    @SerialName("fat_g")
    val fatG: Double,
    @SerialName("fiber_g")
    val fiberG: Double? = null,
    @SerialName("sugar_g")
    val sugarG: Double? = null,
    @SerialName("sodium_mg")
    val sodiumMg: Double? = null,
    @SerialName("notes")
    val notes: String? = null,
    @SerialName("health_connect_synced")
    val healthConnectSynced: Boolean = false,
    @SerialName("health_connect_record_id")
    val healthConnectRecordId: String? = null,
) {
    val dishesSummary: String
        get() = dishes.joinToString(", ")
}

data class DailyNutritionSummary(
    val date: String,
    val mealCount: Int,
    val caloriesKcal: Double,
    val proteinG: Double,
    val carbsG: Double,
    val fatG: Double,
    val fiberG: Double,
    val sugarG: Double,
    val sodiumMg: Double,
    val entries: List<MealNutritionEntry>,
)

data class NutritionQueryResult(
    val startDate: String,
    val endDate: String,
    val totalMeals: Int,
    val totalCaloriesKcal: Double,
    val totalProteinG: Double,
    val totalCarbsG: Double,
    val totalFatG: Double,
    val totalFiberG: Double,
    val totalSugarG: Double,
    val totalSodiumMg: Double,
    val dailySummaries: List<DailyNutritionSummary>,
    val entries: List<MealNutritionEntry>,
)

data class NutritionExportResult(
    val format: NutritionExportFormat,
    val exportPath: String,
    val entryCount: Int,
    val content: String,
)

data class DeleteMealOutcome(
    val deletedEntry: MealNutritionEntry,
    val healthConnectDeleted: Boolean,
)

sealed interface HealthConnectSyncOutcome {
    val synced: Boolean

    data class Synced(val recordId: String? = null) : HealthConnectSyncOutcome {
        override val synced: Boolean = true
    }

    data class Fallback(val reason: String) : HealthConnectSyncOutcome {
        override val synced: Boolean = false
    }
}

interface NutritionHealthSyncer {
    suspend fun syncMeal(entry: MealNutritionEntry): HealthConnectSyncOutcome
    suspend fun deleteMeal(entry: MealNutritionEntry): Boolean
}

package me.rerere.rikkahub.health

import android.content.Context
import android.content.pm.PackageManager
import android.health.connect.HealthConnectException
import android.health.connect.HealthConnectManager
import android.health.connect.HealthPermissions
import android.health.connect.InsertRecordsResponse
import android.health.connect.RecordIdFilter
import android.health.connect.datatypes.DataOrigin
import android.health.connect.datatypes.MealType
import android.health.connect.datatypes.Metadata
import android.health.connect.datatypes.NutritionRecord
import android.health.connect.datatypes.units.Energy
import android.health.connect.datatypes.units.Mass
import android.os.Build
import android.os.OutcomeReceiver
import androidx.annotation.RequiresApi
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import java.time.Instant
import java.time.ZoneId
import java.util.Locale
import java.util.concurrent.Executor
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

object NutritionHealthSyncers {
    const val WRITE_NUTRITION_PERMISSION = "android.permission.health.WRITE_NUTRITION"

    fun create(context: Context): NutritionHealthSyncer {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            return UnsupportedSdkNutritionSyncer
        }
        return HealthConnectNutritionSync(context)
    }

    internal object UnsupportedSdkNutritionSyncer : NutritionHealthSyncer {
        override suspend fun syncMeal(entry: MealNutritionEntry): HealthConnectSyncOutcome =
            HealthConnectSyncOutcome.Fallback("sdk_below_34")

        override suspend fun deleteMeal(entry: MealNutritionEntry): Boolean = false
    }
}

/**
 * Android 14+ (`API 34+`) framework Health Connect adapter using `android.health.connect.HealthConnectManager`
 * and `android.health.connect.datatypes.NutritionRecord`.
 *
 * Non-blocking degradation rules:
 * - Never launches a permission prompt.
 * - If `< API 34`, Health Connect service is absent, `android.permission.health.WRITE_NUTRITION` is not granted,
 *   or Health Connect binder returns an error/timeout, smoothly returns [HealthConnectSyncOutcome.Fallback]
 *   so local ledger persistence succeeds with `health_connect_synced = false`.
 */
@RequiresApi(Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
class HealthConnectNutritionSync internal constructor(
    private val sdkIntProvider: () -> Int,
    private val hasWritePermission: () -> Boolean,
    private val isServiceAvailable: () -> Boolean,
    private val insertPlatformRecord: suspend (MealNutritionEntry) -> String?,
    private val deletePlatformRecord: suspend (MealNutritionEntry) -> Boolean,
    private val timeoutMs: Long = DEFAULT_SYNC_TIMEOUT_MS,
) : NutritionHealthSyncer {

    constructor(context: Context) : this(
        sdkIntProvider = { Build.VERSION.SDK_INT },
        hasWritePermission = {
            context.checkSelfPermission(HealthPermissions.WRITE_NUTRITION) == PackageManager.PERMISSION_GRANTED
        },
        isServiceAvailable = {
            context.getSystemService(HealthConnectManager::class.java) != null
        },
        insertPlatformRecord = { entry ->
            val manager = checkNotNull(context.getSystemService(HealthConnectManager::class.java)) {
                "HealthConnectManager unavailable"
            }
            insertIntoHealthConnect(context, manager, entry)
        },
        deletePlatformRecord = { entry ->
            val manager = context.getSystemService(HealthConnectManager::class.java)
            if (manager == null) false else deleteFromHealthConnect(manager, entry)
        },
    )

    override suspend fun syncMeal(entry: MealNutritionEntry): HealthConnectSyncOutcome {
        if (sdkIntProvider() < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            return HealthConnectSyncOutcome.Fallback("sdk_below_34")
        }
        val permissionGranted = try {
            hasWritePermission()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            return HealthConnectSyncOutcome.Fallback("permission_check_unavailable")
        }
        if (!permissionGranted) {
            return HealthConnectSyncOutcome.Fallback("permission_not_granted")
        }

        val serviceReady = try {
            isServiceAvailable()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            return HealthConnectSyncOutcome.Fallback("service_unavailable")
        }
        if (!serviceReady) {
            return HealthConnectSyncOutcome.Fallback("service_unavailable")
        }

        return try {
            var insertedRecordId: String? = null
            val finishedInTime = withTimeoutOrNull(timeoutMs) {
                insertedRecordId = insertPlatformRecord(entry)
                true
            }
            if (finishedInTime == true) {
                HealthConnectSyncOutcome.Synced(insertedRecordId)
            } else {
                HealthConnectSyncOutcome.Fallback("sync_timeout")
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: SecurityException) {
            HealthConnectSyncOutcome.Fallback("permission_not_granted")
        } catch (_: Exception) {
            HealthConnectSyncOutcome.Fallback("sync_failed")
        }
    }

    override suspend fun deleteMeal(entry: MealNutritionEntry): Boolean {
        if (sdkIntProvider() < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) return false
        return try {
            if (!hasWritePermission() || !isServiceAvailable()) return false
            withTimeoutOrNull(timeoutMs) {
                deletePlatformRecord(entry)
            } ?: false
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            false
        }
    }

    companion object {
        internal const val DEFAULT_SYNC_TIMEOUT_MS = 3_000L
        private const val MEAL_INTERVAL_SECONDS = 60L
        private const val MAX_MEAL_NAME_CHARS = 120
        private val DIRECT_EXECUTOR = Executor { runnable -> runnable.run() }

        /**
         * Platform `android.health.connect.datatypes.units.Energy.fromCalories(double)` takes calories (cal),
         * whereas meal nutrition records store kilocalories (kcal). `1 kcal == 1000.0 cal`.
         */
        internal fun kcalToPlatformCalories(kcal: Double): Double = kcal * 1_000.0

        /**
         * Platform `NutritionRecord.Builder.setSodium(Mass)` takes `Mass.fromGrams(double)`.
         * `1000 mg == 1.0 g`.
         */
        internal fun sodiumMgToGrams(sodiumMg: Double): Double = sodiumMg / 1_000.0

        /**
         * Platform `NutritionRecord` extends `IntervalRecord`, which enforces `startTime.isBefore(endTime)`.
         */
        internal fun computeMealInterval(timestampEpochMillis: Long): Pair<Instant, Instant> {
            val start = Instant.ofEpochMilli(timestampEpochMillis)
            val end = start.plusSeconds(MEAL_INTERVAL_SECONDS)
            return start to end
        }

        internal fun toPlatformMealType(mealType: String): Int =
            when (mealType.trim().lowercase(Locale.ROOT)) {
                "breakfast" -> MealType.MEAL_TYPE_BREAKFAST
                "lunch" -> MealType.MEAL_TYPE_LUNCH
                "dinner" -> MealType.MEAL_TYPE_DINNER
                "snack" -> MealType.MEAL_TYPE_SNACK
                else -> MealType.MEAL_TYPE_UNKNOWN
            }

        internal fun formatMealName(entry: MealNutritionEntry): String {
            val joined = entry.dishesSummary.trim()
            if (joined.length <= MAX_MEAL_NAME_CHARS) return joined
            return joined.take(MAX_MEAL_NAME_CHARS - 1).trimEnd() + "…"
        }

        @RequiresApi(Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
        private fun buildPlatformNutritionRecord(
            packageName: String,
            entry: MealNutritionEntry,
            zoneId: ZoneId = ZoneId.systemDefault(),
        ): NutritionRecord {
            val dataOrigin = DataOrigin.Builder()
                .setPackageName(packageName)
                .build()
            val metadata = Metadata.Builder()
                .setDataOrigin(dataOrigin)
                .setClientRecordId(entry.entryId)
                .setClientRecordVersion(1L)
                .setRecordingMethod(Metadata.RECORDING_METHOD_MANUAL_ENTRY)
                .build()

            val (startTime, endTime) = computeMealInterval(entry.timestampEpochMillis)
            val zoneOffset = zoneId.rules.getOffset(startTime)

            val builder = NutritionRecord.Builder(metadata, startTime, endTime)
                .setStartZoneOffset(zoneOffset)
                .setEndZoneOffset(zoneOffset)
                .setMealType(toPlatformMealType(entry.mealType))
                .setEnergy(Energy.fromCalories(kcalToPlatformCalories(entry.caloriesKcal)))
                .setProtein(Mass.fromGrams(entry.proteinG))
                .setTotalCarbohydrate(Mass.fromGrams(entry.carbsG))
                .setTotalFat(Mass.fromGrams(entry.fatG))

            val mealName = formatMealName(entry)
            if (mealName.isNotEmpty()) {
                builder.setMealName(mealName)
            }
            entry.fiberG?.let { builder.setDietaryFiber(Mass.fromGrams(it)) }
            entry.sugarG?.let { builder.setSugar(Mass.fromGrams(it)) }
            entry.sodiumMg?.let { builder.setSodium(Mass.fromGrams(sodiumMgToGrams(it))) }
            return builder.build()
        }

        @RequiresApi(Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
        private suspend fun insertIntoHealthConnect(
            context: Context,
            manager: HealthConnectManager,
            entry: MealNutritionEntry,
        ): String? {
            val record = buildPlatformNutritionRecord(context.packageName, entry)
            return suspendCancellableCoroutine { cont ->
                manager.insertRecords(
                    listOf(record),
                    DIRECT_EXECUTOR,
                    object : OutcomeReceiver<InsertRecordsResponse, HealthConnectException> {
                        override fun onResult(result: InsertRecordsResponse) {
                            if (cont.isActive) {
                                val id = result.records.firstOrNull()?.metadata?.id?.takeIf { it.isNotBlank() }
                                cont.resume(id)
                            }
                        }

                        override fun onError(error: HealthConnectException) {
                            if (cont.isActive) {
                                cont.resumeWithException(error)
                            }
                        }
                    },
                )
            }
        }

        @RequiresApi(Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
        private suspend fun deleteFromHealthConnect(
            manager: HealthConnectManager,
            entry: MealNutritionEntry,
        ): Boolean {
            val filter = if (!entry.healthConnectRecordId.isNullOrBlank()) {
                RecordIdFilter.fromId(NutritionRecord::class.java, entry.healthConnectRecordId)
            } else {
                RecordIdFilter.fromClientRecordId(NutritionRecord::class.java, entry.entryId)
            }
            return suspendCancellableCoroutine { cont ->
                manager.deleteRecords(
                    listOf(filter),
                    DIRECT_EXECUTOR,
                    object : OutcomeReceiver<Void, HealthConnectException> {
                        override fun onResult(result: Void?) {
                            if (cont.isActive) cont.resume(true)
                        }

                        override fun onError(error: HealthConnectException) {
                            if (cont.isActive) cont.resumeWithException(error)
                        }
                    },
                )
            }
        }
    }
}

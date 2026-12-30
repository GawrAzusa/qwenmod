package me.rerere.rikkahub.health

import android.content.ContextWrapper
import android.content.pm.PackageManager
import android.health.connect.datatypes.MealType
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import javax.xml.parsers.DocumentBuilderFactory
import org.w3c.dom.Element

class NutritionLedgerAndHealthConnectTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    private val shanghaiZone = ZoneId.of("Asia/Shanghai")

    @Test
    fun manifestDeclaresNutritionWriteAndProtectedHealthPermissionUsage() {
        val manifest = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }
            .newDocumentBuilder().parse(File("src/main/AndroidManifest.xml")).documentElement
        fun Element.android(name: String) = getAttributeNS("http://schemas.android.com/apk/res/android", name)
        fun Element.elements(tag: String): List<Element> {
            val nodes = getElementsByTagName(tag)
            return List(nodes.length) { nodes.item(it) as Element }
        }

        assertTrue(manifest.elements("uses-permission").any {
            it.android("name") == "android.permission.health.WRITE_NUTRITION"
        })
        val activities = manifest.elements("activity").map { it.android("name") }
        assertTrue(manifest.elements("activity-alias").any { alias ->
            alias.android("exported") == "true" && alias.android("targetActivity") in activities &&
                alias.android("permission") == "android.permission.START_VIEW_PERMISSION_USAGE" &&
                alias.elements("intent-filter").any { filter ->
                    filter.elements("action").any { it.android("name") == "android.intent.action.VIEW_PERMISSION_USAGE" } &&
                        filter.elements("category").any { it.android("name") == "android.intent.category.HEALTH_PERMISSIONS" }
                }
        })
    }

    @Test
    fun ledgerPersistsAtomicallyAggregatesByDateAndExportsCsvAndMarkdown() = runTest {
        val ledgerDir = File(tempFolder.root, "nutrition_health")
        val ledger = NutritionLedger(ledgerDir)

        val breakfast = MealNutritionEntry(
            entryId = "meal_1",
            mealType = "breakfast",
            timestampEpochMillis = Instant.parse("2026-12-30T00:30:00Z").toEpochMilli(),
            timestampIso = "2026-12-30T08:30:00+08:00",
            localDate = "2026-12-30",
            dishes = listOf("燕麦粥", "水煮蛋, 2个"),
            caloriesKcal = 380.5,
            proteinG = 21.2,
            carbsG = 45.0,
            fatG = 11.3,
            fiberG = 6.4,
            sugarG = 4.1,
            sodiumMg = 320.0,
            notes = "少盐, \"无糖\" | 清淡",
        )
        val lunch = MealNutritionEntry(
            entryId = "meal_2",
            mealType = "lunch",
            timestampEpochMillis = Instant.parse("2026-12-30T04:15:00Z").toEpochMilli(),
            timestampIso = "2026-12-30T12:15:00+08:00",
            localDate = "2026-12-30",
            dishes = listOf("香煎鸡胸肉", "西兰花", "糙米饭"),
            caloriesKcal = 620.0,
            proteinG = 48.8,
            carbsG = 68.0,
            fatG = 14.7,
            sodiumMg = 580.0,
        )

        val (saved1, outcome1) = ledger.recordMeal(breakfast, NutritionHealthSyncers.UnsupportedSdkNutritionSyncer)
        assertFalse(saved1.healthConnectSynced)
        assertFalse(outcome1.synced)

        val syncedSyncer = object : NutritionHealthSyncer {
            override suspend fun syncMeal(entry: MealNutritionEntry): HealthConnectSyncOutcome =
                HealthConnectSyncOutcome.Synced("hc_rec_99")

            override suspend fun deleteMeal(entry: MealNutritionEntry): Boolean = true
        }
        val (saved2, outcome2) = ledger.recordMeal(lunch, syncedSyncer)
        assertTrue(saved2.healthConnectSynced)
        assertEquals("hc_rec_99", saved2.healthConnectRecordId)
        assertTrue(outcome2.synced)

        // Ensure no leftover temporary files remain after atomic writes
        val filesAfterWrite = ledgerDir.listFiles().orEmpty().map { it.name }
        assertEquals(listOf("ledger.json"), filesAfterWrite)

        // Re-open ledger from disk to confirm durable persistence
        val reopened = NutritionLedger(ledgerDir)
        val summary = reopened.querySummary(
            startDate = LocalDate.parse("2026-12-30"),
            endDate = LocalDate.parse("2026-12-30"),
            zoneId = shanghaiZone,
        )
        assertEquals(2, summary.totalMeals)
        assertEquals(1000.5, summary.totalCaloriesKcal, 0.001)
        assertEquals(70.0, summary.totalProteinG, 0.001)
        assertEquals(113.0, summary.totalCarbsG, 0.001)
        assertEquals(26.0, summary.totalFatG, 0.001)
        assertEquals(6.4, summary.totalFiberG, 0.001)
        assertEquals(4.1, summary.totalSugarG, 0.001)
        assertEquals(900.0, summary.totalSodiumMg, 0.001)
        assertEquals(1, summary.dailySummaries.size)

        val csvExport = reopened.export(NutritionExportFormat.CSV, zoneId = shanghaiZone)
        assertTrue(File(csvExport.exportPath).exists())
        assertEquals(csvExport.content, File(csvExport.exportPath).readText(Charsets.UTF_8))
        assertTrue(csvExport.content.contains("\"燕麦粥, 水煮蛋, 2个\""))
        assertTrue(csvExport.content.contains("\"少盐, \"\"无糖\"\" | 清淡\""))

        val mdExport = reopened.export(NutritionExportFormat.MARKDOWN, zoneId = shanghaiZone)
        assertTrue(File(mdExport.exportPath).exists())
        assertTrue(mdExport.content.contains("# Nutrition Health Export"))
        assertTrue(mdExport.content.contains("\\| 清淡"))
        assertTrue(mdExport.content.contains("| synced |"))

        var hcDeleteCalledWith: String? = null
        val deleteOutcome = reopened.deleteEntry(
            "meal_2",
            object : NutritionHealthSyncer {
                override suspend fun syncMeal(entry: MealNutritionEntry): HealthConnectSyncOutcome =
                    HealthConnectSyncOutcome.Fallback("unused")

                override suspend fun deleteMeal(entry: MealNutritionEntry): Boolean {
                    hcDeleteCalledWith = entry.healthConnectRecordId
                    return true
                }
            },
        )
        assertNotNull(deleteOutcome)
        assertTrue(deleteOutcome!!.healthConnectDeleted)
        assertEquals("hc_rec_99", hcDeleteCalledWith)
        assertNull(reopened.deleteEntry("meal_2"))
        assertEquals(1, reopened.listAll().size)
    }

    @Test(expected = IOException::class)
    fun corruptedEmptyLedgerFileFailsExplicitlyWithoutSilentReset() = runTest {
        val ledgerDir = File(tempFolder.root, "corrupted_ledger")
        ledgerDir.mkdirs()
        File(ledgerDir, "ledger.json").writeText("   ", Charsets.UTF_8)
        NutritionLedger(ledgerDir).listAll()
    }

    @Test
    fun healthConnectSyncHandlesFallbackAndSuccessPathsCleanly() = runTest {
        val sample = MealNutritionEntry(
            entryId = "meal_hc_1",
            mealType = "dinner",
            timestampEpochMillis = 1_767_090_000_000L,
            timestampIso = "2026-12-30T18:20:00+08:00",
            localDate = "2026-12-30",
            dishes = listOf("三文鱼沙拉"),
            caloriesKcal = 520.0,
            proteinG = 36.0,
            carbsG = 18.0,
            fatG = 32.0,
            sodiumMg = 640.0,
        )

        // Unit conversions & interval invariants for Android 14+ platform NutritionRecord
        assertEquals(520_000.0, HealthConnectNutritionSync.kcalToPlatformCalories(520.0), 0.001)
        assertEquals(0.64, HealthConnectNutritionSync.sodiumMgToGrams(640.0), 0.0001)
        assertEquals(MealType.MEAL_TYPE_BREAKFAST, HealthConnectNutritionSync.toPlatformMealType("breakfast"))
        assertEquals(MealType.MEAL_TYPE_LUNCH, HealthConnectNutritionSync.toPlatformMealType("lunch"))
        assertEquals(MealType.MEAL_TYPE_DINNER, HealthConnectNutritionSync.toPlatformMealType("dinner"))
        assertEquals(MealType.MEAL_TYPE_SNACK, HealthConnectNutritionSync.toPlatformMealType("snack"))
        val (start, end) = HealthConnectNutritionSync.computeMealInterval(sample.timestampEpochMillis)
        assertTrue(start.isBefore(end))

        // 1) SDK < 34 falls back immediately without touching permission or service
        var insertCalls = 0
        val below34 = HealthConnectNutritionSync(
            sdkIntProvider = { 33 },
            hasWritePermission = { error("should not check") },
            isServiceAvailable = { error("should not check") },
            insertPlatformRecord = { insertCalls++; "id" },
            deletePlatformRecord = { true },
        )
        assertEquals(HealthConnectSyncOutcome.Fallback("sdk_below_34"), below34.syncMeal(sample))
        assertEquals(0, insertCalls)

        // 2) Permission not granted falls back with zero prompts and zero insert calls
        val ungranted = HealthConnectNutritionSync(
            sdkIntProvider = { 34 },
            hasWritePermission = { false },
            isServiceAvailable = { true },
            insertPlatformRecord = { insertCalls++; "id" },
            deletePlatformRecord = { true },
        )
        assertEquals(HealthConnectSyncOutcome.Fallback("permission_not_granted"), ungranted.syncMeal(sample))
        assertEquals(0, insertCalls)

        // 3) Health Connect service absent on device falls back cleanly
        val noService = HealthConnectNutritionSync(
            sdkIntProvider = { 34 },
            hasWritePermission = { true },
            isServiceAvailable = { false },
            insertPlatformRecord = { insertCalls++; "id" },
            deletePlatformRecord = { true },
        )
        assertEquals(HealthConnectSyncOutcome.Fallback("service_unavailable"), noService.syncMeal(sample))
        assertEquals(0, insertCalls)

        // 4) Android 14+ with permission granted and service available inserts record and returns synced=true
        val grantedAndReady = HealthConnectNutritionSync(
            sdkIntProvider = { 35 },
            hasWritePermission = { true },
            isServiceAvailable = { true },
            insertPlatformRecord = {
                insertCalls++
                "hc_platform_id_1"
            },
            deletePlatformRecord = { true },
        )
        assertEquals(HealthConnectSyncOutcome.Synced("hc_platform_id_1"), grantedAndReady.syncMeal(sample))
        assertEquals(1, insertCalls)
        assertTrue(grantedAndReady.deleteMeal(sample.copy(healthConnectSynced = true)))

        // 5) Binder error or timeout falls back smoothly without crashing
        val failingService = HealthConnectNutritionSync(
            sdkIntProvider = { 34 },
            hasWritePermission = { true },
            isServiceAvailable = { true },
            insertPlatformRecord = { throw IllegalStateException("HealthConnect binder unavailable") },
            deletePlatformRecord = { false },
        )
        assertEquals(HealthConnectSyncOutcome.Fallback("sync_failed"), failingService.syncMeal(sample))

        val timedOutService = HealthConnectNutritionSync(
            sdkIntProvider = { 34 },
            hasWritePermission = { true },
            isServiceAvailable = { true },
            insertPlatformRecord = { awaitCancellation() },
            deletePlatformRecord = { false },
            timeoutMs = 100L,
        )
        assertEquals(HealthConnectSyncOutcome.Fallback("sync_timeout"), timedOutService.syncMeal(sample))

        // 6) Context-based factory on JVM unit test environment (SDK_INT == 0 < 34) degrades cleanly
        val fakeContext = object : ContextWrapper(null) {
            override fun checkSelfPermission(permission: String): Int = PackageManager.PERMISSION_DENIED
        }
        val defaultSyncer = NutritionHealthSyncers.create(fakeContext)
        assertEquals(HealthConnectSyncOutcome.Fallback("sdk_below_34"), defaultSyncer.syncMeal(sample))
    }
}

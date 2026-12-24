package com.vishnya.listochek.data

import android.database.sqlite.SQLiteDatabase
import android.util.Log
import androidx.room.withTransaction
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.vishnya.listochek.data.catalog.CatalogSettings
import com.vishnya.listochek.data.input.PurchaseAddition
import com.vishnya.listochek.data.local.ShoppingListDatabase
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.util.UUID
import kotlin.system.measureNanoTime

@RunWith(AndroidJUnit4::class)
class PurchaseHistoryTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val schemaDirectory = "com.vishnya.listochek.data.local.ShoppingListDatabase"

    @Test fun oneSnapshotPerTransitionAndCurrentCycleOnly() = inDatabase { db, _ ->
        var now = 100L
        val repo = ShoppingListRepository(db, clock = { now++ })
        val milk = (repo.addItem("Молоко") as ItemWriteResult.Saved).item
        repo.editItem(milk.id, "Молоко", "2", "л", "Для чая")
        assertEquals(1, List(6) { async { repo.setPurchased(milk.id, true) } }.awaitAll().count { it })
        val first = repo.history.dates("", emptyList(), 40, 0).first().single()
        assertEquals(listOf("2", "л", "Для чая"), listOf(first.quantity, first.unit, first.note))
        repo.editItem(milk.id, "Молоко", "3", "л", "Для кофе")
        val edited = requireNotNull(repo.history.find(first.id))
        assertEquals(first.purchasedAt, edited.purchasedAt)
        assertTrue(edited.updatedAt > edited.createdAt)
        assertEquals("3", edited.quantity)
        assertEquals("Для кофе", edited.note)

        val repeat = repo.addItem("Молоко") as ItemWriteResult.Repeated
        assertEquals(milk.id, repeat.item.id)
        assertNull(db.shoppingItemDao().findById(milk.id)?.currentPurchaseHistoryId)
        repo.editItem(milk.id, "Молоко", "1", "л", "")
        assertEquals(edited, repo.history.find(first.id))
        assertTrue(repo.setPurchased(milk.id, true))
        val next = repo.history.dates("", emptyList(), 40, 0).first().first()
        assertNotEquals(first.id, next.id)
        assertEquals(first.shoppingItemId, next.shoppingItemId)
        assertTrue(repo.setPurchased(milk.id, false))
        assertEquals(listOf(edited), repo.history.dates("", emptyList(), 40, 0).first())
    }

    @Test fun repeatingWithVariantsRollsBackAndUndoRestoresCurrentLink() = inDatabase { db, _ ->
        val repo = ShoppingListRepository(db)
        val milk = (repo.addItem("Молоко") as ItemWriteResult.Saved).item
        repo.editItem(milk.id, milk.displayName, "2", "л", "")
        repo.setPurchased(milk.id, true)
        val first = requireNotNull(db.shoppingItemDao().findById(milk.id)?.currentPurchaseHistoryId)
        repo.addPurchases(listOf(PurchaseAddition("Молоко", milk.productId, "1", "л")))
        repo.setPurchased(milk.id, true)
        val before = requireNotNull(db.shoppingItemDao().findById(milk.id))
        val second = requireNotNull(before.currentPurchaseHistoryId)
        val conflict = repo.repeatPurchases(listOf(first, second)) as HistoryRepeatResult.Variants
        assertEquals(setOf(first, second), conflict.purchases.map { it.id }.toSet())
        assertEquals(before, db.shoppingItemDao().findById(milk.id))

        val repeat = repo.repeatPurchases(listOf(first)) as HistoryRepeatResult.Saved
        assertEquals(milk.id, repeat.group.items.single().id)
        assertEquals("2", repeat.group.items.single().quantity)
        assertNull(db.shoppingItemDao().findById(milk.id)?.currentPurchaseHistoryId)
        assertEquals(2, repo.history.observeCount().first())
        assertEquals(PurchaseUndoResult(0, 0), repo.undoPurchases(repeat.group))
        assertEquals(before, db.shoppingItemDao().findById(milk.id))
        assertTrue(repo.setPurchased(milk.id, false))
        assertNotNull(repo.history.find(first))
        assertNull(repo.history.find(second))
    }

    @Test fun deletionAndListUndoKeepSnapshotsAndClearStaleLinks() = inDatabase { db, _ ->
        val repo = ShoppingListRepository(db)
        val custom = (repo.addItem("Семейская закуска") as ItemWriteResult.Saved).item
        val milk = (repo.addItem("Молоко") as ItemWriteResult.Saved).item
        repo.setPurchased(custom.id, true)
        repo.setPurchased(milk.id, true)
        val old = requireNotNull(db.shoppingItemDao().findById(custom.id)?.currentPurchaseHistoryId)
        val later = requireNotNull(db.shoppingItemDao().findById(milk.id)?.currentPurchaseHistoryId)
        val removed = repo.clearPurchased()
        assertEquals(2, repo.history.observeCount().first())
        repo.deletePurchase(old)
        assertEquals(2, repo.restoreItems(removed).restoredCount)
        assertNull(db.shoppingItemDao().findById(custom.id)?.currentPurchaseHistoryId)
        assertEquals(later, db.shoppingItemDao().findById(milk.id)?.currentPurchaseHistoryId)
        val last = requireNotNull(repo.history.find(later))
        assertEquals(1, repo.deletePurchasePeriod(last.purchasedAt, last.purchasedAt + 1))
        assertNull(db.shoppingItemDao().findById(milk.id)?.currentPurchaseHistoryId)
        assertTrue(repo.observeItems().first().all { it.isPurchased })
        repo.editItem(milk.id, milk.displayName, "3", "л", "")
        assertEquals(0, repo.history.observeCount().first())
    }

    @Test fun deletionCountsBothCalendarBoundariesAndAnEmptyPeriod() = inDatabase { db, _ ->
        val utc = java.util.TimeZone.getTimeZone("UTC")
        val day = java.util.GregorianCalendar(utc).apply {
            clear()
            set(2024, java.util.Calendar.MARCH, 10)
        }.timeInMillis
        val zone = java.util.TimeZone.getTimeZone("America/New_York")
        val start = com.vishnya.listochek.ui.pickerDayStart(day, zone = zone)
        val end = com.vishnya.listochek.ui.pickerDayStart(day, nextDay = true, zone = zone)
        var now = start - 1
        val repo = ShoppingListRepository(db, clock = { now })
        assertNull(repo.history.observeEarliestPurchase().first())
        val dates = listOf(start - 1, start, end - 1, end)
        dates.forEachIndexed { index, time ->
            val item = (repo.addItem("Проверка периода $index") as ItemWriteResult.Saved).item
            now = time
            repo.setPurchased(item.id, true)
        }
        assertEquals(start - 1, repo.history.observeEarliestPurchase().first())
        assertEquals(0, repo.history.count(start + 1, end - 1))
        assertEquals(2, repo.history.count(start, end))
        assertEquals(2, repo.deletePurchasePeriod(start, end))
        val remaining = repo.history.dates("", emptyList(), 40, 0).first()
        assertEquals(listOf(end, start - 1), remaining.map { it.purchasedAt })
        assertEquals(4, repo.observeItems().first().count { it.isPurchased })
        repo.deletePurchasePeriod(Long.MIN_VALUE, start)
        assertEquals(end, repo.history.observeEarliestPurchase().first())
    }

    @Test fun deletedCatalogProductCanBeRepeatedFromIndependentSnapshot() = inDatabase { db, _ ->
        val repo = ShoppingListRepository(db)
        val original = (repo.addItem("Семейская закуска") as ItemWriteResult.Saved).item
        repo.setPurchased(original.id, true)
        val purchase = repo.history.dates("", emptyList(), 40, 0).first().single()
        assertTrue(repo.deleteCatalogProduct(requireNotNull(original.productId)))
        val saved = (repo.repeatPurchases(listOf(purchase.id)) as HistoryRepeatResult.Saved).group.items.single()
        assertEquals(original.displayName, saved.displayName)
        assertNotEquals(original.productId, saved.productId)
        assertFalse(saved.isPurchased)
        assertEquals(purchase, repo.history.find(purchase.id))
    }

    @Test fun migratesSchemaFiveWithNoInventedHistory() {
        val name = "history-migration-${UUID.randomUUID()}.db"
        val file = context.getDatabasePath(name)
        file.parentFile?.mkdirs()
        try {
            SQLiteDatabase.openOrCreateDatabase(file, null).use { old ->
                val schema = instrumentation.context.assets.open("$schemaDirectory/5.json").bufferedReader()
                    .use { JSONObject(it.readText()).getJSONObject("database") }
                val entities = schema.getJSONArray("entities")
                for (i in 0 until entities.length()) {
                    val entity = entities.getJSONObject(i)
                    val table = entity.getString("tableName")
                    old.execSQL(entity.getString("createSql").replace("\${TABLE_NAME}", table))
                    val indices = entity.optJSONArray("indices") ?: continue
                    for (j in 0 until indices.length()) {
                        old.execSQL(indices.getJSONObject(j).getString("createSql").replace("\${TABLE_NAME}", table))
                    }
                }
                val setup = schema.getJSONArray("setupQueries")
                for (i in 0 until setup.length()) old.execSQL(setup.getString(i))
                old.execSQL("INSERT INTO user_products VALUES ('user:old', 'Семейское молоко')")
                old.execSQL("INSERT INTO user_categories VALUES ('home', 'Своё', 'своё')")
                old.execSQL("INSERT INTO user_aliases VALUES ('домашнее', 'user:old', 'Домашнее')")
                old.execSQL("INSERT INTO product_preferences VALUES ('user:old', NULL, 'home', 4, 9)")
                old.execSQL("INSERT INTO product_sets VALUES ('set', 'Дом', 'дом', 1, 2)")
                old.execSQL("INSERT INTO product_set_items VALUES ('ingredient', 'set', 'user:old', 'Семейское молоко', '2', 'л', NULL, 0)")
                old.execSQL("INSERT INTO shopping_items VALUES ('bought','Семейское молоко','семейское молоко','2','л',NULL,1,2,1,2,'user:old','home','set','Дом','ingredient')")
                old.version = 5
            }
            val db = ShoppingListDatabase.open(context, name)
            try {
                runBlocking {
                val repo = ShoppingListRepository(db)
                val row = repo.observeItems().first().single()
                assertEquals("bought", row.id)
                assertEquals("ingredient", row.sourceIngredientId)
                assertEquals(2L, row.sortKey)
                assertEquals(1, repo.observeProductSets().first().size)
                val catalog = repo.observeCatalog().first()
                assertEquals("user:old", catalog.resolve("Домашнее"))
                assertEquals(4L, catalog.preference("user:old").additions)
                assertEquals(0, repo.history.observeCount().first())
                repo.editItem(row.id, row.displayName, "3", "л", "")
                assertEquals(0, repo.history.observeCount().first())
                assertTrue(repo.setPurchased(row.id, false))
                assertTrue(repo.setPurchased(row.id, true))
                assertEquals(1, repo.history.observeCount().first())
                }
            } finally {
                db.close()
            }
        } finally {
            context.deleteDatabase(name)
        }
    }

    @Test fun israeliAliasPointsToFreshCilantroAndUserAliasWins() = inDatabase { db, _ ->
        val repo = ShoppingListRepository(db)
        assertEquals("b0023", repo.observeCatalog().first().resolve("Кусбара"))
        val nonIsraeli = ShoppingListRepository(db, CatalogSettings(regions = emptySet()))
        assertNull(nonIsraeli.observeCatalog().first().resolve("Кусбара"))
        val product = (repo.addItem("Семейская закуска") as ItemWriteResult.Saved).item
        db.userCatalogDao().insert(com.vishnya.listochek.data.local.UserAlias(
            "кусбара", requireNotNull(product.productId), "Кусбара",
        ))
        assertEquals(product.productId, repo.observeCatalog().first().resolve("Кусбара"))
    }

    @Test fun aFailedSnapshotInsertLeavesTheItemActive() = inDatabase { db, _ ->
        val repo = ShoppingListRepository(db)
        val row = (repo.addItem("Молоко") as ItemWriteResult.Saved).item
        db.openHelper.writableDatabase.execSQL("""
            CREATE TRIGGER reject_purchase BEFORE INSERT ON purchase_history
            BEGIN SELECT RAISE(ABORT, 'test failure'); END
        """.trimIndent())
        try {
            repo.setPurchased(row.id, true)
            fail("The trigger must reject the purchase")
        } catch (expected: android.database.sqlite.SQLiteException) {
            assertTrue(expected.message.orEmpty().contains("test failure"))
        }
        assertFalse(repo.observeItems().first().single().isPurchased)
        assertNull(db.shoppingItemDao().findById(row.id)?.currentPurchaseHistoryId)
        assertEquals(0, repo.history.observeCount().first())
    }

    @Test fun historyQueriesOnTenThousandRows() = benchmark(10_000)
    @Test fun historyQueriesOnOneHundredThousandRows() = benchmark(100_000)

    private fun benchmark(size: Int) = inDatabase { db, name ->
        val repo = ShoppingListRepository(db)
        val sql = db.openHelper.writableDatabase
        suspend fun measure(label: String, operation: suspend () -> Unit) {
            val times = List(12) { measureNanoTime { operation() } / 1_000_000.0 }.sorted()
            Log.i("HistoryBenchmark", "$size $label ms median=${(times[5] + times[6]) / 2} p95=${times.last()} max=${times.last()}")
        }
        suspend fun firstList() {
            assertTrue(ShoppingListRepository(db).observeItems().first().isEmpty())
        }
        measure("firstList-emptyHistory", ::firstList)
        db.withTransaction {
            sql.execSQL("""
                WITH RECURSIVE seq(n) AS (VALUES(1) UNION ALL SELECT n+1 FROM seq WHERE n < $size)
                INSERT INTO purchase_history(
                    id, shoppingItemId, productId, displayName, nameKey, groupKey, quantity,
                    categoryId, purchasedAt, createdAt, updatedAt
                )
                SELECT printf('sample-%08d', n), 'item-' || n, 'fixture-' || (n%500),
                       'Товар ' || (n%500), 'товар ' || (n%500), 'product:fixture-' || (n%500),
                       '2', 'other', n, n, n FROM seq
            """.trimIndent())
        }
        for (query in listOf(
            "SELECT * FROM purchase_history ORDER BY purchasedAt DESC, id DESC LIMIT 41",
            "SELECT * FROM purchase_history WHERE groupKey = 'product:fixture-0' ORDER BY purchasedAt DESC, id DESC LIMIT 41",
            "SELECT groupKey, COUNT(*) FROM purchase_history GROUP BY groupKey",
        )) sql.query("EXPLAIN QUERY PLAN $query").use {
            while (it.moveToNext()) Log.i("HistoryBenchmark", "$size plan ${it.getString(3)}")
        }
        measure("firstList-loadedHistory", ::firstList)
        val history = repo.history
        measure("dates") { assertEquals(41, history.dates("", emptyList(), 41, 0).first().size) }
        measure("nextPage") { assertEquals(41, history.dates("", emptyList(), 41, 40).first().size) }
        for (sort in 0..2) measure("groups-$sort") {
            val rows = history.groups("", emptyList(), sort, 41, 0).first()
            assertEquals(41, rows.size)
            assertEquals((size / 500).toLong(), rows.first().purchaseCount)
            if (sort == 2) assertEquals("товар 0", rows.first().latest.nameKey)
        }
        measure("search") { assertEquals(1, history.groups("товар 499", emptyList(), 0, 41, 0).first().size) }
        measure("expand") { assertEquals(minOf(41, size / 500), history.purchases("product:fixture-0", 41, 0).first().size) }
        measure("groupedRepeatAndUndo") {
            val selection = listOf("sample-00000001", "sample-00000002")
            val added = repo.repeatPurchases(selection) as HistoryRepeatResult.Saved
            assertEquals(2, added.group.items.size)
            assertEquals(PurchaseUndoResult(0, 0), repo.undoPurchases(added.group))
        }
        val path = context.getDatabasePath(name)
        val bytes = path.length() + java.io.File(path.path + "-wal").length()
        val delete = measureNanoTime { assertEquals(1, repo.deletePurchase("sample-00000001")) } / 1_000_000.0
        val clear = measureNanoTime { assertEquals(size / 2 - 1, repo.deletePurchasePeriod(1, size / 2L + 1)) } / 1_000_000.0
        Log.i("HistoryBenchmark", "$size bytes-with-wal=$bytes delete-ms=$delete clear-ms=$clear")
    }

    private fun inDatabase(test: suspend kotlinx.coroutines.CoroutineScope.(ShoppingListDatabase, String) -> Unit) {
        val name = "history-test-${UUID.randomUUID()}.db"
        val db = ShoppingListDatabase.open(context, name)
        try {
            runBlocking { test(db, name) }
        } finally {
            db.close()
            context.deleteDatabase(name)
        }
    }
}

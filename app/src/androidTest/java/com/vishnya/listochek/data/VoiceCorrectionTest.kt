package com.vishnya.listochek.data

import android.database.sqlite.SQLiteDatabase
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.vishnya.listochek.data.input.NewVoiceCorrection
import com.vishnya.listochek.data.input.PurchaseAddition
import com.vishnya.listochek.data.input.PurchaseMatcher
import com.vishnya.listochek.data.local.ShoppingListDatabase
import java.util.UUID
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class VoiceCorrectionTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext

    @Test fun versionThreeMigrationKeepsDataAndEnablesCorrections() {
        val name = "migration-${UUID.randomUUID()}.db"
        try {
            val file = context.getDatabasePath(name)
            file.parentFile?.mkdirs()
            val schema = instrumentation.context.assets
                .open("com.vishnya.listochek.data.local.ShoppingListDatabase/3.json")
                .bufferedReader().use { JSONObject(it.readText()).getJSONObject("database") }
            SQLiteDatabase.openOrCreateDatabase(file, null).use { old ->
                val entities = schema.getJSONArray("entities")
                for (index in 0 until entities.length()) {
                    val table = entities.getJSONObject(index)
                    val nameKey = table.getString("tableName")
                    old.execSQL(table.getString("createSql").replace("\${TABLE_NAME}", nameKey))
                    val indices = table.optJSONArray("indices") ?: continue
                    for (i in 0 until indices.length()) {
                        old.execSQL(indices.getJSONObject(i).getString("createSql").replace("\${TABLE_NAME}", nameKey))
                    }
                }
                val setup = schema.getJSONArray("setupQueries")
                for (index in 0 until setup.length()) old.execSQL(setup.getString(index))
                old.execSQL("INSERT INTO user_products VALUES ('user:old', 'Семейное молоко')")
                old.execSQL("INSERT INTO user_aliases VALUES ('домашнее', 'user:old', 'Домашнее')")
                old.execSQL("INSERT INTO product_preferences VALUES ('user:old', 'Семейное молоко', NULL, 4, 9)")
                old.execSQL("""
                    INSERT INTO shopping_items
                      (id, displayName, nameKey, quantity, unit, note, isPurchased, sortKey, productId)
                    VALUES ('old-uuid', 'Семейное молоко', 'семейное молоко', '2', 'л', 'для гостей', 1, -5, 'user:old')
                """.trimIndent())
                old.version = 3
            }
            withDatabase(name) { database ->
                runBlocking {
                    val repository = ShoppingListRepository(database)
                    val row = repository.observeItems().first().single()
                    assertEquals("old-uuid", row.id)
                    assertEquals("2 л", row.amount())
                    assertEquals("для гостей", row.note)
                    assertTrue(row.isPurchased)
                    assertEquals(-5L, row.sortKey)
                    val catalog = repository.observeCatalog().first()
                    assertEquals("user:old", catalog.resolve("Домашнее"))
                    assertEquals(4L, catalog.preference("user:old").additions)
                    assertTrue(repository.observeVoiceCorrections().first().isEmpty())
                    save(repository, "семайное молоко", row.displayName, requireNotNull(row.productId))
                }
            }
        } finally {
            context.deleteDatabase(name)
        }
    }

    @Test fun survivesReopenAndRenameAndIsRemovedWithUserProduct() = runBlocking {
        val name = "correction-${UUID.randomUUID()}.db"
        try {
            val id = withDatabase(name) { database ->
                val repository = ShoppingListRepository(database)
                val product = (repository.addItem("Семейский напиток") as ItemWriteResult.Saved).item
                save(repository, "Симейский напиток", product.displayName, requireNotNull(product.productId))
                assertTrue(repository.editItem(product.id, "Семейский лимонад", "", "", "") is ItemWriteResult.Saved)
                product.productId
            }
            withDatabase(name) { database ->
                val repository = ShoppingListRepository(database)
                val corrections = repository.observeVoiceCorrections().first()
                val catalog = repository.observeCatalog().first()
                assertEquals(id, corrections.single().productId)
                assertEquals("Семейский лимонад",
                    PurchaseMatcher(catalog, "ru", "ru-RU", corrections).analyze("Симейский напиток").single().name)
                repository.deleteVoiceCorrection(corrections.single())
                assertTrue(repository.observeVoiceCorrections().first().isEmpty())
                save(repository, "Симейский напиток", "Семейский лимонад", requireNotNull(id))
                assertTrue(repository.deleteCatalogProduct(id))
                assertTrue(repository.observeVoiceCorrections().first().isEmpty())
            }
        } finally {
            context.deleteDatabase(name)
        }
    }

    @Test fun learningRollsBackAndUndoKeepsNewerRevision() = withRepository { repository ->
        val catalog = repository.observeCatalog().first()
        val hummus = requireNotNull(catalog.resolve("Хумус"))
        val tahini = requireNotNull(catalog.resolve("Тхина"))
        val illegal = repository.addPurchases(listOf(
            PurchaseAddition("Хумус", hummus, voiceCorrection = NewVoiceCorrection("ru-RU", "Хобус", hummus)),
            PurchaseAddition("Тхина", tahini, voiceCorrection = NewVoiceCorrection("ru-RU", "Молоко", tahini)),
        ))
        assertTrue(illegal is PurchaseGroupResult.CorrectionConflict)
        assertTrue(repository.observeItems().first().isEmpty())
        assertTrue(repository.observeVoiceCorrections().first().isEmpty())

        val first = save(repository, "Хобус", "Хумус", hummus)
        assertTrue(first.showUndo)
        val reassignment = repository.addPurchases(listOf(PurchaseAddition("Тхина", tahini,
            voiceCorrection = NewVoiceCorrection("ru-RU", "Хобус", tahini))))
        assertTrue(reassignment is PurchaseGroupResult.CorrectionConflict)
        val second = save(repository, "Хобус", "Хумус", hummus)
        assertEquals(1, repository.undoPurchases(first).catalogConflicts)
        assertEquals(hummus, repository.observeVoiceCorrections().first().single().productId)
        repository.undoPurchases(second)
        assertEquals(hummus, repository.observeVoiceCorrections().first().single().productId)
        val third = save(repository, "Хубус", "Хумус", hummus)
        repository.undoPurchases(third)
        assertEquals(listOf("хобус"), repository.observeVoiceCorrections().first().map { it.spellingKey })
    }

    @Test fun packagingNotesAreMergedOnceAndConflictsWaitForApproval() = withRepository { repository ->
        val row = (repository.addItem("Масло") as ItemWriteResult.Saved).item
        repository.editItem(row.id, row.displayName, "2", "пач.", "Для гостей")
        val addition = PurchaseAddition("Масло", row.productId, "2", "пач.", note = "По 200 г")
        repeat(2) {
            assertTrue(repository.addPurchases(listOf(addition)) is PurchaseGroupResult.Saved)
        }
        val previous = repository.observeItems().first().single()
        assertEquals("Для гостей · По 200 г", previous.note)
        val changed = addition.copy(note = "По 300 г")
        val conflict = repository.addPurchases(listOf(changed)) as PurchaseGroupResult.NoteConflict
        assertEquals(previous, repository.observeItems().first().single())
        val accepted = repository.addPurchases(listOf(changed.copy(reviewedNote = conflict.note))) as PurchaseGroupResult.Saved
        assertEquals("Для гостей · По 200 г · По 300 г", accepted.items.single().note)
        assertEquals(PurchaseUndoResult(0, 0), repository.undoPurchases(accepted))
        assertEquals(previous, repository.observeItems().first().single())
    }

    @Test fun freshlyAddedProductAndAliasAreAvailableToVoice() = withRepository { repository ->
        val item = (repository.addItem("Квазиромашка") as ItemWriteResult.Saved).item
        val productId = requireNotNull(item.productId)
        val fresh = PurchaseMatcher(repository.observeCatalog().first(), "ru", "ru-RU")
        assertEquals(productId, fresh.analyze("Квазиромашка").single().productId)
        assertTrue(repository.editItem(item.id, item.displayName, "", "", "",
            com.vishnya.listochek.data.catalog.CatalogEdits(addedAliases = listOf("Квазицветок"))) is ItemWriteResult.Saved)
        val updated = PurchaseMatcher(repository.observeCatalog().first(), "ru", "ru-RU")
        val row = updated.analyze("Квазицветок").single()
        assertEquals(productId, row.productId)
        assertTrue(row.valid)
    }

    private suspend fun save(repository: ShoppingListRepository, spelling: String, label: String, id: String) =
        repository.addPurchases(listOf(PurchaseAddition(label, id,
            voiceCorrection = NewVoiceCorrection("ru-RU", spelling, id)))) as PurchaseGroupResult.Saved

    private inline fun <T> withDatabase(name: String, block: (ShoppingListDatabase) -> T): T {
        val database = ShoppingListDatabase.open(context, name)
        return try {
            block(database)
        } finally {
            database.close()
        }
    }

    private fun withRepository(block: suspend (ShoppingListRepository) -> Unit) = runBlocking {
        val name = "voice-test-${UUID.randomUUID()}.db"
        try {
            withDatabase(name) { block(ShoppingListRepository(it)) }
        } finally {
            context.deleteDatabase(name)
        }
    }
}

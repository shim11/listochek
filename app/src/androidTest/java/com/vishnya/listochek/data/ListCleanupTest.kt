package com.vishnya.listochek.data

import android.database.sqlite.SQLiteException
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.vishnya.listochek.data.catalog.CatalogEdits
import com.vishnya.listochek.data.catalog.CategoryChoice
import com.vishnya.listochek.data.local.ShoppingListDatabase
import java.util.UUID
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ListCleanupTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext

    @Test
    fun deletingCustomProductRemovesOnlyItsLinksAndKnowledgeAndSurvivesReopen() = withDatabase { name ->
        val (productId, untouchedId) = withRepository(name) { database, repository ->
            val item = repository.addWithKnowledge()
            val productId = requireNotNull(item.productId)
            val other = repository.addSaved("Молоко")
            val dao = database.shoppingItemDao()
            val originalRow = requireNotNull(dao.findById(item.id))
            // Старый список может содержать несколько строк одного товара и совпадающие подписи.
            dao.insert(originalRow.copy(id = "linked-purchased", isPurchased = true, sortKey = 3))
            val otherRow = requireNotNull(dao.findById(other.id))
            val untouched = otherRow.copy(displayName = item.displayName, nameKey = originalRow.nameKey)
            dao.update(untouched)

            assertEquals(CatalogDeletion(productId, "Мазло", true, true), repository.catalogDeletion(productId))
            assertTrue(repository.deleteCatalogProduct(productId))
            assertEquals(listOf(untouched), dao.itemsToClear(purchasedOnly = false))
            val catalogDao = database.userCatalogDao()
            assertNull(catalogDao.findProduct(productId))
            assertTrue(catalogDao.aliases().none { it.productId == productId })
            assertTrue(catalogDao.preferences().none { it.productId == productId })
            dao.update(otherRow)
            productId to other.id
        }
        withRepository(name) { _, repository ->
            val catalog = repository.observeCatalog().first()
            assertEquals(untouchedId, repository.observeItems().first().single().id)
            assertEquals("Семейные продукты", catalog.categoryWithName("Семейные продукты")?.label)
            for (term in listOf("Мазло", "Лурпак", "Утренний помазон")) {
                assertNull(catalog.resolve(term))
                assertTrue(catalog.suggest(term, emptyList(), 0).none { it.productId == productId || it.label == "Мазло" })
            }
            val recreated = repository.addSaved("Мазло")
            val recreatedId = requireNotNull(recreated.productId)
            assertNotEquals(productId, recreatedId)
            assertNotEquals(catalog.categoryWithName("Семейные продукты")?.id, recreated.categoryId)
            val updated = repository.observeCatalog().first()
            assertTrue(updated.aliases(recreatedId).isEmpty())
            assertEquals(1L, updated.preference(recreatedId).additions)
        }
    }

    @Test
    fun purchasedOnlyWarningAndBuiltInProtection() = withDatabase { name ->
        withRepository(name) { _, repository ->
            val custom = repository.addWithKnowledge()
            val builtin = repository.addSaved("Молоко")
            val builtinId = requireNotNull(builtin.productId)
            val customId = requireNotNull(custom.productId)
            assertTrue(repository.setPurchased(custom.id, true))
            assertEquals(CatalogDeletion(customId, "Мазло", false, true), repository.catalogDeletion(customId))
            assertNull(repository.catalogDeletion(builtinId))
            assertFalse(repository.deleteCatalogProduct(builtinId))
            assertTrue(repository.deleteCatalogProduct(customId))
            assertEquals(listOf(builtin), repository.observeItems().first())
        }
    }

    @Test
    fun catalogDeletionRollsBackIfOneStatementFails() = withDatabase { name ->
        withRepository(name) { database, repository ->
            val item = repository.addWithKnowledge()
            val id = requireNotNull(item.productId)
            val before = repository.observeCatalog().first()
            database.openHelper.writableDatabase.execSQL(
                "CREATE TRIGGER reject_preference_delete BEFORE DELETE ON product_preferences " +
                    "BEGIN SELECT RAISE(ABORT, 'test rollback'); END",
            )
            val result = runCatching { repository.deleteCatalogProduct(id) }
            assertTrue(result.exceptionOrNull() is SQLiteException)
            assertEquals(listOf(item), repository.observeItems().first())
            val after = repository.observeCatalog().first()
            assertEquals(id, after.resolve("Лурпак"))
            assertEquals(before.aliases(id), after.aliases(id))
            assertEquals(before.preference(id), after.preference(id))
        }
    }

    @Test
    fun clearPurchasedAndUndoPreserveDetailsOrderAndKnowledge() = withDatabase { name ->
        val expected = withRepository(name) { _, repository ->
            val first = repository.addSaved("Молоко")
            val custom = repository.addWithKnowledge()
            val last = repository.addSaved("Хлеб")
            assertTrue(repository.moveItem(last.id, first.id))
            assertTrue(repository.setPurchased(custom.id, true))
            val before = repository.observeItems().first()
            val active = before.filterNot { it.isPurchased }
            val id = requireNotNull(custom.productId)
            val knowledge = repository.observeCatalog().first()

            val deleted = repository.clearPurchased()
            assertEquals(before.filter { it.isPurchased }, deleted.map { it.item })
            assertEquals(active, repository.observeItems().first())
            assertTrue(repository.clearPurchased().isEmpty())
            assertEquals(RestoreItemsResult(1, null), repository.restoreItems(deleted))
            assertEquals(before, repository.observeItems().first())
            val after = repository.observeCatalog().first()
            assertEquals(knowledge.preference(id), after.preference(id))
            assertEquals(knowledge.aliases(id), after.aliases(id))
            assertEquals(knowledge.category(custom.categoryId), after.category(custom.categoryId))
            before
        }
        withRepository(name) { _, repository ->
            assertEquals(expected, repository.observeItems().first())
            repository.clearPurchased()
        }
        withRepository(name) { _, repository ->
            assertEquals(expected.filterNot { it.isPurchased }, repository.observeItems().first())
        }
    }

    @Test
    fun newSheetRequiresCurrentActiveCountAndRestoresMixedSnapshot() = withDatabase { name ->
        withRepository(name) { _, repository ->
            val custom = repository.addWithKnowledge()
            repository.addSaved("Хлеб")
            assertTrue(repository.setPurchased(custom.id, true))
            val before = repository.observeItems().first()
            assertEquals(NewSheetResult.ConfirmationRequired(1), repository.startNewSheet())
            assertEquals(NewSheetResult.ConfirmationRequired(1), repository.startNewSheet(2))
            assertEquals(before, repository.observeItems().first())
            val deleted = (repository.startNewSheet(1) as NewSheetResult.Cleared).deleted
            assertEquals(before, deleted.map { it.item })
            assertTrue(repository.observeItems().first().isEmpty())
            assertEquals(RestoreItemsResult(2, null), repository.restoreItems(deleted))
            assertEquals(before, repository.observeItems().first())
        }
    }

    @Test
    fun newSheetWithoutActiveItemsPersistsAndCanReuseCatalogKnowledge() = withDatabase { name ->
        val (item, preference) = withRepository(name) { _, repository ->
            assertEquals(NewSheetResult.Cleared(emptyList()), repository.startNewSheet())
            val custom = repository.addWithKnowledge()
            assertTrue(repository.setPurchased(custom.id, true))
            val before = repository.observeItems().first()
            val cleared = repository.startNewSheet() as NewSheetResult.Cleared
            assertEquals(before, cleared.deleted.map { it.item })
            val id = requireNotNull(custom.productId)
            custom to repository.observeCatalog().first().preference(id)
        }
        withRepository(name) { _, repository ->
            assertTrue(repository.observeItems().first().isEmpty())
            val catalog = repository.observeCatalog().first()
            val id = requireNotNull(item.productId)
            assertEquals(preference, catalog.preference(id))
            assertEquals(id, catalog.resolve("Утренний помазон"))
            assertEquals("Семейные продукты", catalog.category(item.categoryId)?.label)
            val readded = repository.addSaved("Лурпак")
            assertEquals(id, readded.productId)
            assertEquals(item.displayName, readded.displayName)
            assertEquals(item.categoryId, readded.categoryId)
            assertEquals(preference.additions + 1, repository.observeCatalog().first().preference(id).additions)
        }
    }

    @Test
    fun groupUndoKeepsNewRowsAndFreshVersionOfTheSameProduct() = withDatabase { name ->
        withRepository(name) { _, repository ->
            val bread = repository.addSaved("Хлеб")
            val custom = repository.addWithKnowledge()
            val milk = repository.addSaved("Молоко")
            assertTrue(repository.setPurchased(milk.id, true))
            val before = repository.observeItems().first()
            val deleted = (repository.startNewSheet(2) as NewSheetResult.Cleared).deleted
            val new = repository.addSaved("Морковь")
            val addedAgain = repository.addSaved("Утренний помазон")
            val edited = repository.editItem(addedAgain.id, addedAgain.displayName, "6", "л", "новая запись")
                as ItemWriteResult.Saved
            assertEquals(custom.productId, addedAgain.productId)
            assertNotEquals(custom.id, addedAgain.id)

            assertEquals(RestoreItemsResult(2, edited.item), repository.restoreItems(deleted))
            val after = repository.observeItems().first()
            assertEquals(before.filter { it.id != custom.id }, after.filter { it.id == bread.id || it.id == milk.id })
            assertEquals(listOf(edited.item, new), after.filter { it.id == new.id || it.id == addedAgain.id }
                .map { row -> row.copy(sortKey = if (row.id == new.id) new.sortKey else edited.item.sortKey) })
            assertTrue(after.none { it.id == custom.id })
        }
    }

    @Test
    fun groupUndoCannotRestoreAnItemWhoseCatalogProductWasDeleted() = withDatabase { name ->
        withRepository(name) { _, repository ->
            val custom = repository.addWithKnowledge()
            assertTrue(repository.setPurchased(custom.id, true))
            val deleted = repository.clearPurchased()
            repository.addSaved("Лурпак")
            assertTrue(repository.deleteCatalogProduct(requireNotNull(custom.productId)))
            assertEquals(RestoreItemsResult(0, null), repository.restoreItems(deleted))
            assertTrue(repository.observeItems().first().isEmpty())
        }
    }

    private suspend fun ShoppingListRepository.addWithKnowledge(): ShoppingItem {
        val custom = addSaved("Мазло")
        return (editItem(
            custom.id, custom.displayName, "2", "уп.", "для гостей",
            CatalogEdits(CategoryChoice.New("Семейные продукты"), listOf("Лурпак", "Утренний помазон")),
        ) as ItemWriteResult.Saved).item
    }

    private suspend fun ShoppingListRepository.addSaved(name: String): ShoppingItem =
        (addItem(name) as ItemWriteResult.Saved).item

    private fun withDatabase(test: suspend (String) -> Unit) = runBlocking {
        val name = "test-cleanup-${UUID.randomUUID()}.db"
        try {
            test(name)
        } finally {
            context.deleteDatabase(name)
        }
        Unit
    }

    private suspend fun <T> withRepository(
        name: String,
        test: suspend (ShoppingListDatabase, ShoppingListRepository) -> T,
    ): T {
        val database = ShoppingListDatabase.open(context, name)
        try {
            return test(database, ShoppingListRepository(database))
        } finally {
            database.close()
        }
    }
}

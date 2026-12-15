package com.vishnya.listochek.data

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.vishnya.listochek.data.catalog.CatalogEdits
import com.vishnya.listochek.data.catalog.CategoryChoice
import com.vishnya.listochek.data.input.DuplicateDecision
import com.vishnya.listochek.data.input.PurchaseAddition
import com.vishnya.listochek.data.input.PurchaseMatcher
import com.vishnya.listochek.data.local.ShoppingListDatabase
import java.util.UUID
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class PurchaseGroupTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext

    @Test fun groupPreservesOrderIdentifiersNotesAndAppliesLastExplicitAmount() = withRepository { repo ->
        val tomatoes = repo.addSaved("Помидоры")
        val milk = repo.addSaved("Молоко")
        repo.editItem(milk.id, "Молоко", "2", "л", "для чая",
            CatalogEdits(category = CategoryChoice.New("На завтрак")))
        val eggs = repo.addSaved("Яйца")
        repo.editItem(eggs.id, "Яйца", "9", "шт.", "свежие")
        repo.setPurchased(eggs.id, true)
        val before = repo.observeItems().first()
        val beforeCatalog = repo.observeCatalog().first()
        val matcher = PurchaseMatcher(beforeCatalog, "ru-RU")
        val saved = repo.addPurchases(matcher.analyze(
            "Молоко, десять яиц, хлеб, Молоко три упаковки, яйца",
        ).map { it.toAddition() }) as PurchaseGroupResult.Saved
        val after = repo.observeItems().first()
        assertEquals(listOf("Молоко", "Яйца", "Хлеб", "Помидоры"), after.map { it.displayName })
        assertEquals(listOf(milk.id, eggs.id, after[2].id, tomatoes.id), after.map { it.id })
        assertEquals("3 уп.", after[0].amount())
        assertEquals("для чая", after[0].note)
        assertEquals(before.single { it.id == milk.id }.categoryId, after[0].categoryId)
        assertEquals("10 шт.", after[1].amount())
        assertFalse(after[1].isPurchased)
        assertEquals(1, saved.added)
        assertEquals(2, saved.updated)
        assertEquals(PurchaseUndoResult(0, 0), repo.undoPurchases(saved))
        assertEquals(before, repo.observeItems().first())
        val restored = repo.observeCatalog().first()
        assertNull(restored.resolve("хлеб").takeIf { restored.isUserProduct(it) })
        assertEquals(beforeCatalog.preference(requireNotNull(eggs.productId)), restored.preference(requireNotNull(eggs.productId)))
    }

    @Test fun aliasWritesRollbackOnConflictAndUndoRemovesOnlyCommittedAlias() = withRepository { repo ->
        val catalog = repo.observeCatalog().first()
        val id = requireNotNull(catalog.resolve("Котедж"))
        val conflict = repo.addPurchases(listOf(
            PurchaseAddition("Вода для похода"),
            PurchaseAddition("Котедж", id, alias = "Молоко"),
        ))
        assertTrue(conflict is PurchaseGroupResult.Conflict)
        assertTrue(repo.observeItems().first().isEmpty())
        assertNull(repo.observeCatalog().first().resolve("Вода для похода"))
        val saved = repo.addPurchases(listOf(PurchaseAddition("Котедж", id, alias = "Котедш"))) as PurchaseGroupResult.Saved
        assertEquals(id, repo.observeCatalog().first().resolve("Котедш"))
        repo.undoPurchases(saved)
        assertNull(repo.observeCatalog().first().resolve("Котедш"))
    }

    @Test fun undoPreservesLaterEditsAndIndependentAdditions() = withRepository { repo ->
        val milk = repo.addSaved("Молоко")
        repo.editItem(milk.id, "Молоко", "2", "л", "старое")
        val group = repo.addPurchases(listOf(PurchaseAddition("Молоко", milk.productId, "3"),
            PurchaseAddition("Семейский тархун"))) as PurchaseGroupResult.Saved
        repo.editItem(milk.id, "Молоко", "4", "л", "позже")
        val bread = repo.addSaved("Хлеб")
        val undo = repo.undoPurchases(group)
        assertEquals(1, undo.listConflicts)
        val rows = repo.observeItems().first()
        assertEquals(listOf(bread.id, milk.id), rows.map { it.id })
        assertEquals("4 л", rows.last().amount())
        assertEquals("позже", rows.last().note)
        assertNull(repo.observeCatalog().first().resolve("Семейский тархун"))
    }

    @Test fun potentialMergeKeepsIdentityAndDataAndCanBeUndone() = withRepository { repo ->
        val milk = repo.addSaved("Молоко")
        repo.editItem(milk.id, "Молоко", "3", "л", "для гостей",
            CatalogEdits(category = CategoryChoice.New("На завтрак"), addedAliases = listOf("Семейное молоко")))
        repo.setPurchased(milk.id, true)
        val before = repo.observeItems().first()
        val catalog = repo.observeCatalog().first()
        val variant = requireNotNull(catalog.resolve("Молоко 3%"))
        val pending = PurchaseMatcher(catalog, "ru-RU").analyze("Трёхпроцентное молоко").single().toAddition()
        val review = repo.addPurchases(listOf(pending)) as PurchaseGroupResult.DuplicateReview
        assertEquals(before, repo.observeItems().first())
        val candidate = review.candidates.getValue(0).single()
        val saved = repo.addPurchases(listOf(pending.copy(duplicateDecision = DuplicateDecision.Merge(candidate))))
            as PurchaseGroupResult.Saved
        val item = saved.items.single()
        assertEquals(milk.id, item.id)
        assertEquals(variant, item.productId)
        assertEquals("Молоко 3%", item.displayName)
        assertEquals("3 л", item.amount())
        assertEquals("для гостей", item.note)
        assertEquals(before.single().categoryId, item.categoryId)
        assertFalse(item.isPurchased)
        val after = repo.observeCatalog().first()
        assertEquals(milk.productId, after.resolve("Семейное молоко"))
        assertEquals(catalog.preference(variant), after.preference(variant))
        assertEquals(catalog.preference(requireNotNull(milk.productId)), after.preference(requireNotNull(milk.productId)))
        assertTrue(saved.showUndo)
        assertEquals(PurchaseUndoResult(0, 0), repo.undoPurchases(saved))
        assertEquals(before, repo.observeItems().first())
    }

    @Test fun choosingAmongVariantsAndSeparatingUsesExplicitAmounts() = withRepository { repo ->
        val one = repo.addSaved("Молоко 1%")
        val three = repo.addSaved("Молоко 3%")
        repo.editItem(three.id, three.displayName, "3", "л", "пометка")
        val incoming = PurchaseAddition("Молоко", quantity = "2", unit = "бут.")
        val review = repo.addPurchases(listOf(incoming)) as PurchaseGroupResult.DuplicateReview
        assertEquals(setOf(one.id, three.id), review.candidates.getValue(0).map { it.existingId }.toSet())
        val chosen = review.candidates.getValue(0).single { it.existingId == three.id }
        val saved = repo.addPurchases(listOf(incoming.copy(duplicateDecision = DuplicateDecision.Merge(chosen))))
            as PurchaseGroupResult.Saved
        assertEquals(three.id, saved.items.single().id)
        assertEquals("Молоко 3%", saved.items.single().displayName)
        assertEquals("2 бут.", saved.items.single().amount())
        assertEquals("пометка", saved.items.single().note)
        repo.undoPurchases(saved)
        repo.addPurchases(listOf(incoming.copy(duplicateDecision = DuplicateDecision.Separate)))
        assertEquals(listOf("Молоко", "Молоко 3%", "Молоко 1%"), repo.observeItems().first().map { it.displayName })
    }

    @Test fun possibleDuplicatesWithinGroupRetainOrderAndRollbackWithGroup() = withRepository { repo ->
        val group = listOf(PurchaseAddition("Молоко", quantity = "3", unit = "л"),
            PurchaseAddition("Молоко 3%"), PurchaseAddition("Яйца"))
        val review = repo.addPurchases(group) as PurchaseGroupResult.DuplicateReview
        assertTrue(repo.observeItems().first().isEmpty())
        val candidate = review.candidates.getValue(1).single()
        assertEquals(0, candidate.draftIndex)
        val additions = group.toMutableList()
        additions[1] = additions[1].copy(duplicateDecision = DuplicateDecision.Merge(candidate))
        val saved = repo.addPurchases(additions) as PurchaseGroupResult.Saved
        assertEquals(listOf("Молоко 3%", "Яйца"), saved.items.map { it.displayName })
        assertEquals("3 л", saved.items.first().amount())
        assertEquals(PurchaseUndoResult(0, 0), repo.undoPurchases(saved))
        assertTrue(repo.observeItems().first().isEmpty())
        val varieties = listOf("Молоко 1%", "Молоко 3%", "Сливочное масло", "Оливковое масло",
            "Красное сухое вино", "Белое сухое вино").map { PurchaseAddition(it) }
        assertEquals(6, (repo.addPurchases(varieties) as PurchaseGroupResult.Saved).added)
    }

    @Test fun staleChoiceReturnsToPreviewWithoutWritingOtherRows() = withRepository { repo ->
        val milk = repo.addSaved("Молоко")
        val incoming = PurchaseAddition("Молоко 3%")
        val review = repo.addPurchases(listOf(incoming)) as PurchaseGroupResult.DuplicateReview
        val candidate = review.candidates.getValue(0).single()
        repo.editItem(milk.id, milk.displayName, "5", "л", "новое")
        val before = repo.observeItems().first()
        val result = repo.addPurchases(listOf(
            incoming.copy(duplicateDecision = DuplicateDecision.Merge(candidate)), PurchaseAddition("Яйца"),
        ))
        assertTrue(result is PurchaseGroupResult.DuplicateReview)
        assertEquals(before, repo.observeItems().first())
    }

    @Test fun legacyPercentNamesStayInCatalogAndEquivalentAdditionsReuseTheListRow() = withRepository { repo ->
        val legacy = repo.addSaved("Раствор")
        val explicit = "Раствор трехпроцентный"
        val relabeled = (repo.editItem(legacy.id, explicit, "2", "л", "этикетка") as ItemWriteResult.Saved).item
        val catalog = repo.observeCatalog().first()
        val matcher = PurchaseMatcher(catalog, "ru-RU")
        val additions = matcher.analyze("Раствор 3%, раствор три процента 3 л, раствор 1%").map { it.toAddition() }
        val saved = repo.addPurchases(additions) as PurchaseGroupResult.Saved
        assertEquals(2, saved.items.size)
        assertEquals(listOf(explicit, "Раствор 1%"), saved.items.map { it.displayName })
        assertEquals(relabeled.id, saved.items.first().id)
        assertEquals(relabeled.productId, saved.items.first().productId)
        assertEquals("3 л", saved.items.first().amount())
        assertEquals("этикетка", saved.items.first().note)
        val after = repo.observeCatalog().first()
        assertEquals(relabeled.productId, after.resolve("трёхпроцентный раствор"))
        assertTrue(after.aliases(relabeled.productId).none { it.userDefined })
        assertTrue(after.containsProduct(requireNotNull(legacy.productId)))
    }

    @Test fun morphologicalAdditionsDoNotWriteAPreferredNameOrOverwriteAUserChoice() = withRepository { repo ->
        val catalog = repo.observeCatalog().first()
        val butter = PurchaseMatcher(catalog, "ru-RU").analyze("пачку масла").single()
        val id = requireNotNull(butter.productId)
        val group = repo.addPurchases(listOf(butter.toAddition())) as PurchaseGroupResult.Saved
        val row = group.items.single()
        assertEquals("Масло", row.displayName)
        assertNull(repo.observeCatalog().first().preference(id).preferredName)
        repo.editItem(row.id, "Масло", "1", "пач.", "", CatalogEdits(addedAliases = listOf("Мазло")))
        repo.editItem(row.id, "Мазло", "1", "пач.", "")
        val custom = repo.observeCatalog().first()
        val matcher = PurchaseMatcher(custom, "ru-RU")
        assertEquals("Мазло", matcher.analyze("пачку масла").single().name)
        assertEquals(id, matcher.analyze("Мазло").single().productId)
        assertEquals(1, custom.aliases(id).count { it.userDefined })
    }

    private suspend fun ShoppingListRepository.addSaved(name: String) =
        (addItem(name) as ItemWriteResult.Saved).item

    private fun withRepository(test: suspend (ShoppingListRepository) -> Unit): Unit = runBlocking {
        val name = "purchases-${UUID.randomUUID()}.db"
        val database = ShoppingListDatabase.open(context, name)
        try {
            test(ShoppingListRepository(database))
        } finally {
            database.close()
            context.deleteDatabase(name)
        }
    }
}

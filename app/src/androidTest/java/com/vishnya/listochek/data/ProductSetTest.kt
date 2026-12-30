package com.vishnya.listochek.data

import android.database.sqlite.SQLiteDatabase
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.vishnya.listochek.data.input.NewVoiceCorrection
import com.vishnya.listochek.data.input.PurchaseAddition
import com.vishnya.listochek.data.input.PurchaseDraftRow
import com.vishnya.listochek.data.input.SetMatch
import com.vishnya.listochek.data.input.ProductSetIndex
import com.vishnya.listochek.data.input.ingredientRows
import com.vishnya.listochek.data.local.ShoppingListDatabase
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class ProductSetTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext

    @Test fun schemaFourMigrationKeepsRowsCatalogAndVoiceCorrection() = withDatabaseName { name ->
        val file = context.getDatabasePath(name)
        file.parentFile?.mkdirs()
        val schema = instrumentation.context.assets
            .open("com.vishnya.listochek.data.local.ShoppingListDatabase/4.json")
            .bufferedReader().use { JSONObject(it.readText()).getJSONObject("database") }
        SQLiteDatabase.openOrCreateDatabase(file, null).use { old ->
            val entities = schema.getJSONArray("entities")
            for (index in 0 until entities.length()) {
                val table = entities.getJSONObject(index)
                val tableName = table.getString("tableName")
                old.execSQL(table.getString("createSql").replace("\${TABLE_NAME}", tableName))
                val indices = table.optJSONArray("indices") ?: continue
                for (i in 0 until indices.length()) {
                    old.execSQL(indices.getJSONObject(i).getString("createSql").replace("\${TABLE_NAME}", tableName))
                }
            }
            val setup = schema.getJSONArray("setupQueries")
            for (index in 0 until setup.length()) old.execSQL(setup.getString(index))
            old.execSQL("INSERT INTO user_products VALUES ('user:old', 'Семейское молоко')")
            old.execSQL("INSERT INTO user_categories VALUES ('home', 'Своё', 'своё')")
            old.execSQL("INSERT INTO user_aliases VALUES ('домашнее', 'user:old', 'Домашнее')")
            old.execSQL("INSERT INTO product_preferences VALUES ('user:old', 'Семейское молоко', 'home', 4, 9)")
            old.execSQL("INSERT INTO voice_corrections VALUES ('ru-RU', 'домаснее', 'Домаснее', 'user:old', 9, 'rev')")
            old.execSQL("""
                INSERT INTO shopping_items VALUES
                    ('purchased-uuid', 'Семейское молоко', 'семейское молоко', '2', 'л', 'для гостей', 1, 5, 1, 2, 'user:old', 'home'),
                    ('active-uuid', 'Семейское молоко', 'семейское молоко', '1', 'л', 'для дома', 0, -10, 3, 4, 'user:old', 'home')
            """.trimIndent())
            old.version = 4
        }
        open(name) { database ->
            val repository = ShoppingListRepository(database)
            val rows = repository.observeItems().first()
            assertEquals(listOf("active-uuid", "purchased-uuid"), rows.map { it.id })
            assertEquals(listOf(-10L, 5L), rows.map { it.sortKey })
            assertEquals(listOf(false, true), rows.map { it.isPurchased })
            assertEquals(listOf("1 л", "2 л"), rows.map { it.amount() })
            assertEquals(listOf("для дома", "для гостей"), rows.map { it.note })
            assertTrue(rows.all { it.sourceSetId == null && it.sourceSetName == null })
            val catalog = repository.observeCatalog().first()
            assertEquals("user:old", catalog.resolve("Домашнее"))
            assertEquals("Своё", catalog.category("home")?.label)
            assertEquals(4L, catalog.preference("user:old").additions)
            val correction = repository.observeVoiceCorrections().first().single()
            assertEquals("rev", correction.revision)
            assertEquals("user:old", correction.productId)
            assertFalse(correction.isSet)
            assertTrue(repository.observeProductSets().first().isEmpty())
        }
    }

    @Test fun ordinaryAndTwoSetDestinationsStayIndependentWithUndo() = withDatabaseName { name ->
        open(name) { database ->
            val repository = ShoppingListRepository(database)
            val catalog = repository.observeCatalog().first()
            val tomato = requireNotNull(catalog.resolve("Помидоры"))
            val ordinary = (repository.addPurchases(listOf(PurchaseAddition("Помидоры", tomato,
                "2", "кг", note = "Плотные"))) as PurchaseGroupResult.Saved).items.single()
            val zh = create(repository, "Жужка", tomato, "Мягкие")
            val picnic = create(repository, "Пикник", tomato, "Спелые")
            val rows = repository.observeItems().first()
            val added = repository.addPurchases(
                SetMatch(zh).ingredientRows(rows).map { it.toAddition() } +
                    SetMatch(picnic).ingredientRows(rows).map { it.toAddition() },
            ) as PurchaseGroupResult.Saved
            val zhRow = added.items.first()
            assertEquals(listOf("Жужка", "Пикник", null), repository.observeItems().first().map { it.sourceSetName })
            assertEquals("Мягкие", zhRow.note)
            assertEquals(3L, repository.observeCatalog().first().preference(tomato).additions)
            repository.setPurchased(zhRow.id, true)
            val repeated = SetMatch(zh).ingredientRows(repository.observeItems().first()).single()
            assertFalse(repeated.included)
            val restore = repository.addPurchases(listOf(repeated.copy(quantity = "4", note = "Для салата")
                .toAddition())) as PurchaseGroupResult.Saved
            assertEquals(zhRow.id, restore.items.single().id)
            assertEquals("4 кг", restore.items.single().amount())
            assertFalse(restore.items.single().isPurchased)
            assertEquals(PurchaseUndoResult(0, 0), repository.undoPurchases(restore))
            assertTrue(repository.observeItems().first().single { it.id == zhRow.id }.isPurchased)
            val plain = repository.addPurchases(listOf(PurchaseAddition("Помидоры", tomato, "3", "кг")))
                as PurchaseGroupResult.Saved
            assertEquals(ordinary.id, plain.items.single().id)
            assertEquals("3 кг", plain.items.single().amount())
            assertEquals(3, repository.observeItems().first().size)
            val deleted = requireNotNull(repository.deleteItem(zhRow.id))
            assertTrue(repository.restoreItem(deleted) is ItemWriteResult.Saved)
            repository.startNewSheet(repository.observeItems().first().count { !it.isPurchased })
            assertTrue(repository.observeItems().first().isEmpty())
            assertTrue(SetMatch(zh).ingredientRows(emptyList()).single().included)
            assertEquals(2, repository.observeProductSets().first().size)
        }
    }

    @Test fun savedTemplateAndCorrectionSurviveReopenRenameAndDeletion() = withDatabaseName { name ->
        var id = ""
        open(name) { database ->
            val repository = ShoppingListRepository(database)
            val tomato = requireNotNull(repository.observeCatalog().first().resolve("Помидоры"))
            val template = create(repository, "Жужка", tomato, "Мягкие")
            id = template.set.id
            val ingredients = SetMatch(template).ingredientRows(emptyList(), "Жучка", "ru-RU")
            val invalid = PurchaseAddition("Помидоры", tomato,
                voiceCorrection = NewVoiceCorrection("ru-RU", "Жучка", tomato))
            // Обе записи, включая создание покупки и исправление, откатываются при конфликте целей.
            assertTrue(repository.addPurchases(ingredients.map { it.toAddition() } + invalid)
                is PurchaseGroupResult.CorrectionConflict)
            assertTrue(repository.observeItems().first().isEmpty())
            assertTrue(repository.observeVoiceCorrections().first().isEmpty())
            val saved = repository.addPurchases(ingredients.map { it.toAddition() }) as PurchaseGroupResult.Saved
            assertEquals(PurchaseUndoResult(0, 0), repository.undoPurchases(saved))
            assertTrue(repository.observeVoiceCorrections().first().isEmpty())
            repository.addPurchases(ingredients.map { it.toAddition() })
            val rename = ProductSetDraft(template).copy(name = "Жужка на завтра")
            assertEquals(ProductSetSaveResult.Saved, repository.saveProductSet(rename))
            val renamed = repository.observeProductSets().first().single()
            assertEquals(id, renamed.set.id)
            assertEquals(template.ingredients.single().id, renamed.ingredients.single().id)
            assertTrue(template.aliases.single() in renamed.aliases)
            assertEquals(id, ProductSetIndex(listOf(renamed)).exact("  ЖУЖКА ").single().template.set.id)
            assertEquals(ProductSetSaveResult.Saved, repository.saveProductSet(
                ProductSetDraft(renamed).copy(name = "  ЖУЖКА  НА ЗАВТРА ")))
            val normalized = repository.observeProductSets().first().single()
            assertEquals(renamed.aliases.toSet(), normalized.aliases.toSet())
            assertEquals(ProductSetSaveResult.Saved, repository.saveProductSet(
                ProductSetDraft(normalized).copy(name = "Жужка")))
            val restored = repository.observeProductSets().first().single()
            assertEquals(setOf("жужка дома", "жужка на завтра"), restored.aliases.map { it.nameKey }.toSet())
            assertEquals(ProductSetSaveResult.Saved, repository.saveProductSet(
                ProductSetDraft(restored).copy(name = "Жужка на завтра")))
        }
        open(name) { database ->
            val repository = ShoppingListRepository(database)
            assertEquals("Жужка на завтра", repository.observeProductSets().first().single().set.name)
            assertTrue(repository.observeVoiceCorrections().first().single().isSet)
            assertEquals(id, repository.observeVoiceCorrections().first().single().productId)
            repository.deleteProductSet(id)
            assertTrue(repository.observeProductSets().first().isEmpty())
            assertTrue(repository.observeVoiceCorrections().first().isEmpty())
            assertEquals("Жужка", repository.observeItems().first().single().sourceSetName)
            assertEquals("Мягкие", repository.observeItems().first().single().note)
            assertEquals(0, database.openHelper.readableDatabase.query("SELECT * FROM product_set_aliases").use { it.count })
        }
    }

    @Test fun aliasesAreUniqueAndReferencedCatalogProductIsProtected() = withDatabaseName { name ->
        open(name) { database ->
            val repository = ShoppingListRepository(database)
            val row = IngredientDraft(PurchaseDraftRow("Семейский товар", "Семейский товар", note = "Специальный"))
            val second = row.copy(id = UUID.randomUUID().toString(), row = row.row.copy(note = "Обычный"))
            val draft = ProductSetDraft(name = "Семейный", ingredients = listOf(row, second), aliases = listOf("Особый"))
            assertEquals(ProductSetSaveResult.Saved, repository.saveProductSet(draft))
            assertTrue(repository.saveProductSet(draft.copy(name = "  оСОБЫЙ ", aliases = emptyList()))
                is ProductSetSaveResult.NameConflict)
            val set = repository.observeProductSets().first().single()
            val id = set.ingredients.first().productId
            assertEquals(id, set.ingredients.last().productId)
            val purchases = SetMatch(set).ingredientRows(emptyList()).map { it.toAddition() }
            repository.addPurchases(purchases)
            assertEquals(listOf("Специальный", "Обычный"), repository.observeItems().first().map { it.note })
            assertTrue(SetMatch(set).ingredientRows(repository.observeItems().first()).none { it.included })
            assertEquals(listOf("Семейный"), repository.catalogDeletion(id)?.affectedSets)
            assertFalse(repository.deleteCatalogProduct(id))
            repository.deleteProductSet(set.set.id)
            assertTrue(repository.deleteCatalogProduct(id))
        }
    }

    @Test fun preservesTemplateAndSelectionAcrossProcessesAndReinstall() = runBlocking {
        val arguments = InstrumentationRegistry.getArguments()
        val step = arguments.getString("setPersistenceStep")
        assumeTrue(step == "write" || step == "read" || step == "cleanup")
        val run = UUID.fromString(requireNotNull(arguments.getString("setPersistenceRun")))
        val name = "sets-persistence-$run.db"
        val snapshot = context.filesDir.resolve("sets-persistence-$run.txt")
        if (step == "cleanup") {
            context.deleteDatabase(name)
            snapshot.delete()
            return@runBlocking
        }
        open(name) { database ->
            val repository = ShoppingListRepository(database)
            if (step == "write") {
                val tomato = requireNotNull(repository.observeCatalog().first().resolve("Помидоры"))
                val template = create(repository, "Жужка", tomato, "Мягкие")
                val selected = SetMatch(template).ingredientRows(emptyList(), "Жучка", "ru-RU").single()
                assertTrue(repository.addPurchases(listOf(selected.toAddition())) is PurchaseGroupResult.Saved)
            }
            val template = repository.observeProductSets().first().single()
            val row = repository.observeItems().first().single()
            val correction = repository.observeVoiceCorrections().first().single()
            assertEquals(template.set.id, row.sourceSetId)
            assertEquals(template.set.id, correction.productId)
            val value = listOf(template, row, correction).joinToString("\n")
            if (step == "write") snapshot.writeText(value) else assertEquals(snapshot.readText(), value)
        }
    }

    private suspend fun create(repository: ShoppingListRepository, name: String, product: String, note: String) =
        ProductSetDraft(name = name, aliases = listOf("$name дома"), ingredients = listOf(
            IngredientDraft(PurchaseDraftRow("Помидоры", "Помидоры", "1", "кг", product, note = note)),
        )).let { draft ->
            assertEquals(ProductSetSaveResult.Saved, repository.saveProductSet(draft))
            repository.observeProductSets().first().single { it.set.name == name }
        }

    private suspend fun open(name: String, block: suspend (ShoppingListDatabase) -> Unit) {
        val database = ShoppingListDatabase.open(context, name)
        try {
            block(database)
        } finally {
            database.close()
        }
    }

    private fun withDatabaseName(block: suspend (String) -> Unit) = runBlocking {
        val name = "sets-${UUID.randomUUID()}.db"
        try {
            block(name)
        } finally {
            context.deleteDatabase(name)
        }
    }
}

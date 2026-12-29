package com.vishnya.listochek.data

import android.database.sqlite.SQLiteDatabase
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.vishnya.listochek.data.catalog.AliasProblem
import com.vishnya.listochek.data.catalog.BuiltinCatalog
import com.vishnya.listochek.data.catalog.CatalogEdits
import com.vishnya.listochek.data.catalog.CatalogProduct
import com.vishnya.listochek.data.catalog.CatalogSettings
import com.vishnya.listochek.data.catalog.CatalogSnapshot
import com.vishnya.listochek.data.catalog.CategoryChoice
import com.vishnya.listochek.data.catalog.OTHER_CATEGORY
import com.vishnya.listochek.data.catalog.SuggestionState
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
class SmartCatalogTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private var now = 1_000L

    @Test
    fun bundledCatalogHasStableUniqueIdsUnambiguousNamesAndIndependentLanguages() = runBlocking {
        val builtin = BuiltinCatalog.load(context.assets)
        assertEquals(2, builtin.version)
        assertTrue(builtin.products.size in 500..1000)
        assertTrue(builtin.products.any { it.region == "IL" })
        assertEquals(26, builtin.categories.size)
        val names = mutableMapOf<String, String>()
        for (product in builtin.products) {
            for (name in product.names.values + product.aliases.values.flatten()) {
                val other = names.put(itemNameKey(name), product.id)
                assertTrue("Неоднозначное название: $name", other == null || other == product.id)
            }
        }
        fun snapshot(settings: CatalogSettings) =
            CatalogSnapshot(builtin, settings, emptyList(), emptyList(), emptyList(), emptyList())
        val default = snapshot(CatalogSettings())
        val cottage = requireNotNull(default.resolve("Котедж"))
        assertEquals(cottage, default.resolve("קוטג׳"))
        assertEquals("Котедж", default.suggest("קוט", emptyList(), now).first().label)
        assertNotEquals(cottage, default.resolve("Творог"))
        val noRegion = snapshot(CatalogSettings(regions = emptySet(), interfaceLanguage = "he"))
        assertNull(noRegion.resolve("קוטג׳"))
        assertEquals(default.resolve("Молоко"), noRegion.resolve("חלב"))
        val hebrewSearch = snapshot(CatalogSettings(searchLanguages = setOf("he"), voiceLanguage = "en"))
        assertNull(hebrewSearch.resolve("Котедж"))
        assertEquals(cottage, hebrewSearch.resolve("קוטג׳"))
    }

    @Test
    fun activeAndPurchasedDuplicatesKeepTheRowAndOnlyRestoreIncrementsUsage() = inDatabase { _, repository ->
        val milk = repository.addSaved("Молоко")
        val potato = repository.addSaved("Картошка")
        val id = requireNotNull(potato.productId)
        val edited = (repository.editItem(potato.id, "Картошка", "1,5", "кг", "для супа") as ItemWriteResult.Saved).item
        assertEquals(SuggestionState.ACTIVE, repository.suggestion("Картофель").state)
        assertEquals("Картошка", repository.suggestion("Картофель").label)
        now = 2_000L
        val active = repository.addItem("Картофель") as ItemWriteResult.Repeated
        assertFalse(active.wasPurchased)
        assertEquals(edited.copy(sortKey = active.item.sortKey), active.item)
        val activeRows = repository.observeItems().first()
        assertEquals(listOf(potato.id, milk.id), activeRows.map { it.id })
        assertEquals(1L, repository.observeCatalog().first().preference(id).additions)
        assertEquals(1_000L, repository.observeCatalog().first().preference(id).lastAddedAt)
        repository.setPurchased(potato.id, true)
        assertEquals(SuggestionState.PURCHASED, repository.suggestion("Картофель").state)
        now = 3_000L
        val restored = repository.addItem("Картофель") as ItemWriteResult.Repeated
        assertTrue(restored.wasPurchased)
        assertEquals(edited.copy(sortKey = restored.item.sortKey, updatedAt = now), restored.item)
        assertEquals(listOf(potato.id, milk.id), repository.observeItems().first().map { it.id })
        val preference = repository.observeCatalog().first().preference(id)
        assertEquals(2L, preference.additions)
        assertEquals(now, preference.lastAddedAt)
    }

    @Test
    fun namesForVarietiesStayDistinctAndTyposBecomeUncorrectedCustomNames() = inDatabase { _, repository ->
        val butter = repository.addSaved("Масло сливочное")
        val sunflower = repository.addSaved("Подсолнечное масло")
        val milkHint = repository.suggestion("Малоко")
        val typo = repository.addSaved("Малоко")
        assertNotEquals(butter.productId, sunflower.productId)
        assertNotEquals(milkHint.productId, typo.productId)
        assertEquals("Малоко", typo.displayName)
        assertEquals(OTHER_CATEGORY, typo.categoryId)
        assertEquals(typo.productId, repository.suggestion("Малоко").productId)
        repository.deleteItem(typo.id)
        val readd = repository.addSaved("малоко")
        assertEquals(typo.productId, readd.productId)
        assertNotEquals(typo.id, readd.id)
        val milk = repository.addItem(milkHint.label, milkHint.productId) as ItemWriteResult.Saved
        assertEquals("Молоко", milk.item.displayName)
    }

    @Test
    fun categoriesAndAliasesAreTransactionalAndApplyToAllNamesOfTheSameProduct() = inDatabase { database, repository ->
        val cottage = repository.addSaved("Котедж")
        val id = requireNotNull(cottage.productId)
        val refused = repository.editItem(cottage.id, cottage.displayName, "", "", "",
            CatalogEdits(CategoryChoice.New("Халави"), listOf("Молоко", "Утренний котедж")))
        assertEquals(ItemWriteResult.InvalidAlias("Молоко", AliasProblem.CONFLICT), refused)
        assertTrue(database.userCatalogDao().categories().isEmpty())
        assertTrue(database.userCatalogDao().aliases().isEmpty())
        val edited = (repository.editItem(cottage.id, cottage.displayName, "", "", "",
            CatalogEdits(CategoryChoice.New(" Халави "), listOf("Утренний котедж"))) as ItemWriteResult.Saved).item
        val category = edited.categoryId
        assertEquals("Халави", repository.observeCatalog().first().category(category)?.label)
        assertEquals(category, repository.observeCatalog().first().preference(id).categoryId)
        repository.deleteItem(cottage.id)
        val byAlias = repository.addSaved("Утренний котедж")
        assertEquals(id, byAlias.productId)
        assertEquals(category, byAlias.categoryId)
        assertEquals(category, repository.observeCatalog().first().categoryId(
            repository.observeCatalog().first().resolve("קוטג׳"),
        ))
        repository.editItem(byAlias.id, byAlias.displayName, "", "", "",
            CatalogEdits(CategoryChoice.New("ХАЛАВИ"), removedAliases = setOf(itemNameKey("Утренний котедж"))))
        assertEquals(1, database.userCatalogDao().categories().size)
        assertTrue(database.userCatalogDao().aliases().isEmpty())
        assertNull(repository.observeCatalog().first().resolve("Утренний котедж"))
        assertEquals(byAlias.id, (repository.addItem("Утренний котедж") as ItemWriteResult.Repeated).item.id)
        assertEquals("dairy", repository.addSaved("Творог").categoryId)
    }

    @Test
    fun sharedAliasIsRecheckedWhenAnotherMemberAddsItBeforeSave() = inDatabase { database, repository ->
        val first = (repository.addItem("Масло первое") as ItemWriteResult.Saved).item
        val second = (repository.addItem("Масло второе") as ItemWriteResult.Saved).item
        val profile = com.vishnya.listochek.data.sync.Profile("uid", "family", "member", UUID.randomUUID().toString(),
            ready = true, catalogCursor = 0)
        database.syncStore().insert(profile)
        database.syncScope = { profile.scope }
        val alias = "Наш перекус"
        val draft = CatalogEdits(addedAliases = listOf(alias))
        assertNull(repository.catalog().resolve(alias))
        repository.editItem(first.id, first.displayName, "", "", "", draft)
        assertEquals(ItemWriteResult.InvalidAlias(alias, AliasProblem.SHARED),
            repository.editItem(second.id, second.displayName, "", "", "", draft))
        assertEquals(first.productId, repository.catalog().resolve(alias))
        val confirmed = draft.copy(confirmedSharedAliases = setOf("наш перекус"))
        assertTrue(repository.editItem(second.id, second.displayName, "", "", "", confirmed) is ItemWriteResult.Saved)
        assertNull(repository.catalog().resolve(alias))
        assertEquals(setOf(first.productId, second.productId), repository.catalog().inputOwners(alias).toSet())
        repository.editItem(second.id, second.displayName, "", "", "",
            CatalogEdits(removedAliases = setOf("наш перекус")))
        assertEquals(first.productId, repository.catalog().resolve(alias))
    }

    @Test
    fun occupiedFamilyNamePreservesProductAndSavesIndependentFields() = inDatabase { db, repo ->
        val first = repo.addSaved("Чай из сада")
        val other = repo.addSaved("Чай с жасмином")
        val profile = com.vishnya.listochek.data.sync.Profile("uid", "family", "member", UUID.randomUUID().toString(),
            ready = true, catalogCursor = 0)
        db.syncStore().insert(profile)
        db.syncScope = { profile.scope }
        val saved = repo.editItem(first.id, other.displayName, "3", "шт.", "свежий") as ItemWriteResult.Saved
        assertTrue(saved.renameRejected)
        assertEquals(first.productId, saved.item.productId)
        assertEquals(first.displayName, saved.item.displayName)
        assertEquals(other.productId, repo.catalog().resolve(other.displayName))
        val fields = org.json.JSONObject(db.syncStore().queue().single().payload).getJSONObject("fields")
        assertEquals("3", fields.getString("quantity"))
        assertEquals("свежий", fields.getString("note"))
        assertFalse(fields.has("name"))
    }

    @Test
    fun offlineRenameKeepsSharedAliasAndPrimaryNamePriority() = inDatabase { database, repository ->
        val first = repository.addSaved("Тестовый творог")
        val second = repository.addSaved("Домашний сыр")
        val profile = com.vishnya.listochek.data.sync.Profile("uid", "family", "member", UUID.randomUUID().toString(),
            ready = true, catalogCursor = 0)
        database.syncStore().insert(profile)
        database.syncScope = { profile.scope }
        val old = first.displayName
        val key = itemNameKey(old)
        val dao = database.userCatalogDao()
        dao.insert(com.vishnya.listochek.data.local.UserAlias(key, second.productId!!, old))
        assertEquals(listOf(first.productId), repository.catalog().inputOwners(old))
        val item = (repository.editItem(first.id, "Творог контрольный", "", "", "") as ItemWriteResult.Saved).item
        assertEquals(first.productId, item.productId)
        repository.editItem(item.id, "  ТВОРОГ   контрольный ", "", "", "")
        val catalog = ShoppingListRepository(database).catalog()
        assertEquals(setOf(first.productId, second.productId), catalog.inputOwners(old).toSet())
        assertEquals(listOf(old), catalog.aliases(first.productId).map { it.name })
        assertEquals(second.productId, dao.aliases().single().productId)
        assertEquals(2, dao.products().size)
    }

    @Test
    fun saveRechecksAliasesAgainstLatestCatalogAndTreatsSameProductAliasAsIdempotent() = inDatabase { database, repository ->
        val cottage = repository.addSaved("Котедж")
        val milk = repository.addSaved("Молоко")
        val alias = "Семейный перекус"
        val staleDraft = CatalogEdits(CategoryChoice.New("Халави"), listOf("Другой перекус", alias))
        assertNull(repository.observeCatalog().first().resolve(alias))
        assertTrue(repository.editItem(milk.id, milk.displayName, "", "", "",
            CatalogEdits(addedAliases = listOf(alias))) is ItemWriteResult.Saved)
        assertEquals(ItemWriteResult.InvalidAlias(alias, AliasProblem.CONFLICT),
            repository.editItem(cottage.id, cottage.displayName, "2", "", "", staleDraft))
        assertEquals(cottage, repository.observeItems().first().single { it.id == cottage.id })
        assertTrue(database.userCatalogDao().categories().isEmpty())
        assertEquals(listOf(alias), database.userCatalogDao().aliases().map { it.name })

        assertTrue(repository.editItem(milk.id, milk.displayName, "2", "", "",
            CatalogEdits(addedAliases = listOf("СЕМЕЙНЫЙ ПЕРЕКУС", "Сладкий перекус", "СЛАДКИЙ ПЕРЕКУС")))
            is ItemWriteResult.Saved)
        assertEquals(setOf(alias, "Сладкий перекус"), database.userCatalogDao().aliases().map { it.name }.toSet())
    }

    @Test
    fun promotingAnAliasPreservesIdentityHistoryAndDetailsAcrossReopenAndReverseSwap(): Unit = runBlocking {
        val databaseName = "test-alias-promotion-${UUID.randomUUID()}.db"
        val labels = listOf("Лурпак", "Мазло", "Утренний помазон")
        try {
            val promoted = withRoom(databaseName) { database ->
                val repository = ShoppingListRepository(database, clock = { now })
                val row = repository.addSaved(labels[0])
                repository.addSaved("Молоко")
                val productId = requireNotNull(row.productId)
                assertTrue(repository.editItem(row.id, row.displayName, "2", "шт.", "на завтрак",
                    CatalogEdits(CategoryChoice.Existing("sauces"), labels.drop(1))) is ItemWriteResult.Saved)
                assertTrue(repository.setPurchased(row.id, true))
                val before = repository.observeItems().first().single { it.id == row.id }
                val stats = repository.observeCatalog().first().preference(productId)
                now = 5_000L

                val saved = (repository.editItem(row.id, "  Мазло  ", "2", "шт.", "на завтрак",
                    CatalogEdits(addedAliases = listOf("лурпак"))) as ItemWriteResult.Saved).item
                assertEquals(before.copy(displayName = labels[1], updatedAt = now), saved)
                assertEquals(labels[1], database.userCatalogDao().products().single().name)
                val catalog = repository.observeCatalog().first()
                assertEquals(stats.copy(preferredName = labels[1]), catalog.preference(productId))
                assertEquals(setOf(labels[0], labels[2]), catalog.aliases(productId).map { it.name }.toSet())
                assertEquals(2, database.userCatalogDao().aliases().size)
                for (label in labels) {
                    assertEquals(productId, catalog.resolve(label))
                    val suggestion = catalog.suggest(label, listOf(saved), now).first()
                    assertEquals(productId, suggestion.productId)
                    assertEquals(labels[1], suggestion.label)
                }
                saved
            }

            withRoom(databaseName) { database ->
                val repository = ShoppingListRepository(database, clock = { now })
                val id = requireNotNull(promoted.productId)
                assertEquals(promoted, repository.observeItems().first().single { it.id == promoted.id })
                val persisted = repository.observeCatalog().first()
                assertEquals(1L, persisted.preference(id).additions)
                assertEquals(labels[1], persisted.preference(id).preferredName)
                assertEquals(setOf(labels[0], labels[2]), persisted.aliases(id).map { it.name }.toSet())

                val reversed = (repository.editItem(promoted.id, labels[0], "2", "шт.", "на завтрак")
                    as ItemWriteResult.Saved).item
                assertEquals(promoted.copy(displayName = labels[0]), reversed)
                assertEquals(labels[0], database.userCatalogDao().products().single().name)
                val reversedCatalog = repository.observeCatalog().first()
                assertEquals(setOf(labels[1], labels[2]), reversedCatalog.aliases(id).map { it.name }.toSet())
                assertEquals(persisted.preference(id).copy(preferredName = labels[0]), reversedCatalog.preference(id))
                assertEquals(2, database.userCatalogDao().aliases().size)
                repository.deleteItem(promoted.id)
                val readded = repository.addSaved(labels[1])
                assertEquals(id, readded.productId)
                assertEquals(labels[0], readded.displayName)
                assertEquals("sauces", readded.categoryId)
                assertEquals(labels[0], repository.observeCatalog().first().preference(id).preferredName)
                assertEquals(1, database.userCatalogDao().products().size)
            }
        } finally {
            context.deleteDatabase(databaseName)
        }
    }

    @Test
    fun aForeignNameOrPartialMatchDoesNotPromoteACustomAlias() = inDatabase { database, repository ->
        val row = repository.addSaved("Лурпак")
        val milk = repository.addSaved("Молоко")
        repository.editItem(row.id, row.displayName, "", "", "", CatalogEdits(addedAliases = listOf("Мазло")))
        assertEquals(ItemWriteResult.Duplicate(milk), repository.editItem(row.id, milk.displayName, "", "", ""))
        assertEquals("Лурпак", database.userCatalogDao().products().single().name)
        val edited = (repository.editItem(row.id, "Мазл", "", "", "") as ItemWriteResult.Saved).item
        assertNotEquals(row.productId, edited.productId)
        val catalog = repository.observeCatalog().first()
        assertEquals(row.productId, catalog.resolve("Мазло"))
        assertEquals(row.productId, catalog.resolve("Лурпак"))
        assertTrue(catalog.aliases(edited.productId).isEmpty())
        assertEquals(1L, catalog.preference(requireNotNull(row.productId)).additions)
        assertEquals(0L, catalog.preference(requireNotNull(edited.productId)).additions)
    }

    @Test
    fun renamingDoesNotTransferAliasesOrCategoryAndDoesNotCreateAnAlias() = inDatabase { database, repository ->
        val whisky = repository.addSaved("Виски")
        val builtinAliases = repository.observeCatalog().first().aliases(whisky.productId)
        val edited = (repository.editItem(whisky.id, "Whiskey", "", "", "", CatalogEdits(
            CategoryChoice.New("Крепкие напитки"), listOf("Семейный напиток"),
        )) as ItemWriteResult.Saved).item
        assertEquals(whisky.productId, edited.productId)
        val editedCatalog = repository.observeCatalog().first()
        assertEquals("Whiskey", editedCatalog.preference(requireNotNull(whisky.productId)).preferredName)
        assertEquals(builtinAliases, editedCatalog.aliases(whisky.productId).filterNot { it.userDefined })
        assertTrue(database.userCatalogDao().products().isEmpty())
        val renamed = (repository.editItem(whisky.id, "Односолодовый виски", "", "", "") as ItemWriteResult.Saved).item
        assertEquals(whisky.id, renamed.id)
        assertNotEquals(whisky.productId, renamed.productId)
        assertEquals("alcohol", renamed.categoryId)
        val catalog = repository.observeCatalog().first()
        assertEquals(whisky.productId, catalog.resolve("Семейный напиток"))
        assertEquals(edited.categoryId, catalog.categoryId(catalog.resolve("Whiskey")))
        assertTrue(catalog.aliases(renamed.productId).none { it.userDefined })
        assertEquals(edited.categoryId, repository.addSaved("Виски").categoryId)
    }

    @Test
    fun migrationFromSchemaTwoPreservesEveryRowAndIsIdempotent() = runBlocking {
        val name = "test-v2-${UUID.randomUUID()}.db"
        try {
            val file = context.getDatabasePath(name)
            file.parentFile?.mkdirs()
            SQLiteDatabase.openOrCreateDatabase(file, null).use { db ->
                db.execSQL("""
                    CREATE TABLE shopping_items (
                      id TEXT NOT NULL PRIMARY KEY, displayName TEXT NOT NULL, nameKey TEXT NOT NULL DEFAULT '',
                      quantity TEXT, unit TEXT, note TEXT, isPurchased INTEGER NOT NULL DEFAULT 0,
                      sortKey INTEGER NOT NULL DEFAULT 0, createdAt INTEGER, updatedAt INTEGER
                    )
                """.trimIndent())
                db.execSQL("CREATE INDEX index_shopping_items_nameKey ON shopping_items(nameKey)")
                db.execSQL("INSERT INTO shopping_items VALUES ('id1','Картофель','картофель','2,5','кг','для супа',0,8,123,456)")
                db.execSQL("INSERT INTO shopping_items VALUES ('id2',' Картошка ','картошка','1','шт.','куплено',1,16,789,900)")
                db.execSQL("INSERT INTO shopping_items VALUES ('id3','Малоко','малоко',NULL,NULL,NULL,0,32,NULL,400)")
                db.execSQL("INSERT INTO shopping_items VALUES ('id4','МАЛОКО','малоко',NULL,NULL,NULL,1,40,1,2)")
                db.version = 2
            }
            val original = withRoom(name) { database ->
                val migrated = ShoppingListRepository(database).observeItems().first()
                assertEquals(4, migrated.size)
                val potato = migrated[0].productId
                val custom = migrated[2].productId
                assertTrue(potato.orEmpty().startsWith("b"))
                assertTrue(custom.orEmpty().startsWith("user:"))
                assertEquals(listOf(
                    ShoppingItem("id1", "Картофель", "2,5", "кг", "для супа", false, 8, 123, 456, potato, "vegetables"),
                    ShoppingItem("id2", " Картошка ", "1", "шт.", "куплено", true, 16, 789, 900, potato, "vegetables"),
                    ShoppingItem("id3", "Малоко", null, null, null, false, 32, null, 400, custom),
                    ShoppingItem("id4", "МАЛОКО", null, null, null, true, 40, 1, 2, custom),
                ), migrated)
                assertEquals(1, database.userCatalogDao().products().size)
                migrated
            }
            withRoom(name) { database ->
                assertEquals(original, ShoppingListRepository(database).observeItems().first())
                assertEquals(1, database.userCatalogDao().products().size)
                val repository = ShoppingListRepository(database)
                val repeated = repository.addItem("Картошка") as ItemWriteResult.Repeated
                assertEquals("id1", repeated.item.id)
                assertEquals(original, repository.observeItems().first())
            }
        } finally {
            context.deleteDatabase(name)
        }
    }

    @Test
    fun replacingBuiltinSnapshotKeepsCustomIdentityAliasCategoryAndStats() = runBlocking {
        val name = "test-catalog-update-${UUID.randomUUID()}.db"
        try {
            val id = withRoom(name) { database ->
                val repository = ShoppingListRepository(database, clock = { now })
                val item = repository.addSaved("Семейский напиток")
                repository.editItem(item.id, item.displayName, "2", "л", "", CatalogEdits(
                    CategoryChoice.New("Для гостей"), listOf("Гостевой напиток"),
                ))
                requireNotNull(item.productId)
            }
            val updated = BuiltinCatalog.load(context.assets).let { builtin ->
                builtin.copy(version = builtin.version + 1, products = builtin.products + CatalogProduct(
                    "new-stage-test", "drinks", 100, null, mapOf("ru" to "Семейский напиток"),
                    mapOf("ru" to listOf("Гостевой напиток")),
                ))
            }
            repeat(2) {
                withRoom(name) { database ->
                    database.builtinCatalog = lazy { updated }
                    val repository = ShoppingListRepository(database)
                    val catalog = repository.observeCatalog().first()
                    val migrated = repository.observeItems().first().single()
                    assertEquals(id, migrated.productId)
                    assertEquals(id, catalog.resolve("Гостевой напиток"))
                    assertEquals(id, catalog.resolve("Семейский напиток"))
                    assertEquals("Для гостей", catalog.category(migrated.categoryId)?.label)
                    assertEquals("2", migrated.quantity)
                    assertEquals(1L, catalog.preference(id).additions)
                    assertEquals(1, database.userCatalogDao().products().size)
                    assertEquals(1, database.userCatalogDao().aliases().size)
                }
            }
        } finally {
            context.deleteDatabase(name)
        }
    }

    private suspend fun ShoppingListRepository.addSaved(name: String) = (addItem(name) as ItemWriteResult.Saved).item

    private suspend fun ShoppingListRepository.suggestion(query: String) =
        observeCatalog().first().suggest(query, observeItems().first(), now).first()

    private fun inDatabase(test: suspend (ShoppingListDatabase, ShoppingListRepository) -> Unit) = runBlocking {
        val name = "test-catalog-${UUID.randomUUID()}.db"
        try {
            withRoom(name) { test(it, ShoppingListRepository(it, clock = { now })) }
        } finally {
            context.deleteDatabase(name)
        }
    }

    private suspend fun <T> withRoom(name: String, action: suspend (ShoppingListDatabase) -> T): T {
        val database = ShoppingListDatabase.open(context, name)
        try {
            return action(database)
        } finally {
            database.close()
        }
    }
}

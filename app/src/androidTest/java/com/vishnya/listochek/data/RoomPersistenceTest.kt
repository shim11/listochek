package com.vishnya.listochek.data

import android.database.sqlite.SQLiteDatabase
import android.os.Bundle
import android.os.Process
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.vishnya.listochek.data.catalog.CatalogEdits
import com.vishnya.listochek.data.catalog.CategoryChoice
import com.vishnya.listochek.data.local.ShoppingListDatabase
import com.vishnya.listochek.data.input.AdditionMode
import com.vishnya.listochek.data.input.PurchaseMatcher
import com.vishnya.listochek.data.input.SpeechMethod
import com.vishnya.listochek.data.input.VoiceOptions
import com.vishnya.listochek.ui.VoiceSettings
import com.vishnya.listochek.ui.Appearance
import com.vishnya.listochek.ui.AppearanceSettings
import com.vishnya.listochek.ui.ListSize
import com.vishnya.listochek.ui.Palette
import java.io.File
import java.util.UUID
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class RoomPersistenceTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext

    @Test
    fun roomEmitsNewItemAndCanReadItAfterReopen(): Unit = runBlocking {
        val databaseName = "test-room-${UUID.randomUUID()}.db"
        try {
            val savedItem = withRepository(databaseName) { repository ->
                val firstEmission = CompletableDeferred<Unit>()
                val emissions = async {
                    repository.observeItems()
                        .onEach { firstEmission.complete(Unit) }
                        .take(2)
                        .toList()
                }

                withTimeout(10_000) { firstEmission.await() }
                val item = repository.addSavedItem("Яблоки")
                assertEquals(listOf(emptyList(), listOf(item)), withTimeout(10_000) { emissions.await() })
                item
            }

            withRepository(databaseName) { repository ->
                assertEquals(listOf(savedItem), withTimeout(10_000) { repository.observeItems().first() })
            }
        } finally {
            context.deleteDatabase(databaseName)
        }
    }

    @Test
    fun editsPurchaseUndoDeleteUndoAndOrderSurviveReopen(): Unit = runBlocking {
        val databaseName = "test-list-${UUID.randomUUID()}.db"
        try {
            val expected = withRepository(databaseName) { repository ->
                val bread = repository.addSavedItem("Хлеб")
                val milk = repository.addSavedItem("Молоко")
                val tea = repository.addSavedItem("Чай")
                assertNotEquals(bread.id, milk.id)
                assertEquals(bread.id, UUID.fromString(bread.id).toString())

                val conflict = repository.editItem(bread.id, " молоко ", "2", "л", "")
                assertEquals(ItemWriteResult.Duplicate(milk), conflict)
                val editedBread = repository.editItem(bread.id, "Батон", " 0,5 ", " шт. ", " свежий ")
                    as ItemWriteResult.Saved
                assertEquals(
                    bread.copy(
                        displayName = "Батон", quantity = "0,5", unit = "шт.", note = "свежий",
                        updatedAt = editedBread.item.updatedAt,
                        productId = editedBread.item.productId,
                    ),
                    editedBread.item,
                )
                assertTrue(repository.setPurchased(bread.id, true))
                assertTrue(repository.setPurchased(bread.id, false))
                assertTrue(repository.setPurchased(milk.id, true))

                repository.moveItem(tea.id, bread.id)
                val removed = requireNotNull(repository.deleteItem(bread.id))
                assertEquals(editedBread.item.note, removed.item.note)
                assertEquals(ItemWriteResult.Saved(removed.item), repository.restoreItem(removed))
                val final = repository.observeItems().first()
                assertEquals(listOf(bread.id, milk.id, tea.id), final.map { it.id })
                assertEquals(listOf(false, true, false), final.map { it.isPurchased })
                assertEquals(removed.item, final.first())
                final
            }
            withRepository(databaseName) { repository ->
                assertEquals(expected, repository.observeItems().first())
            }
        } finally {
            context.deleteDatabase(databaseName)
        }
    }

    @Test
    fun newestFirstPreservesManualOrderAndSurvivesReopen(): Unit = runBlocking {
        val name = "test-order-${UUID.randomUUID()}.db"
        try {
            val expected = withRepository(name) { repo ->
                val batch = (1..25).map { repo.addSavedItem("Позиция $it") }.reversed()
                assertEquals(batch, repo.observeItems().first())
                assertTrue(repo.moveItem(batch.last().id, batch[1].id))
                val manual = batch.dropLast(1).toMutableList().apply { add(1, batch.last()) }
                val fresh = repo.addSavedItem("Свежий товар")
                assertEquals(listOf(fresh.id) + manual.map { it.id }, repo.observeItems().first().map { it.id })
                val repeated = manual[5]
                assertTrue(repo.addItem(repeated.displayName) is ItemWriteResult.Repeated)
                val ids = listOf(repeated.id, fresh.id) + (manual - repeated).map { it.id }
                assertEquals(ids, repo.observeItems().first().map { it.id })
                repo.editItem(fresh.id, fresh.displayName, "1", "кг", "Важно")
                assertEquals(ids, repo.observeItems().first().map { it.id })
                repo.observeItems().first()
            }
            withRepository(name) { assertEquals(expected, it.observeItems().first()) }
        } finally {
            context.deleteDatabase(name)
        }
    }

    @Test
    fun simultaneousAddsOfSameNameCreateOnlyOneRow(): Unit = runBlocking {
        val databaseName = "test-duplicates-${UUID.randomUUID()}.db"
        try {
            withRepository(databaseName) { repository ->
                try {
                    repository.addItem(" \u00a0 ")
                    error("Blank name was accepted")
                } catch (_: IllegalArgumentException) {
                    assertEquals(emptyList<ShoppingItem>(), repository.observeItems().first())
                }
                val results = listOf("Сладкий перец", "  СЛАДКИЙ  ПЕРЕЦ ", "сладкий\u00a0перец")
                    .map { name -> async { repository.addItem(name) } }
                    .awaitAll()
                val saved = results.filterIsInstance<ItemWriteResult.Saved>().single().item
                assertEquals(
                    listOf(saved, saved),
                    results.filterIsInstance<ItemWriteResult.Repeated>().map { it.item },
                )
                assertEquals(listOf(saved), repository.observeItems().first())
            }
        } finally {
            context.deleteDatabase(databaseName)
        }
    }

    @Test
    fun migrationPreservesOriginalNamesIdsAndInsertionOrder(): Unit = runBlocking {
        val databaseName = "test-v1-${UUID.randomUUID()}.db"
        try {
            val file = context.getDatabasePath(databaseName)
            file.parentFile?.mkdirs()
            SQLiteDatabase.openOrCreateDatabase(file, null).use { db ->
                db.execSQL("CREATE TABLE shopping_items (id TEXT NOT NULL PRIMARY KEY, displayName TEXT NOT NULL)")
                db.execSQL("INSERT INTO shopping_items VALUES ('z', 'Сладкий  перец')")
                db.execSQL("INSERT INTO shopping_items VALUES ('b', 'Хлеб')")
                db.execSQL("INSERT INTO shopping_items VALUES ('a', 'сладкий перец')")
                db.version = 1
            }
            withRepository(databaseName) { repository ->
                val migrated = repository.observeItems().first()
                assertEquals(listOf("z", "b", "a"), migrated.map { it.id })
                assertEquals("Сладкий  перец", migrated.first().displayName)
                assertTrue(migrated.none { it.isPurchased })
                assertNull(migrated.first().createdAt)
                assertEquals(ItemWriteResult.Repeated(migrated.first(), false), repository.addItem("СЛАДКИЙ перец"))
                assertTrue(repository.editItem("a", "сладкий перец", "2", "", "") is ItemWriteResult.Saved)
                val removed = requireNotNull(repository.deleteItem("a"))
                assertEquals(ItemWriteResult.Saved(removed.item), repository.restoreItem(removed))
                val new = repository.addSavedItem("Баклажан")
                assertEquals(listOf(new.id, "z", "b", "a"), repository.observeItems().first().map { it.id })
            }
        } finally {
            context.deleteDatabase(databaseName)
        }
    }

    @Test
    fun verifyAcrossProcesses(): Unit = runBlocking {
        val arguments = InstrumentationRegistry.getArguments()
        val step = arguments.getString("persistenceStep")
        assumeTrue("Requires two separate instrumentation invocations", step == "write" || step == "read")

        val runArgument = requireNotNull(arguments.getString("persistenceRun"))
        val runId = UUID.fromString(runArgument).toString()
        val databaseName = "test-process-$runId.db"
        val marker = "Хлеб $runId"
        val purchasedName = "Соты $runId"
        val newSheetName = "Рулет $runId"
        val deletedProductName = "Крем-суп $runId"
        val settings = AppearanceSettings(context)
        val original = File(context.filesDir, "appearance-$runId.txt")

        if (step == "write") {
            val previous = settings.values.first()
            original.writeText("${previous.palette.key}\n${previous.size.key}")
            settings.select(Palette.Mint)
            settings.select(ListSize.Large)
            val savedItem = withRepository(databaseName) { repository ->
                withTimeout(10_000) {
                    val purchased = repository.addSavedItem(purchasedName)
                    assertTrue(repository.setPurchased(purchased.id, true))
                    assertEquals(purchased.id, repository.clearPurchased().single().item.id)
                    val deletedProduct = repository.addSavedItem(deletedProductName)
                    assertTrue(repository.deleteCatalogProduct(requireNotNull(deletedProduct.productId)))
                    val active = repository.addSavedItem(newSheetName)
                    val cleared = repository.startNewSheet(1) as NewSheetResult.Cleared
                    assertEquals(active.id, cleared.deleted.single().item.id)
                    repository.addSavedItem(marker)
                }
            }
            val status = Bundle()
            status.putString("writtenItemId", savedItem.id)
            status.putInt("writerPid", Process.myPid())
            instrumentation.sendStatus(2, status)
        } else {
            try {
                val writerPid = requireNotNull(arguments.getString("writerPid")).toInt()
                val writtenItemId = requireNotNull(arguments.getString("writtenItemId"))
                assertNotEquals(writerPid, Process.myPid())
                assertEquals(Appearance(Palette.Mint, ListSize.Large), settings.values.first())
                withRepository(databaseName) { repository ->
                    val items = withTimeout(10_000) { repository.observeItems().first() }
                    val saved = items.single()
                    assertEquals(writtenItemId, saved.id)
                    assertEquals(marker, saved.displayName)
                    assertTrue(!saved.isPurchased)
                    val catalog = repository.observeCatalog().first()
                    assertEquals(1L, catalog.preference(requireNotNull(catalog.resolve(purchasedName))).additions)
                    assertEquals(1L, catalog.preference(requireNotNull(catalog.resolve(newSheetName))).additions)
                    assertEquals(null, catalog.resolve(deletedProductName))
                }
            } finally {
                context.deleteDatabase(databaseName)
                val (palette, size) = original.readLines()
                settings.select(Palette.entries.single { it.key == palette })
                settings.select(ListSize.entries.single { it.key == size })
                original.delete()
            }
        }
    }

    @Test
    fun verifyUpgradeFrom030() = verifyUpgrade("0.3.0", "0.3.1")

    @Test
    fun verifyUpgradeFrom031() = verifyUpgrade("0.3.1", "0.3.2")

    @Test
    fun verifyUpgradeFrom032() = verifyUpgrade("0.3.2", "0.3.3")

    @Test
    fun verifyUpgradeFrom033() = verifyUpgrade("0.3.3", "0.3.4")

    @Test
    fun verifyUpgradeFrom034() = verifyUpgrade("0.3.4", "0.4.0", UpgradeAppearance())

    @Test
    fun verifyUpgradeFrom040() = verifyUpgrade("0.4.0", "0.4.1", UpgradeAppearance())

    @Test
    fun verifyUpgradeFrom041() = verifyUpgrade("0.4.1", "0.4.2", UpgradeAppearance())

    @Test
    fun voicePreferencesPersistAcrossProcesses(): Unit = runBlocking {
        val step = InstrumentationRegistry.getArguments().getString("voicePreferencesStep")
        assumeTrue(step == "write" || step == "read")
        val settings = VoiceSettings(context)
        val file = File(context.filesDir, "test-voice-preferences.txt")
        if (step == "write") {
            val old = settings.values.first()
            file.writeText(listOf(old.language, old.addition.name, old.method.name).joinToString("\n"))
            settings.selectLanguage("it-IT")
            settings.select(AdditionMode.Preview)
            settings.select(SpeechMethod.Local)
        } else {
            val (language, mode, method) = file.readLines()
            try {
                assertEquals(VoiceOptions("it-IT", AdditionMode.Preview, SpeechMethod.Local), settings.values.first())
            } finally {
                settings.selectLanguage(language)
                settings.select(AdditionMode.valueOf(mode))
                settings.select(SpeechMethod.valueOf(method))
                file.delete()
            }
        }
    }

    private fun verifyUpgrade(from: String, to: String, appearance: UpgradeAppearance? = null): Unit = runBlocking {
        val arguments = InstrumentationRegistry.getArguments()
        val step = arguments.getString("upgradeStep")
        assumeTrue("Run write on $from, install $to over it, then run read", step == "write" || step == "read")
        val runId = UUID.fromString(requireNotNull(arguments.getString("upgradeRun"))).toString()
        val databaseName = "test-upgrade-$runId.db"
        val expected = File(context.filesDir, "test-upgrade-$runId.txt")
        val version = context.packageManager.getPackageInfo(context.packageName, 0).versionName
        val customItem = "Семейский напиток"
        val alias = "Гостевой напиток"
        try {
            if (step == "write") appearance?.prepare(runId)
            withRepository(databaseName) { repository ->
                if (step == "write") {
                    assertEquals(from, version)
                    val item = repository.addSavedItem(customItem)
                    assertTrue(repository.editItem(item.id, customItem, "2", "л", "для гостей",
                        CatalogEdits(CategoryChoice.New("Для гостей"), listOf(alias))) is ItemWriteResult.Saved)
                    assertTrue(repository.setPurchased(item.id, true))
                    assertTrue(repository.addItem(alias) is ItemWriteResult.Repeated)
                    assertTrue(repository.setPurchased(item.id, true))
                    repository.addSavedItem("Котедж")
                    if (from == "0.4.1") {
                        val butter = repository.addSavedItem("Масло")
                        repository.editItem(butter.id, "Масло", "1", "пач.", "из старой версии",
                            CatalogEdits(addedAliases = listOf("Мазло")))
                    }
                } else {
                    assertEquals(to, version)
                }
                val items = repository.observeItems().first()
                val catalog = repository.observeCatalog().first()
                val item = items.single { it.displayName == customItem }
                val id = requireNotNull(item.productId)
                val preference = catalog.preference(id)
                assertEquals(id, catalog.resolve(alias))
                assertEquals("Для гостей", catalog.category(item.categoryId)?.label)
                assertEquals(2L, preference.additions)
                val snapshot = (listOf(items, catalog.aliases(id), catalog.category(item.categoryId), preference) +
                    listOfNotNull(appearance?.snapshot())).joinToString("\n")
                if (step == "write") expected.writeText(snapshot)
                else {
                    assertEquals(expected.readText(), snapshot)
                    if (from == "0.4.1") {
                        val matcher = PurchaseMatcher(catalog, "ru-RU")
                        assertEquals("Масло", matcher.analyze("пачку масла").single().name)
                        assertEquals("Масло", matcher.analyze("пачку Мазло").single().name)
                        assertEquals(items.single { it.displayName == "Масло" }.productId, catalog.resolve("Мазло"))
                    }
                }
            }
        } finally {
            if (step == "read") {
                context.deleteDatabase(databaseName)
                expected.delete()
                appearance?.restore(runId)
            }
        }
    }

    // Older installed APKs cannot load AppearanceSettings. Only the 0.3.4 fixture uses it.
    private inner class UpgradeAppearance {
        private fun file(runId: String) = File(context.filesDir, "test-upgrade-$runId-appearance.txt")

        suspend fun prepare(runId: String) {
            val settings = AppearanceSettings(context)
            val original = settings.values.first()
            file(runId).writeText(listOf(original.palette.name, original.size.name).joinToString("\n"))
            settings.select(Palette.Dark)
            settings.select(ListSize.Largest)
        }

        suspend fun snapshot(): String = AppearanceSettings(context).values.first().toString()

        suspend fun restore(runId: String) {
            val file = file(runId)
            if (!file.exists()) return
            val (palette, size) = file.readLines()
            val settings = AppearanceSettings(context)
            settings.select(Palette.valueOf(palette))
            settings.select(ListSize.valueOf(size))
            file.delete()
        }
    }

    private suspend fun <T> withRepository(
        databaseName: String,
        action: suspend (ShoppingListRepository) -> T,
    ): T {
        val database = ShoppingListDatabase.open(context, databaseName)
        try {
            val repository = ShoppingListRepository(database)
            return action(repository)
        } finally {
            database.close()
        }
    }
}

private suspend fun ShoppingListRepository.addSavedItem(name: String): ShoppingItem =
    (addItem(name) as ItemWriteResult.Saved).item

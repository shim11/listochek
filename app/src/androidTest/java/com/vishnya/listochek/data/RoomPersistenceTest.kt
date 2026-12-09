package com.vishnya.listochek.data

import android.database.sqlite.SQLiteDatabase
import android.os.Bundle
import android.os.Process
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.vishnya.listochek.data.local.ShoppingListDatabase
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
                    ),
                    editedBread.item,
                )
                assertTrue(repository.setPurchased(bread.id, true))
                assertTrue(repository.setPurchased(bread.id, false))
                assertTrue(repository.setPurchased(milk.id, true))
                assertEquals(
                    milk.id,
                    (repository.addItem("МОЛОКО") as ItemWriteResult.Duplicate).item.id,
                )

                repository.moveItem(tea.id, bread.id)
                val removed = requireNotNull(repository.deleteItem(bread.id))
                assertEquals(editedBread.item.note, removed.item.note)
                assertEquals(ItemWriteResult.Saved(removed.item), repository.restoreItem(removed))
                val final = repository.observeItems().first()
                assertEquals(listOf(tea.id, milk.id, bread.id), final.map { it.id })
                assertEquals(listOf(false, true, false), final.map { it.isPurchased })
                assertEquals(removed.item, final.last())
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
                    results.filterIsInstance<ItemWriteResult.Duplicate>().map { it.item },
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
                assertEquals(ItemWriteResult.Duplicate(migrated.first()), repository.addItem("СЛАДКИЙ перец"))
                assertTrue(repository.editItem("a", "сладкий перец", "2", "", "") is ItemWriteResult.Saved)
                val removed = requireNotNull(repository.deleteItem("a"))
                assertEquals(ItemWriteResult.Saved(removed.item), repository.restoreItem(removed))
                val new = repository.addSavedItem("Баклажан")
                assertEquals(listOf("z", "b", "a", new.id), repository.observeItems().first().map { it.id })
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

        if (step == "write") {
            val savedItem = withRepository(databaseName) { repository ->
                withTimeout(10_000) { repository.addSavedItem(marker) }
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
                withRepository(databaseName) { repository ->
                    val items = withTimeout(10_000) { repository.observeItems().first() }
                    val saved = items.single()
                    assertEquals(writtenItemId, saved.id)
                    assertEquals(marker, saved.displayName)
                    assertTrue(!saved.isPurchased)
                }
            } finally {
                context.deleteDatabase(databaseName)
            }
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

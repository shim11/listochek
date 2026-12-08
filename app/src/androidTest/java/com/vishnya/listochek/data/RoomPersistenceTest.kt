package com.vishnya.listochek.data

import android.os.Bundle
import android.os.Process
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.vishnya.listochek.data.local.ShoppingListDatabase
import java.util.UUID
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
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
                val item = repository.addItem("Яблоки")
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
                withTimeout(10_000) { repository.addItem(marker) }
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
                    assertEquals(listOf(ShoppingItem(writtenItemId, marker)), items)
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
            val repository = ShoppingListRepository(database.shoppingItemDao())
            return action(repository)
        } finally {
            database.close()
        }
    }
}

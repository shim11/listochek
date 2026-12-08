package com.vishnya.listochek.data

import com.vishnya.listochek.data.local.ShoppingItemDao
import com.vishnya.listochek.data.local.ShoppingItemEntity
import java.util.UUID
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class ShoppingListRepositoryTest {
    private val dao = FakeShoppingItemDao()
    private val repository = ShoppingListRepository(dao)

    @Test
    fun addItemUpdatesActiveFlowWithStoredId() = runBlocking {
        val emissions = async(start = CoroutineStart.UNDISPATCHED) {
            repository.observeItems().take(2).toList()
        }

        val item = repository.addItem("  Молоко  ")
        val observedItems = withTimeout(5_000) { emissions.await() }

        assertEquals("Молоко", item.displayName)
        assertEquals(item.id, UUID.fromString(item.id).toString())
        assertEquals(listOf(emptyList(), listOf(item)), observedItems)
    }

    @Test
    fun separatelyCreatedItemsReceiveDifferentIds() = runBlocking {
        val first = repository.addItem("Чай")
        val second = repository.addItem("Хлеб")

        assertNotEquals(first.id, second.id)
        assertEquals(setOf(first, second), repository.observeItems().first().toSet())
    }

    @Test
    fun blankNameDoesNotWriteToStorage() {
        assertThrows(IllegalArgumentException::class.java) {
            runBlocking { repository.addItem(" \t ") }
        }
        assertTrue(dao.rows.value.isEmpty())
    }

    private class FakeShoppingItemDao : ShoppingItemDao {
        val rows = MutableStateFlow<List<ShoppingItemEntity>>(emptyList())

        override fun observeAll(): Flow<List<ShoppingItemEntity>> {
            return rows
        }

        override suspend fun insert(item: ShoppingItemEntity) {
            rows.value = rows.value + item
        }
    }
}

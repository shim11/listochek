package com.vishnya.listochek.data

import com.vishnya.listochek.data.local.ShoppingItemDao
import com.vishnya.listochek.data.local.ShoppingItemEntity
import java.util.UUID
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

internal class ShoppingListRepository(private val shoppingItemDao: ShoppingItemDao) {
    fun observeItems(): Flow<List<ShoppingItem>> {
        return shoppingItemDao.observeAll().map { rows ->
            rows.map { row -> ShoppingItem(row.id, row.displayName) }
        }
    }

    suspend fun addItem(displayName: String): ShoppingItem {
        val name = displayName.trim()
        require(name.isNotEmpty()) { "Shopping item name is required" }

        // Создаём ID до записи. При переименовании или синхронизации он останется прежним.
        val item = ShoppingItem(UUID.randomUUID().toString(), name)
        shoppingItemDao.insert(ShoppingItemEntity(item.id, item.displayName))
        return item
    }
}

package com.vishnya.listochek.data

import androidx.room.withTransaction
import com.vishnya.listochek.data.local.ShoppingItemEntity
import com.vishnya.listochek.data.local.ShoppingListDatabase
import java.util.UUID
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

internal sealed interface ItemWriteResult {
    data class Saved(val item: ShoppingItem) : ItemWriteResult
    data class Duplicate(val item: ShoppingItem) : ItemWriteResult
    data object Missing : ItemWriteResult
}

internal data class DeletedShoppingItem(val item: ShoppingItem, val existingNamesakes: Set<String>)

internal class ShoppingListRepository(private val database: ShoppingListDatabase) {
    private val dao = database.shoppingItemDao()

    fun observeItems(): Flow<List<ShoppingItem>> = dao.observeAll().map { rows ->
        rows.map(ShoppingItemEntity::toItem)
    }

    suspend fun addItem(displayName: String): ItemWriteResult {
        val name = cleanItemName(displayName)
        require(name.isNotEmpty())
        val key = itemNameKey(name)
        return database.withTransaction {
            dao.findDuplicate(key)?.let { return@withTransaction ItemWriteResult.Duplicate(it.toItem()) }
            val now = System.currentTimeMillis()
            val row = ShoppingItemEntity(
                id = UUID.randomUUID().toString(),
                displayName = name,
                nameKey = key,
                quantity = null,
                unit = null,
                note = null,
                isPurchased = false,
                sortKey = (dao.lastSortKey() ?: 0) + 1,
                createdAt = now,
                updatedAt = now,
            )
            dao.insert(row)
            ItemWriteResult.Saved(row.toItem())
        }
    }

    suspend fun editItem(
        id: String,
        displayName: String,
        quantity: String,
        unit: String,
        note: String,
    ): ItemWriteResult {
        val name = cleanItemName(displayName)
        require(name.isNotEmpty())
        val key = itemNameKey(name)
        return database.withTransaction {
            val current = dao.findById(id) ?: return@withTransaction ItemWriteResult.Missing
            // Сохраняем старые строки версии 1, даже если в них уже были одинаковые названия.
            if (key != current.nameKey) {
                dao.findDuplicate(key)?.let {
                    return@withTransaction ItemWriteResult.Duplicate(it.toItem())
                }
            }
            val edited = current.copy(
                displayName = name,
                nameKey = key,
                quantity = quantity.trim().ifEmpty { null },
                unit = unit.trim().ifEmpty { null },
                note = note.trim().ifEmpty { null },
                updatedAt = System.currentTimeMillis(),
            )
            dao.update(edited)
            ItemWriteResult.Saved(edited.toItem())
        }
    }

    suspend fun setPurchased(id: String, purchased: Boolean): Boolean {
        return dao.setPurchased(id, purchased, System.currentTimeMillis()) != 0
    }

    suspend fun deleteItem(id: String): DeletedShoppingItem? = database.withTransaction {
        val current = dao.findById(id) ?: return@withTransaction null
        dao.delete(id)
        val existingNamesakes = dao.findItemsWithName(current.nameKey).map { it.id }.toSet()
        DeletedShoppingItem(current.toItem(), existingNamesakes)
    }

    suspend fun restoreItem(deleted: DeletedShoppingItem): ItemWriteResult = database.withTransaction {
        val item = deleted.item
        val key = itemNameKey(item.displayName)
        // Отмена может вернуть дубль, унаследованный из версии 1, но не создаёт новое совпадение.
        val duplicate = dao.findItemsWithName(key).firstOrNull { it.id !in deleted.existingNamesakes }
        if (duplicate != null) return@withTransaction ItemWriteResult.Duplicate(duplicate.toItem())
        // За время до отмены освободившийся номер мог занять новый товар.
        if (dao.hasSortKey(item.sortKey)) dao.shiftSortKeys(item.sortKey)
        dao.insert(
            ShoppingItemEntity(
                id = item.id,
                displayName = item.displayName,
                nameKey = key,
                quantity = item.quantity,
                unit = item.unit,
                note = item.note,
                isPurchased = item.isPurchased,
                sortKey = item.sortKey,
                createdAt = item.createdAt,
                updatedAt = item.updatedAt,
            ),
        )
        ItemWriteResult.Saved(item)
    }

    suspend fun moveItem(id: String, targetId: String): Boolean = database.withTransaction {
        val active = dao.activeItems()
        val from = active.indexOfFirst { it.id == id }
        val to = active.indexOfFirst { it.id == targetId }
        if (from < 0 || to < 0 || from == to) return@withTransaction false

        // Меняем порядок только среди активных строк. Купленные сохраняют свои позиции.
        val reordered = active.toMutableList()
        reordered.add(to, reordered.removeAt(from))
        for (index in minOf(from, to)..maxOf(from, to)) {
            dao.setSortKey(reordered[index].id, active[index].sortKey)
        }
        true
    }
}

private fun ShoppingItemEntity.toItem() = ShoppingItem(
    id, displayName, quantity, unit, note, isPurchased, sortKey, createdAt, updatedAt,
)

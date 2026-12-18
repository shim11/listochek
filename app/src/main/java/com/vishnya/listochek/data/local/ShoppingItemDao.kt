package com.vishnya.listochek.data.local

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.Query
import androidx.room.Update
import kotlinx.coroutines.flow.Flow

@Dao
internal interface ShoppingItemDao {
    @Query("SELECT * FROM shopping_items ORDER BY sortKey, rowid")
    fun observeAll(): Flow<List<ShoppingItemEntity>>

    @Insert
    suspend fun insert(item: ShoppingItemEntity)

    @Update
    suspend fun update(item: ShoppingItemEntity)

    @Query("SELECT * FROM shopping_items WHERE id = :id")
    suspend fun findById(id: String): ShoppingItemEntity?

    @Query("SELECT * FROM shopping_items WHERE productId = :productId")
    suspend fun itemsForProduct(productId: String): List<ShoppingItemEntity>

    @Query("SELECT * FROM shopping_items WHERE :purchasedOnly = 0 OR isPurchased = 1 ORDER BY sortKey, rowid")
    suspend fun itemsToClear(purchasedOnly: Boolean): List<ShoppingItemEntity>

    @Query("""
        SELECT * FROM shopping_items
        WHERE sourceSetId IS :sourceSetId AND
        (productId = :productId OR (nameKey = :nameKey AND (productId IS NULL OR :productId IS NULL)))
        ORDER BY isPurchased, sortKey, rowid
    """)
    suspend fun matchingItems(productId: String?, nameKey: String, sourceSetId: String? = null): List<ShoppingItemEntity>

    @Query("SELECT * FROM shopping_items WHERE productId IS NULL ORDER BY sortKey, rowid")
    suspend fun unlinkedItems(): List<ShoppingItemEntity>

    @Query("SELECT * FROM shopping_items WHERE isPurchased = 0 ORDER BY sortKey, rowid LIMIT 1")
    suspend fun firstActiveItem(): ShoppingItemEntity?

    @Query("SELECT MIN(sortKey) FROM shopping_items")
    suspend fun firstSortKey(): Long?

    @Query("SELECT EXISTS(SELECT 1 FROM shopping_items WHERE sortKey = :sortKey)")
    suspend fun hasSortKey(sortKey: Long): Boolean

    @Query("UPDATE shopping_items SET sortKey = sortKey + 1 WHERE sortKey >= :firstKey")
    suspend fun shiftSortKeys(firstKey: Long)

    @Query("""
        SELECT * FROM shopping_items WHERE isPurchased = 0 ORDER BY sortKey, rowid
    """)
    suspend fun activeItems(): List<ShoppingItemEntity>

    @Query("UPDATE shopping_items SET sortKey = :sortKey WHERE id = :id")
    suspend fun setSortKey(id: String, sortKey: Long)

    @Query("UPDATE shopping_items SET currentPurchaseHistoryId = NULL WHERE currentPurchaseHistoryId = :id")
    suspend fun unlinkPurchase(id: String)

    @Query("""
        UPDATE shopping_items SET currentPurchaseHistoryId = NULL
        WHERE currentPurchaseHistoryId IN (
            SELECT id FROM purchase_history WHERE purchasedAt >= :start AND purchasedAt < :end
        )
    """)
    suspend fun unlinkPurchases(start: Long, end: Long)

    @Query("DELETE FROM shopping_items WHERE id = :id")
    suspend fun delete(id: String)

    @Query("DELETE FROM shopping_items WHERE productId = :productId")
    suspend fun deleteForProduct(productId: String)

    @Query("DELETE FROM shopping_items WHERE :purchasedOnly = 0 OR isPurchased = 1")
    suspend fun clearItems(purchasedOnly: Boolean)
}

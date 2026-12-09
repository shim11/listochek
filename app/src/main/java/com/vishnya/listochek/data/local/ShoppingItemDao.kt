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

    @Query("""
        SELECT * FROM shopping_items WHERE nameKey = :nameKey
        ORDER BY isPurchased, sortKey, rowid LIMIT 1
    """)
    suspend fun findDuplicate(nameKey: String): ShoppingItemEntity?

    @Query("SELECT * FROM shopping_items WHERE nameKey = :nameKey ORDER BY isPurchased, sortKey, rowid")
    suspend fun findItemsWithName(nameKey: String): List<ShoppingItemEntity>

    @Query("SELECT MAX(sortKey) FROM shopping_items")
    suspend fun lastSortKey(): Long?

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

    @Query("""
        UPDATE shopping_items SET isPurchased = :purchased, updatedAt = :time
        WHERE id = :id AND isPurchased != :purchased
    """)
    suspend fun setPurchased(id: String, purchased: Boolean, time: Long): Int

    @Query("DELETE FROM shopping_items WHERE id = :id")
    suspend fun delete(id: String)
}

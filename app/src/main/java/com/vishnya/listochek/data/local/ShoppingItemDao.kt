package com.vishnya.listochek.data.local

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.Query
import kotlinx.coroutines.flow.Flow

@Dao
internal interface ShoppingItemDao {
    @Query("SELECT * FROM shopping_items ORDER BY id")
    fun observeAll(): Flow<List<ShoppingItemEntity>>

    @Insert
    suspend fun insert(item: ShoppingItemEntity)
}

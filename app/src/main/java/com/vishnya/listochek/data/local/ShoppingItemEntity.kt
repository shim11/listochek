package com.vishnya.listochek.data.local

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

@Entity(tableName = "shopping_items", indices = [Index("nameKey")])
internal data class ShoppingItemEntity(
    @PrimaryKey val id: String,
    val displayName: String,
    @ColumnInfo(defaultValue = "''") val nameKey: String,
    val quantity: String?,
    val unit: String?,
    val note: String?,
    @ColumnInfo(defaultValue = "0") val isPurchased: Boolean,
    @ColumnInfo(defaultValue = "0") val sortKey: Long,
    val createdAt: Long?,
    val updatedAt: Long?,
)

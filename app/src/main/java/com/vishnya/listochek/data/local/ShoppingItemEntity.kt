package com.vishnya.listochek.data.local

import androidx.room.Entity
import androidx.room.PrimaryKey

@Entity(tableName = "shopping_items")
internal data class ShoppingItemEntity(
    @PrimaryKey val id: String,
    val displayName: String,
)

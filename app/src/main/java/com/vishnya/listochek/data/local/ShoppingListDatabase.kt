package com.vishnya.listochek.data.local

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase

@Database(entities = [ShoppingItemEntity::class], version = 1, exportSchema = true)
internal abstract class ShoppingListDatabase : RoomDatabase() {
    abstract fun shoppingItemDao(): ShoppingItemDao

    companion object {
        fun open(context: Context, name: String = "listochek.db"): ShoppingListDatabase {
            return Room.databaseBuilder(context.applicationContext, ShoppingListDatabase::class.java, name)
                .build()
        }
    }
}

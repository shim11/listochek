package com.vishnya.listochek.data.local

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import com.vishnya.listochek.data.itemNameKey

@Database(entities = [ShoppingItemEntity::class], version = 2, exportSchema = true)
internal abstract class ShoppingListDatabase : RoomDatabase() {
    abstract fun shoppingItemDao(): ShoppingItemDao

    companion object {
        fun open(context: Context, name: String = "listochek.db"): ShoppingListDatabase {
            return Room.databaseBuilder(context.applicationContext, ShoppingListDatabase::class.java, name)
                .addMigrations(migration1To2)
                .build()
        }

        private val migration1To2 = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE shopping_items ADD COLUMN nameKey TEXT NOT NULL DEFAULT ''")
                db.execSQL("ALTER TABLE shopping_items ADD COLUMN quantity TEXT")
                db.execSQL("ALTER TABLE shopping_items ADD COLUMN unit TEXT")
                db.execSQL("ALTER TABLE shopping_items ADD COLUMN note TEXT")
                db.execSQL("ALTER TABLE shopping_items ADD COLUMN isPurchased INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE shopping_items ADD COLUMN sortKey INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE shopping_items ADD COLUMN createdAt INTEGER")
                db.execSQL("ALTER TABLE shopping_items ADD COLUMN updatedAt INTEGER")
                // rowid восстанавливает порядок добавления. В первой версии даты не записывались.
                db.execSQL("UPDATE shopping_items SET sortKey = rowid")
                db.query("SELECT id, displayName FROM shopping_items").use { cursor ->
                    while (cursor.moveToNext()) {
                        db.execSQL(
                            "UPDATE shopping_items SET nameKey = ? WHERE id = ?",
                            arrayOf(itemNameKey(cursor.getString(1)), cursor.getString(0)),
                        )
                    }
                }
                db.execSQL("CREATE INDEX index_shopping_items_nameKey ON shopping_items (nameKey)")
            }
        }
    }
}

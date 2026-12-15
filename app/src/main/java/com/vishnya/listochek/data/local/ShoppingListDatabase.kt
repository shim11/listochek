package com.vishnya.listochek.data.local

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import com.vishnya.listochek.data.catalog.BuiltinCatalog
import com.vishnya.listochek.data.itemNameKey

@Database(
    entities = [
        ShoppingItemEntity::class, UserProduct::class, UserCategory::class,
        UserAlias::class, ProductPreference::class, VoiceCorrection::class,
    ],
    version = 4,
    exportSchema = true,
)
internal abstract class ShoppingListDatabase : RoomDatabase() {
    abstract fun shoppingItemDao(): ShoppingItemDao
    abstract fun userCatalogDao(): UserCatalogDao
    abstract fun voiceCorrectionDao(): VoiceCorrectionDao
    internal lateinit var builtinCatalog: Lazy<BuiltinCatalog>

    companion object {
        fun open(context: Context, name: String = "listochek.db"): ShoppingListDatabase {
            return Room.databaseBuilder(context.applicationContext, ShoppingListDatabase::class.java, name)
                .addMigrations(migration1To2, migration2To3, migration3To4)
                .build()
                .apply { builtinCatalog = lazy { BuiltinCatalog.load(context.applicationContext.assets) } }
        }

        private val migration3To4 = object : Migration(3, 4) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("""
                    CREATE TABLE voice_corrections (
                        language TEXT NOT NULL, spellingKey TEXT NOT NULL, spelling TEXT NOT NULL,
                        productId TEXT NOT NULL, updatedAt INTEGER NOT NULL, revision TEXT NOT NULL,
                        PRIMARY KEY (language, spellingKey)
                    )
                """.trimIndent())
                db.execSQL("CREATE INDEX index_voice_corrections_productId ON voice_corrections (productId)")
            }
        }

        private val migration2To3 = object : Migration(2, 3) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE shopping_items ADD COLUMN productId TEXT")
                db.execSQL("ALTER TABLE shopping_items ADD COLUMN categoryId TEXT NOT NULL DEFAULT 'other'")
                db.execSQL("CREATE INDEX index_shopping_items_productId ON shopping_items (productId)")
                db.execSQL("CREATE TABLE user_products (id TEXT NOT NULL PRIMARY KEY, name TEXT NOT NULL)")
                db.execSQL("""
                    CREATE TABLE user_categories (id TEXT NOT NULL PRIMARY KEY, name TEXT NOT NULL, nameKey TEXT NOT NULL)
                """.trimIndent())
                db.execSQL("CREATE UNIQUE INDEX index_user_categories_nameKey ON user_categories (nameKey)")
                db.execSQL("""
                    CREATE TABLE user_aliases (nameKey TEXT NOT NULL PRIMARY KEY, productId TEXT NOT NULL, name TEXT NOT NULL)
                """.trimIndent())
                db.execSQL("""
                    CREATE TABLE product_preferences (
                        productId TEXT NOT NULL PRIMARY KEY, preferredName TEXT, categoryId TEXT,
                        additions INTEGER NOT NULL, lastAddedAt INTEGER
                    )
                """.trimIndent())
            }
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

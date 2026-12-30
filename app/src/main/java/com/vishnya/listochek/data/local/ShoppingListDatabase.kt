package com.vishnya.listochek.data.local

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import com.vishnya.listochek.data.catalog.BuiltinCatalog
import com.vishnya.listochek.data.itemNameKey
import com.vishnya.listochek.data.sync.Pending
import com.vishnya.listochek.data.sync.Profile
import com.vishnya.listochek.data.sync.Scope
import com.vishnya.listochek.data.sync.SyncStore

@Database(
    entities = [
        ShoppingItemEntity::class, UserProduct::class, UserCategory::class,
        UserAlias::class, ProductPreference::class, VoiceCorrection::class,
        ProductSet::class, ProductSetItem::class, ProductSetAlias::class, PurchaseHistoryEntity::class,
        Profile::class, Pending::class, com.vishnya.listochek.data.sync.CatalogRedirect::class,
        com.vishnya.listochek.data.sync.PrivateProduct::class,
    ],
    version = 11,
    exportSchema = true,
)
internal abstract class ShoppingListDatabase : RoomDatabase() {
    abstract fun shoppingItemDao(): ShoppingItemDao
    abstract fun syncStore(): SyncStore
    abstract fun userCatalogDao(): UserCatalogDao
    abstract fun voiceCorrectionDao(): VoiceCorrectionDao
    abstract fun productSetDao(): ProductSetDao
    abstract fun purchaseHistoryDao(): PurchaseHistoryDao
    internal lateinit var builtinCatalog: Lazy<BuiltinCatalog>
    internal var syncScope: () -> Scope? = { null }

    companion object {
        fun open(context: Context, name: String = "listochek.db"): ShoppingListDatabase {
            return Room.databaseBuilder(context.applicationContext, ShoppingListDatabase::class.java, name)
                .addMigrations(migration1To2, migration2To3, migration3To4, migration4To5, migration5To6, migration6To7, migration7To8, migration8To9, migration9To10, migration10To11)
                .build()
                .apply { builtinCatalog = lazy { BuiltinCatalog.load(context.applicationContext.assets) } }
        }

        internal val migration10To11 = object : Migration(10, 11) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("DROP INDEX index_product_set_aliases_nameKey")
                db.execSQL("CREATE INDEX index_product_set_aliases_nameKey ON product_set_aliases(nameKey)")
                db.execSQL("ALTER TABLE sync_profile ADD COLUMN setCursor INTEGER NOT NULL DEFAULT -1")
                for (field in listOf("setSequence", "setTarget", "setsImported", "setNotice")) {
                    db.execSQL("ALTER TABLE sync_profile ADD COLUMN $field INTEGER NOT NULL DEFAULT 0")
                }
            }
        }

        internal val migration9To10 = object : Migration(9, 10) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("CREATE TABLE aliases_v10 (nameKey TEXT NOT NULL, productId TEXT NOT NULL, name TEXT NOT NULL, PRIMARY KEY(nameKey, productId))")
                db.execSQL("INSERT INTO aliases_v10 SELECT nameKey, productId, name FROM user_aliases")
                db.execSQL("DROP TABLE user_aliases")
                db.execSQL("ALTER TABLE aliases_v10 RENAME TO user_aliases")
                db.execSQL("CREATE TABLE catalog_private (id TEXT NOT NULL PRIMARY KEY)")
                db.execSQL("CREATE TABLE catalog_redirects (source TEXT NOT NULL, target TEXT NOT NULL, slot INTEGER NOT NULL, PRIMARY KEY(slot, source))")
                db.execSQL("ALTER TABLE sync_profile ADD COLUMN catalogCursor INTEGER NOT NULL DEFAULT -1")
                db.execSQL("ALTER TABLE sync_profile ADD COLUMN catalogSequence INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE sync_profile ADD COLUMN catalogTarget INTEGER NOT NULL DEFAULT 0")
            }
        }

        internal val migration8To9 = object : Migration(8, 9) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE sync_outbox ADD COLUMN slot INTEGER NOT NULL DEFAULT 1")
            }
        }

        internal val migration7To8 = object : Migration(7, 8) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE sync_profile ADD COLUMN sequence INTEGER NOT NULL DEFAULT 0")
            }
        }

        internal val migration6To7 = object : Migration(6, 7) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("""
                    CREATE TABLE sync_profile (
                        uid TEXT NOT NULL, familyId TEXT NOT NULL, membershipId TEXT NOT NULL,
                        importId TEXT NOT NULL, revision INTEGER NOT NULL, ready INTEGER NOT NULL,
                        slot INTEGER NOT NULL PRIMARY KEY
                    )
                """.trimIndent())
                db.execSQL("""
                    CREATE TABLE sync_outbox (
                        operationId TEXT NOT NULL PRIMARY KEY, uid TEXT NOT NULL, familyId TEXT NOT NULL,
                        membershipId TEXT NOT NULL, payload TEXT NOT NULL, attempts INTEGER NOT NULL,
                        retryAt INTEGER NOT NULL, lease TEXT, leaseUntil INTEGER NOT NULL, failure TEXT
                    )
                """.trimIndent())
            }
        }

        internal val migration5To6 = object : Migration(5, 6) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE shopping_items ADD COLUMN currentPurchaseHistoryId TEXT")
                db.execSQL("CREATE INDEX index_shopping_items_currentPurchaseHistoryId ON shopping_items (currentPurchaseHistoryId)")
                db.execSQL("""
                    CREATE TABLE purchase_history (
                        id TEXT NOT NULL PRIMARY KEY, shoppingItemId TEXT NOT NULL, productId TEXT,
                        displayName TEXT NOT NULL, nameKey TEXT NOT NULL, groupKey TEXT NOT NULL,
                        quantity TEXT, unit TEXT, note TEXT, categoryId TEXT NOT NULL, categoryName TEXT,
                        sourceSetId TEXT, sourceSetName TEXT, sourceIngredientId TEXT,
                        purchasedAt INTEGER NOT NULL, storeId TEXT, purchasedBy TEXT,
                        createdAt INTEGER NOT NULL, updatedAt INTEGER NOT NULL
                    )
                """.trimIndent())
                db.execSQL("CREATE INDEX index_purchase_history_purchasedAt_id ON purchase_history (purchasedAt, id)")
                db.execSQL("CREATE INDEX index_purchase_history_productId ON purchase_history (productId)")
                db.execSQL("CREATE INDEX index_purchase_history_groupKey_purchasedAt_id ON purchase_history (groupKey, purchasedAt, id)")
            }
        }

        internal val migration4To5 = object : Migration(4, 5) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE shopping_items ADD COLUMN sourceSetId TEXT")
                db.execSQL("ALTER TABLE shopping_items ADD COLUMN sourceSetName TEXT")
                db.execSQL("ALTER TABLE shopping_items ADD COLUMN sourceIngredientId TEXT")
                db.execSQL("ALTER TABLE voice_corrections ADD COLUMN isSet INTEGER NOT NULL DEFAULT 0")
                db.execSQL("""
                    CREATE TABLE product_sets (
                        id TEXT NOT NULL PRIMARY KEY, name TEXT NOT NULL, nameKey TEXT NOT NULL,
                        createdAt INTEGER NOT NULL, updatedAt INTEGER NOT NULL
                    )
                """.trimIndent())
                db.execSQL("CREATE UNIQUE INDEX index_product_sets_nameKey ON product_sets (nameKey)")
                db.execSQL("""
                    CREATE TABLE product_set_items (
                        id TEXT NOT NULL PRIMARY KEY, setId TEXT NOT NULL, productId TEXT NOT NULL,
                        name TEXT NOT NULL, quantity TEXT, unit TEXT, note TEXT, position INTEGER NOT NULL,
                        FOREIGN KEY (setId) REFERENCES product_sets (id) ON DELETE CASCADE
                    )
                """.trimIndent())
                db.execSQL("CREATE INDEX index_product_set_items_setId ON product_set_items (setId)")
                db.execSQL("CREATE INDEX index_product_set_items_productId ON product_set_items (productId)")
                db.execSQL("""
                    CREATE TABLE product_set_aliases (
                        id TEXT NOT NULL PRIMARY KEY, setId TEXT NOT NULL, name TEXT NOT NULL, nameKey TEXT NOT NULL,
                        FOREIGN KEY (setId) REFERENCES product_sets (id) ON DELETE CASCADE
                    )
                """.trimIndent())
                db.execSQL("CREATE INDEX index_product_set_aliases_setId ON product_set_aliases (setId)")
                db.execSQL("CREATE UNIQUE INDEX index_product_set_aliases_nameKey ON product_set_aliases (nameKey)")
            }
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

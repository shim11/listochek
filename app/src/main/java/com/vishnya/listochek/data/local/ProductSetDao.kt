package com.vishnya.listochek.data.local

import androidx.room.Dao
import androidx.room.Embedded
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.Insert
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Relation
import androidx.room.Transaction
import androidx.room.Upsert
import kotlinx.coroutines.flow.Flow

@Entity(tableName = "product_sets", indices = [Index("nameKey", unique = true)])
internal data class ProductSet(
    @PrimaryKey val id: String,
    val name: String,
    val nameKey: String,
    val createdAt: Long,
    val updatedAt: Long,
)

@Entity(
    tableName = "product_set_items",
    foreignKeys = [ForeignKey(
        entity = ProductSet::class, parentColumns = ["id"], childColumns = ["setId"],
        onDelete = ForeignKey.CASCADE,
    )],
    indices = [Index("setId"), Index("productId")],
)
internal data class ProductSetItem(
    @PrimaryKey val id: String,
    val setId: String,
    val productId: String,
    val name: String,
    val quantity: String?,
    val unit: String?,
    val note: String?,
    val position: Int,
)

@Entity(
    tableName = "product_set_aliases",
    foreignKeys = [ForeignKey(
        entity = ProductSet::class, parentColumns = ["id"], childColumns = ["setId"],
        onDelete = ForeignKey.CASCADE,
    )],
    indices = [Index("setId"), Index("nameKey", unique = true)],
)
internal data class ProductSetAlias(
    @PrimaryKey val id: String,
    val setId: String,
    val name: String,
    val nameKey: String,
)

internal data class ProductSetTemplate(
    @Embedded val set: ProductSet,
    @Relation(parentColumn = "id", entityColumn = "setId") val items: List<ProductSetItem>,
    @Relation(parentColumn = "id", entityColumn = "setId") val aliases: List<ProductSetAlias>,
) {
    val ingredients get() = items.sortedBy { it.position }
}

@Dao
internal interface ProductSetDao {
    @Transaction
    @Query("SELECT * FROM product_sets ORDER BY nameKey")
    fun observeAll(): Flow<List<ProductSetTemplate>>

    @Transaction
    @Query("SELECT * FROM product_sets ORDER BY nameKey")
    suspend fun all(): List<ProductSetTemplate>

    @Upsert suspend fun save(set: ProductSet)
    @Insert suspend fun insertItems(items: List<ProductSetItem>)
    @Insert suspend fun insertAliases(aliases: List<ProductSetAlias>)

    @Query("DELETE FROM product_set_items WHERE setId = :id")
    suspend fun clearItems(id: String)

    @Query("DELETE FROM product_set_aliases WHERE setId = :id")
    suspend fun clearAliases(id: String)

    @Query("DELETE FROM product_sets WHERE id = :id")
    suspend fun delete(id: String)

    @Query("""
        SELECT * FROM product_sets
        WHERE id IN (SELECT setId FROM product_set_items WHERE productId = :productId)
        ORDER BY nameKey
    """)
    suspend fun usingProduct(productId: String): List<ProductSet>

}

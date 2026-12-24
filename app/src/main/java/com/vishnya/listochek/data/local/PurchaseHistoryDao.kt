package com.vishnya.listochek.data.local

import androidx.room.Dao
import androidx.room.Embedded
import androidx.room.Entity
import androidx.room.Index
import androidx.room.Insert
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Update
import kotlinx.coroutines.flow.Flow

@Entity(
    tableName = "purchase_history",
    indices = [Index("purchasedAt", "id"), Index("productId"), Index("groupKey", "purchasedAt", "id")],
)
internal data class PurchaseHistoryEntity(
    @PrimaryKey val id: String,
    val shoppingItemId: String,
    val productId: String?,
    val displayName: String,
    val nameKey: String,
    val groupKey: String,
    val quantity: String?,
    val unit: String?,
    val note: String?,
    val categoryId: String,
    val categoryName: String?,
    val sourceSetId: String?,
    val sourceSetName: String?,
    val sourceIngredientId: String?,
    val purchasedAt: Long,
    val storeId: String?,
    val purchasedBy: String?,
    val createdAt: Long,
    val updatedAt: Long,
)

internal data class PurchaseHistoryGroup(@Embedded val latest: PurchaseHistoryEntity, val purchaseCount: Long)

@Dao
internal interface PurchaseHistoryDao {
    @Insert suspend fun insert(row: PurchaseHistoryEntity)
    @Update suspend fun update(row: PurchaseHistoryEntity)

    @Query("SELECT * FROM purchase_history WHERE id = :id")
    suspend fun find(id: String): PurchaseHistoryEntity?

    @Query("SELECT * FROM purchase_history WHERE id IN (:ids)")
    suspend fun findAll(ids: List<String>): List<PurchaseHistoryEntity>

    @Query("SELECT COUNT(*) FROM purchase_history WHERE purchasedAt >= :start AND purchasedAt < :end")
    suspend fun count(start: Long, end: Long): Int

    @Query("SELECT COUNT(*) FROM purchase_history")
    fun observeCount(): Flow<Int>

    @Query("SELECT MIN(purchasedAt) FROM purchase_history")
    fun observeEarliestPurchase(): Flow<Long?>

    @Query("DELETE FROM purchase_history WHERE id = :id")
    suspend fun delete(id: String): Int

    @Query("DELETE FROM purchase_history WHERE purchasedAt >= :start AND purchasedAt < :end")
    suspend fun deletePeriod(start: Long, end: Long): Int

    @Query("""
        SELECT * FROM purchase_history
        WHERE (:search = '' OR instr(nameKey, :search) > 0 OR productId IN (:matches))
        ORDER BY purchasedAt DESC, id DESC LIMIT :limit OFFSET :offset
    """)
    fun dates(search: String, matches: List<String>, limit: Int, offset: Int): Flow<List<PurchaseHistoryEntity>>

    // Поиск может совпасть со старым названием, но строка группы всегда показывает последнюю покупку.
    @Query("""
        SELECT h.*, grouped.purchaseCount FROM (
            SELECT groupKey, COUNT(*) AS purchaseCount
            FROM purchase_history
            GROUP BY groupKey
            HAVING :search = '' OR MAX(instr(nameKey, :search)) > 0 OR MAX(productId IN (:matches)) = 1
        ) AS grouped
        JOIN purchase_history h ON h.id = (
            SELECT id FROM purchase_history WHERE groupKey = grouped.groupKey
            ORDER BY purchasedAt DESC, id DESC LIMIT 1
        )
        ORDER BY CASE WHEN :sort = 1 THEN purchaseCount END DESC,
                 CASE WHEN :sort = 2 THEN nameKey END ASC, purchasedAt DESC, id DESC
        LIMIT :limit OFFSET :offset
    """)
    fun groups(search: String, matches: List<String>, sort: Int, limit: Int, offset: Int): Flow<List<PurchaseHistoryGroup>>

    @Query("""
        SELECT * FROM purchase_history WHERE groupKey = :key
        ORDER BY purchasedAt DESC, id DESC LIMIT :limit OFFSET :offset
    """)
    fun purchases(key: String, limit: Int, offset: Int): Flow<List<PurchaseHistoryEntity>>
}

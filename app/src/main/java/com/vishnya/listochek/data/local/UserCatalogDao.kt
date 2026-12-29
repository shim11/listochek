package com.vishnya.listochek.data.local

import androidx.room.Dao
import androidx.room.Entity
import androidx.room.Insert
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Upsert

@Entity(tableName = "user_products")
internal data class UserProduct(@PrimaryKey val id: String, val name: String)

@Entity(tableName = "user_categories", indices = [androidx.room.Index(value = ["nameKey"], unique = true)])
internal data class UserCategory(@PrimaryKey val id: String, val name: String, val nameKey: String)

@Entity(tableName = "user_aliases", primaryKeys = ["nameKey", "productId"])
internal data class UserAlias(val nameKey: String, val productId: String, val name: String)

@Entity(tableName = "product_preferences")
internal data class ProductPreference(
    @PrimaryKey val productId: String,
    val preferredName: String? = null,
    val categoryId: String? = null,
    val additions: Long = 0,
    val lastAddedAt: Long? = null,
)

@Dao
internal interface UserCatalogDao {
    @Query("SELECT * FROM user_products")
    suspend fun products(): List<UserProduct>

    @Query("SELECT * FROM user_products WHERE id = :productId")
    suspend fun findProduct(productId: String): UserProduct?

    @Query("SELECT * FROM user_categories")
    suspend fun categories(): List<UserCategory>

    @Query("SELECT * FROM user_aliases")
    suspend fun aliases(): List<UserAlias>

    @Query("SELECT * FROM product_preferences")
    suspend fun preferences(): List<ProductPreference>

    @Insert
    suspend fun insert(product: UserProduct)

    @Query("UPDATE user_products SET name = :name WHERE id = :id")
    suspend fun renameProduct(id: String, name: String)

    @Insert
    suspend fun insert(category: UserCategory)

    @androidx.room.Update
    suspend fun renameCategory(category: UserCategory)

    @Upsert
    suspend fun insert(alias: UserAlias)

    @Upsert
    suspend fun save(preference: ProductPreference)

    @Query("DELETE FROM user_aliases WHERE productId = :productId AND nameKey = :key")
    suspend fun deleteAlias(productId: String, key: String)

    @Query("DELETE FROM user_aliases WHERE productId = :productId")
    suspend fun deleteAliases(productId: String)

    @Query("DELETE FROM product_preferences WHERE productId = :productId")
    suspend fun deletePreference(productId: String)

    @Query("DELETE FROM user_products WHERE id = :productId")
    suspend fun deleteProduct(productId: String)
}

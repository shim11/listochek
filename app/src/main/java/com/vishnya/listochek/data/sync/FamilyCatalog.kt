package com.vishnya.listochek.data.sync

import com.vishnya.listochek.data.ShoppingListRepository
import com.vishnya.listochek.data.itemNameKey
import com.vishnya.listochek.data.catalog.CatalogSnapshot
import com.vishnya.listochek.data.local.ProductPreference
import com.vishnya.listochek.data.local.ShoppingItemEntity
import org.json.JSONObject

internal class FamilyCatalog(private val repository: ShoppingListRepository) {
    private val products = mutableMapOf<String, String>()
    private val categories = mutableMapOf<String, String>()
    private val catalog = repository.database.userCatalogDao()
    private var snapshot: CatalogSnapshot? = null

    private suspend fun current() = snapshot ?: repository.catalog().also { snapshot = it }

    suspend fun encode(row: ShoppingItemEntity) = current().encode(row)

    suspend fun resolve(item: JSONObject, previous: ShoppingItemEntity?): ShoppingItemEntity {
        val local = current()
        val row = item.decode(previous)
        val key = item.getString("key")
        val remoteId = item.optString("productId")
        var created = false
        val product = products.getOrPut(key) {
            when {
                key.startsWith("builtin:") && local.isBuiltin(remoteId) -> remoteId
                local.isUserProduct(remoteId) -> remoteId
                previous?.productId != null && local.containsProduct(previous.productId) &&
                    previous.nameKey == row.nameKey -> previous.productId
                else -> {
                    val label = key.removePrefix("name:")
                    val matches = local.inputOwners(label)
                    matches.singleOrNull() ?: catalog.products().firstOrNull {
                        itemNameKey(it.name) == row.nameKey
                    }?.id ?: repository.newProduct(row.displayName).also { created = true }
                }
            }
        }
        val category = item.getString("categoryName")
        val categoryId = categories.getOrPut(itemNameKey(category)) {
            local.category(item.getString("categoryId"))?.id ?: local.categoryWithName(category)?.id
                ?: catalog.categories().firstOrNull { it.nameKey == itemNameKey(category) }?.id
                ?: repository.newCategory(category)
        }
        if (created) catalog.save(ProductPreference(product, categoryId = categoryId))
        return row.copy(productId = product, categoryId = categoryId)
    }
}

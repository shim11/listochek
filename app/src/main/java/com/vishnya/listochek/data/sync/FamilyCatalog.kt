package com.vishnya.listochek.data.sync

import com.vishnya.listochek.data.ShoppingListRepository
import com.vishnya.listochek.data.itemNameKey
import com.vishnya.listochek.data.catalog.CatalogSnapshot
import com.vishnya.listochek.data.local.ProductPreference
import com.vishnya.listochek.data.local.ShoppingItemEntity
import org.json.JSONObject
import com.vishnya.listochek.data.local.UserProduct
import com.vishnya.listochek.data.local.UserCategory
import java.util.UUID

internal class FamilyCatalog(
    private val repository: ShoppingListRepository,
    private val catalogEnabled: Boolean,
    private val catalogPending: Boolean,
) {
    private val products = mutableMapOf<String, String>()
    private val categories = mutableMapOf<String, String>()
    private val catalog = repository.database.userCatalogDao()
    private var snapshot: CatalogSnapshot? = null

    private suspend fun current() = snapshot ?: repository.catalog().also { snapshot = it }

    suspend fun encode(row: ShoppingItemEntity) = current().encode(row)

    private fun validUserId(id: String): Boolean = id.startsWith("user:") &&
        runCatching { "user:" + UUID.fromString(id.removePrefix("user:")) }.getOrNull() == id

    suspend fun resolve(
        item: JSONObject, previous: ShoppingItemEntity?, historical: Boolean = false, fromServer: Boolean = true,
    ): ShoppingItemEntity {
        val local = current()
        val row = item.decode(previous)
        val key = item.getString("key")
        val originalId = item.optString("productId")
        val remoteId = repository.database.syncStore().redirect(originalId) ?: originalId
        var created = false
        val product = when {
            local.containsProduct(remoteId) -> remoteId
            catalogEnabled && remoteId.isEmpty() -> previous?.productId
            catalogEnabled -> {
                // A list snapshot can precede its catalog page. Only a legacy
                // list writer with a valid ID and no missing pages may seed a product.
                if (fromServer && !historical && !catalogPending && validUserId(remoteId) &&
                    local.inputOwners(row.displayName).isEmpty() && catalog.findProduct(remoteId) == null) {
                    catalog.insert(UserProduct(remoteId, row.displayName))
                    created = true
                }
                remoteId
            }
            else -> products.getOrPut(key) {
                if (previous?.productId != null && local.containsProduct(previous.productId) &&
                    previous.nameKey == row.nameKey) {
                    previous.productId
                } else {
                    val label = key.removePrefix("name:")
                    local.exactUser(label) ?: local.inputOwners(label).singleOrNull() ?: catalog.products().firstOrNull {
                        itemNameKey(it.name) == row.nameKey
                    }?.id ?: run {
                        created = true
                        if (validUserId(remoteId)) {
                            if (catalog.findProduct(remoteId) == null) catalog.insert(UserProduct(remoteId, row.displayName))
                            remoteId
                        } else repository.newProduct(row.displayName)
                    }
                }
            }
        }
        val category = item.getString("categoryName")
        val categoryId = categories.getOrPut(itemNameKey(category)) {
            val id = item.getString("categoryId")
            val canonical = repository.database.syncStore().redirect(id) ?: id
            local.category(canonical)?.id ?: local.categoryWithName(category)?.id
                ?: catalog.categories().firstOrNull { it.nameKey == itemNameKey(category) }?.id
                ?: if (validUserId(canonical)) {
                    if (catalog.categories().none { it.id == canonical }) {
                        catalog.insert(UserCategory(canonical, category, itemNameKey(category)))
                    }
                    canonical
                } else repository.newCategory(category)
        }
        if (created) catalog.save(ProductPreference(requireNotNull(product), categoryId = categoryId))
        val assigned = product?.let { local.preference(it).categoryId }?.takeIf { local.category(it) != null }
        val resolved = row.copy(productId = product, categoryId = assigned ?: categoryId)
        return if (catalogEnabled && !historical) local.currentName(resolved) else resolved
    }
}

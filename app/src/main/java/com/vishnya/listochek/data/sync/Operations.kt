package com.vishnya.listochek.data.sync

import com.vishnya.listochek.data.catalog.CatalogSnapshot
import com.vishnya.listochek.data.input.RussianPurchaseGrammar
import com.vishnya.listochek.data.input.normalizeQuantity
import com.vishnya.listochek.data.itemNameKey
import com.vishnya.listochek.data.local.ShoppingItemEntity
import java.util.UUID
import org.json.JSONArray
import org.json.JSONObject

private val identity = listOf("name", "key", "productId", "categoryId", "categoryName", "setId", "setName", "ingredientId")

internal fun CatalogSnapshot.encode(row: ShoppingItemEntity): JSONObject {
    val product = row.productId
    val builtin = product != null && isBuiltin(product)
    val canonical = product?.let { inputLabel(it) } ?: row.displayName
    val key = if (builtin) "builtin:$product" else "name:${itemNameKey(canonical)}"
    return JSONObject()
        .put("id", row.id).put("key", key).put("name", row.displayName)
        .put("productId", product ?: JSONObject.NULL)
        .put("categoryId", row.categoryId).put("categoryName", category(row.categoryId)?.label ?: row.categoryId)
        .put("quantity", row.quantity?.let { normalizeQuantity(it) ?: it } ?: JSONObject.NULL)
        .put("unit", row.unit?.let { RussianPurchaseGrammar.canonicalUnit(itemNameKey(it)) } ?: JSONObject.NULL)
        .put("note", row.note ?: JSONObject.NULL).put("purchased", row.isPurchased).put("order", row.sortKey)
        .put("setId", row.sourceSetId ?: JSONObject.NULL).put("setName", row.sourceSetName ?: JSONObject.NULL)
        .put("ingredientId", row.sourceIngredientId ?: JSONObject.NULL)
}

internal fun Profile.operation(type: String, id: String = UUID.randomUUID().toString()): JSONObject =
    JSONObject().put("operationId", id).put("type", type).put("base", revision)

internal fun Profile.pending(payload: JSONObject) =
    Pending(payload.getString("operationId"), uid, familyId, membershipId, payload.toString())

internal suspend fun SyncStore.capture(
    profile: Profile,
    catalog: CatalogSnapshot,
    before: List<ShoppingItemEntity>,
    after: List<ShoppingItemEntity>,
) {
    val old = before.associateBy { it.id }
    val current = after.associateBy { it.id }
    for (id in old.keys - current.keys) insert(profile.pending(profile.operation("delete").put("id", id)))
    for (row in after) {
        val previous = old[row.id]
        if (previous == row) continue
        val item = catalog.encode(row)
        if (previous == null) {
            insert(profile.pending(profile.operation("add").put("items", JSONArray().put(item))))
            continue
        }
        val prior = catalog.encode(previous)
        val changes = JSONObject()
        for (key in item.keys()) if (item.get(key) != prior.get(key)) changes.put(key, item.get(key))
        if (identity.any(changes::has)) for (key in identity) changes.put(key, item.get(key))
        if (changes.length() > 0) insert(profile.pending(profile.operation("patch").put("id", row.id).put("fields", changes)))
    }
}

internal fun JSONArray.objects() = List(length()) { getJSONObject(it) }

internal fun JSONObject.decode(previous: ShoppingItemEntity?): ShoppingItemEntity {
    fun optional(key: String) = if (isNull(key)) null else getString(key)
    val name = getString("name")
    val purchased = getBoolean("purchased")
    val product = if (getString("key").startsWith("builtin:")) optional("productId")
        else previous?.productId
    return ShoppingItemEntity(
        id = getString("id"), displayName = name, nameKey = itemNameKey(name),
        productId = product, categoryId = previous?.categoryId ?: "other",
        quantity = optional("quantity"), unit = optional("unit"), note = optional("note"),
        isPurchased = purchased, sortKey = getLong("order"), createdAt = previous?.createdAt,
        updatedAt = previous?.updatedAt, sourceSetId = optional("setId"), sourceSetName = optional("setName"),
        sourceIngredientId = optional("ingredientId"),
        currentPurchaseHistoryId = previous?.currentPurchaseHistoryId?.takeIf { purchased },
    )
}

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

internal fun CatalogSnapshot.currentName(row: ShoppingItemEntity): ShoppingItemEntity {
    val id = row.productId?.takeIf(::containsProduct) ?: return row
    val name = inputLabel(id) ?: return row
    val key = itemNameKey(name)
    return if (row.displayName == name && row.nameKey == key) row
    else row.copy(displayName = name, nameKey = key)
}

internal fun JSONObject.listRows() = optJSONArray("items")?.objects().orEmpty() +
    listOfNotNull(optJSONObject("fields"))

private fun CatalogSnapshot.wireKey(id: String?, name: String) =
    if (id != null && isBuiltin(id)) "builtin:$id" else "name:${itemNameKey(name)}"

// Only unclaimed requests can be changed. A retry must keep its original hash.
internal fun CatalogSnapshot.refreshListNames(operation: JSONObject) {
    for (row in operation.listRows()) {
        if (!row.has("name")) continue
        val id = row.optString("productId").takeIf(::containsProduct) ?: continue
        val name = inputLabel(id) ?: continue
        row.put("name", name).put("key", wireKey(id, name))
    }
}

internal fun CatalogSnapshot.encode(row: ShoppingItemEntity): JSONObject {
    val product = row.productId
    val canonical = product?.let { inputLabel(it) } ?: row.displayName
    val key = wireKey(product, canonical)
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
    suspend fun enqueue(operation: Pending) {
        insert(operation)
        SyncLog.event("outbox", "op=${SyncLog.trace(operation.operationId)}")
    }
    val old = before.associateBy { it.id }
    val current = after.associateBy { it.id }
    if (before.size == after.size && before.map { it.id } != after.map { it.id } &&
        after.all { old[it.id]?.copy(sortKey = it.sortKey) == it }) {
        val ids = JSONArray(after.filterNot { it.isPurchased }.map { it.id })
        enqueue(profile.pending(profile.operation("order").put("ids", ids)))
        return
    }
    for (id in old.keys - current.keys) enqueue(profile.pending(profile.operation("delete").put("id", id)))
    for (row in after) {
        val previous = old[row.id]
        if (previous == row) continue
        val item = catalog.encode(row)
        if (previous == null) {
            enqueue(profile.pending(profile.operation("add").put("items", JSONArray().put(item))))
            continue
        }
        val prior = catalog.encode(previous)
        val changes = JSONObject()
        for (key in item.keys()) if (item.get(key) != prior.get(key)) changes.put(key, item.get(key))
        if (identity.any(changes::has)) for (key in identity) changes.put(key, item.get(key))
        val order = changes.remove("order")
        if (changes.length() > 0) {
            val id = if (changes.optBoolean("purchased")) row.currentPurchaseHistoryId else null
            val patch = profile.operation("patch", id ?: UUID.randomUUID().toString())
            enqueue(profile.pending(patch.put("id", row.id).put("fields", changes)))
        }
        if (order != null) {
            val patch = profile.operation("patch").put("id", row.id)
            enqueue(profile.pending(patch.put("fields", JSONObject().put("order", order))))
        }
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

package com.vishnya.listochek.data.sync

import com.vishnya.listochek.data.itemNameKey
import com.vishnya.listochek.data.input.RussianPurchaseGrammar
import com.vishnya.listochek.data.local.*
import org.json.JSONArray
import org.json.JSONObject

internal val Pending.isSets get() = JSONObject(payload).optString("type") == "sets"

internal suspend fun SyncStore.enqueueSet(profile: Profile, change: JSONObject, aliasId: String? = null) {
    val operation = if (aliasId == null) profile.operation("sets") else profile.operation("sets", aliasId)
    insert(profile.pending(operation.put("change", change)))
}

private fun ProductSetItem.wire() = JSONObject()
    .put("id", id).put("productId", productId).put("name", name)
    .put("quantity", quantity ?: JSONObject.NULL)
    .put("unit", unit?.let { RussianPurchaseGrammar.canonicalUnit(itemNameKey(it)) } ?: JSONObject.NULL)
    .put("note", note ?: JSONObject.NULL)

private fun ProductSetAlias.wire() = JSONObject().put("id", id).put("name", name)

internal fun setChange(before: ProductSetTemplate?, after: ProductSetTemplate?, importing: Boolean = false): JSONObject? {
    val id = (after ?: requireNotNull(before)).set.id
    val change = JSONObject().put("id", id)
    if (after == null) return change.put("kind", "delete")
    val kind = when {
        importing -> "import"
        before == null -> "create"
        else -> "patch"
    }
    change.put("kind", kind)
    if (before?.set?.name != after.set.name) change.put("name", after.set.name)
    val old = before?.ingredients.orEmpty().associateBy { it.id }
    val current = after.ingredients.associateBy { it.id }
    val removed = old.keys - current.keys
    val items = JSONArray()
    for ((key, row) in current) {
        val previous = old[key]
        if (previous == null) {
            items.put(row.wire())
            continue
        }
        val patch = JSONObject().put("id", key)
        val now = row.wire()
        val prior = previous.wire()
        for (field in listOf("name", "quantity", "unit", "note")) {
            if (now.get(field) != prior.get(field)) patch.put(field, now.get(field))
        }
        if (patch.length() > 1) items.put(patch)
    }
    val oldAliases = before?.aliases.orEmpty().associateBy { it.id }
    val aliases = after.aliases.associateBy { it.id }
    // A rename is authoritative on the server. Its previous name is never an
    // explicit alias addition, since another device may have renamed it first.
    val replaced = before?.set?.takeIf { it.nameKey != after.set.nameKey }
    val dropped = (oldAliases.keys - aliases.keys).filterNot {
        replaced != null && oldAliases.getValue(it).nameKey == after.set.nameKey
    }
    val added = aliases.values.filter { it.id !in oldAliases && it.nameKey != replaced?.nameKey }.map { it.wire() }
    if (before != null && old.keys.filter { it in current } + (current.keys - old.keys) != current.keys.toList()) {
        change.put("order", JSONArray(current.keys))
    }
    if (!change.has("name") && !change.has("order") && items.length() == 0 &&
        removed.isEmpty() && added.isEmpty() && dropped.isEmpty()) return null
    return change.put("items", items).put("removed", JSONArray(removed))
        .put("aliases", JSONArray(added)).put("dropped", JSONArray(dropped))
}

private fun JSONArray.ids() = List(length()) { getString(it) }

private fun JSONObject.item(setId: String, index: Int, current: ProductSetItem? = null): ProductSetItem {
    fun field(name: String, old: String?) = when {
        !has(name) -> old
        isNull(name) -> null
        else -> getString(name)
    }
    return ProductSetItem(getString("id"), setId, current?.productId ?: getString("productId"),
        if (has("name")) getString("name") else requireNotNull(current).name,
        field("quantity", current?.quantity), field("unit", current?.unit), field("note", current?.note), index)
}

private fun JSONObject.alias(setId: String): ProductSetAlias {
    val name = getString("name")
    return ProductSetAlias(getString("id"), setId, name, itemNameKey(name))
}

internal fun ProductSetTemplate.withPreviousName(previous: ProductSet, aliasId: String): ProductSetTemplate {
    if (previous.nameKey == set.nameKey) return this
    val retained = aliases.filterNot { it.nameKey == set.nameKey }
    val old = ProductSetAlias(aliasId, set.id, previous.name, previous.nameKey)
    return copy(aliases = (retained + old).distinctBy { it.nameKey })
}

// Reapply only unacknowledged fields over the authoritative snapshot. A missing
// target stays missing, even when a draft was opened before the remote removal.
internal fun ProductSetTemplate.overlay(change: JSONObject, renameId: String? = null): ProductSetTemplate {
    val id = set.id
    val items = ingredients.associateBy { it.id }.toMutableMap()
    for (key in change.getJSONArray("removed").ids()) items.remove(key)
    for (patch in change.getJSONArray("items").objects()) {
        val key = patch.getString("id")
        if (key in items || patch.has("productId")) items[key] = patch.item(id, items.size, items[key])
    }
    val order = change.optJSONArray("order")?.ids().orEmpty().distinct().filter { it in items }
    val slots = order.toSet()
    val ordered = order.iterator()
    val rows = items.keys.mapIndexed { index, key ->
        items.getValue(if (key in slots) ordered.next() else key).copy(position = index)
    }
    val dropped = change.getJSONArray("dropped").ids().toSet()
    val names = aliases.filterNot { it.id in dropped } + change.getJSONArray("aliases").objects().map { it.alias(id) }
    val name = change.optString("name", set.name)
    val edited = ProductSetTemplate(set.copy(name = name, nameKey = itemNameKey(name)), rows, names.distinctBy { it.nameKey })
    return if (renameId == null) edited else edited.withPreviousName(set, renameId)
}

private fun JSONObject.template(previous: ProductSetTemplate?): ProductSetTemplate {
    val id = getString("id")
    val name = getString("name")
    val now = System.currentTimeMillis()
    return ProductSetTemplate(
        ProductSet(id, name, itemNameKey(name), previous?.set?.createdAt ?: now, previous?.set?.updatedAt ?: now),
        getJSONArray("items").objects().mapIndexed { index, item -> item.item(id, index) },
        getJSONArray("aliases").objects().map { it.alias(id) },
    )
}

internal suspend fun ShoppingListDatabase.applySets(reply: JSONObject) {
    val dao = productSetDao()
    val previous = dao.all().associateBy { it.set.id }
    val redirects = reply.getJSONObject("redirects")
    val sql = openHelper.writableDatabase
    for (id in previous.keys) {
        if (redirects.has(id)) {
            sql.execSQL("UPDATE voice_corrections SET productId=? WHERE productId=? AND isSet=1",
                arrayOf(redirects.getString(id), id))
        }
    }
    val remote = reply.getJSONArray("sets").objects()
    val visible = remote.associate { row ->
        val id = row.getString("id")
        id to row.template(previous[id])
    }.toMutableMap()
    val names = remote.associate { itemNameKey(it.getString("name")) to it.getString("id") }
    val occupied = names.toMutableMap()
    for (pending in syncStore().queue().filter { it.isSets }) {
        val operation = JSONObject(pending.payload)
        val change = operation.getJSONObject("change")
        val kind = change.getString("kind")
        if (kind == "removeProduct") continue
        val id = redirects.optString(change.getString("id"), change.getString("id"))
        for (field in listOf("items", "aliases")) {
            for (row in change.optJSONArray(field)?.objects().orEmpty()) {
                val key = row.getString("id")
                if (redirects.has(key)) row.put("id", redirects.getString(key))
            }
        }
        for (field in listOf("removed", "dropped", "order")) {
            val keys = change.optJSONArray(field) ?: continue
            change.put(field, JSONArray(keys.ids().map { redirects.optString(it, it) }))
        }
        when (kind) {
            "delete" -> visible.remove(id)
            "create" -> previous[id]?.let { visible[id] = it }
            "patch" -> visible[id]?.let { current ->
                if (change.has("name")) {
                    val proposed = itemNameKey(change.getString("name"))
                    if (occupied[proposed]?.let { it != id } == true) change.remove("name")
                    else {
                        if (current.set.nameKey !in names) occupied.remove(current.set.nameKey)
                        occupied[proposed] = id
                    }
                }
                visible[id] = current.overlay(change, pending.operationId)
            }
        }
    }
    val remoteIds = names.values.toSet()
    val reserved = visible.values.filter { it.set.id in remoteIds }.mapTo(mutableSetOf()) { it.set.nameKey }
    for (id in visible.keys - remoteIds) {
        val value = visible.getValue(id)
        var name = value.set.name
        var suffix = 2
        while (!reserved.add(itemNameKey(name))) name = value.set.name + " (" + suffix++ + ")"
        visible[id] = value.copy(set = value.set.copy(name = name, nameKey = itemNameKey(name)))
    }
    val changed = previous.keys.filter { previous[it] != visible[it] }
    for (id in changed) {
        dao.delete(id)
        if (id !in visible) voiceCorrectionDao().deleteForSet(id)
    }
    for ((id, value) in visible) {
        if (previous[id] == value) continue
        dao.save(value.set)
        dao.insertItems(value.ingredients)
        dao.insertAliases(value.aliases)
    }
}

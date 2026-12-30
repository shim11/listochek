package com.vishnya.listochek.data.sync

import com.vishnya.listochek.data.itemNameKey
import com.vishnya.listochek.data.local.UserAlias
import com.vishnya.listochek.data.local.UserCatalogDao
import org.json.JSONArray
import org.json.JSONObject

internal val Pending.isCatalog get() = JSONObject(payload).optString("type") == "catalog"
internal val Pending.acceptedRevision get() = JSONObject(payload).optLong("acceptedRevision")

// The server decides which name was actually replaced. Until then show the local
// edit without turning a provisional alias into an independent catalog change.
internal suspend fun SyncStore.withPendingRenames(aliases: List<UserAlias>): List<UserAlias> {
    val pending = pendingRenames()
    if (pending.isEmpty()) return aliases
    val visible = aliases.associateBy { it.productId to it.nameKey }.toMutableMap()
    for (payload in pending) {
        val operation = JSONObject(payload)
        val previous = operation.getJSONObject("previousNames")
        for (change in operation.getJSONArray("changes").objects()) {
            val id = change.getString("id")
            if (!previous.has(id) || change.isNull("name")) continue
            val name = previous.getString(id)
            val oldKey = itemNameKey(name)
            val newKey = itemNameKey(change.getString("name"))
            if (newKey == oldKey) continue
            visible.remove(id to newKey)
            visible.getOrPut(id to oldKey) { UserAlias(oldKey, id, name) }
        }
    }
    return visible.values.toList()
}

// Only shared fields participate in the diff. Usage and voice corrections stay in Room.
internal class CatalogChanges private constructor(
    private val categories: Map<String, String>,
    private val products: Map<String, String>,
    private val preferences: Map<String, Pair<String?, String?>>,
    private val aliases: Map<Pair<String, String>, String>,
) {
    companion object {
        suspend fun read(dao: UserCatalogDao) = CatalogChanges(
            dao.categories().associate { it.id to it.name },
            dao.products().associate { it.id to it.name },
            dao.preferences().associate { it.productId to (it.preferredName to it.categoryId) },
            dao.aliases().associate { (it.productId to it.nameKey) to it.name },
        )
    }

    suspend fun enqueue(
        store: SyncStore, profile: Profile, before: CatalogChanges? = null, initial: Boolean = before == null,
        required: Set<String> = emptySet(),
    ) {
        val changes = mutableListOf<JSONObject>()
        val privateIds = store.privateProducts().toSet()
        val newlyShared = privateIds.intersect(required).toMutableSet()
        for (id in newlyShared) store.share(id)
        if (before != null) {
            for (id in privateIds) {
                val current = preferences[id] ?: (null to null)
                val old = before.preferences[id] ?: (null to null)
                if (products[id] != before.products[id] || current != old ||
                    aliases.filterKeys { it.first == id } != before.aliases.filterKeys { it.first == id }) {
                    newlyShared += id
                    store.share(id)
                }
            }
        }
        val excluded = privateIds - newlyShared
        val previousNames = mutableMapOf<String, String>()
        fun rememberPrevious(id: String, old: String?, name: String?) {
            if (!initial && old != null && name != null && itemNameKey(old) != itemNameKey(name)) {
                previousNames[id] = old
            }
        }
        fun change(kind: String, id: String) = JSONObject().put("kind", kind).put("id", id)
        for ((id, name) in categories) {
            if (before?.categories?.get(id) != name && (required.isEmpty() || before != null)) changes += change("category", id).put("name", name)
        }
        for ((id, name) in products) {
            if (id in excluded || required.isNotEmpty() && before == null && id !in required) continue
            val old = before?.products?.get(id)
            if (id in newlyShared || old != name) {
                changes += change("product", id).put("name", name)
                rememberPrevious(id, old, name)
            }
        }
        for (id in preferences.keys + before?.preferences.orEmpty().keys) {
            if (id in excluded || required.isNotEmpty() && before == null && id !in required) continue
            val old = before?.preferences?.get(id)
            val current = preferences[id]
            val patch = change("preference", id)
            if (current?.first != old?.first) patch.put("name", current?.first ?: JSONObject.NULL)
            if (current?.second != old?.second) patch.put("category", current?.second ?: JSONObject.NULL)
            if (patch.length() > 2) {
                changes += patch
                if (id !in products) rememberPrevious(id, old?.first, current?.first)
            }
        }
        for ((pair, name) in before?.aliases.orEmpty()) {
            if (pair !in aliases) changes += change("alias", pair.first).put("name", name).put("remove", true)
        }
        for ((pair, name) in aliases) {
            if ((required.isEmpty() || before != null || pair.first in required) && pair.first !in excluded && before?.aliases?.get(pair) != name) {
                changes += change("alias", pair.first).put("name", name).put("remove", false)
            }
        }
        for (batch in changes.chunked(40)) {
            val operation = profile.operation("catalog").put("initial", initial)
                .put("changes", JSONArray(batch))
            val names = previousNames.filterKeys { id -> batch.any { it.getString("id") == id && it.has("name") } }
            if (names.isNotEmpty()) operation.put("previousNames", JSONObject(names))
            store.insert(profile.pending(operation))
        }
    }
}

package com.vishnya.listochek.data.sync

import com.vishnya.listochek.data.ShoppingListRepository
import com.vishnya.listochek.data.itemNameKey
import com.vishnya.listochek.data.local.ProductPreference
import com.vishnya.listochek.data.local.UserAlias
import com.vishnya.listochek.data.local.UserCategory
import com.vishnya.listochek.data.local.UserProduct
import org.json.JSONObject

// All changes, redirects, queue rewrites and the cursor commit in the same Room transaction.
internal class CatalogPages(private val repository: ShoppingListRepository) {
    private val db = repository.database
    private val dao = db.userCatalogDao()
    private val store = db.syncStore()
    private val sql get() = db.openHelper.writableDatabase

    suspend fun apply(profile: Profile, reply: JSONObject): Boolean {
        var cursor = profile.catalogCursor
        val revision = reply.getLong("revision")
        check(reply.getInt("protocol") == 3 && revision >= profile.catalogTarget)
        val pages = reply.getJSONArray("pages").objects()
        check(pages.isNotEmpty() || cursor == revision)
        val redirects = mutableMapOf<String, String>()
        val deleted = mutableSetOf<String>()
        val head = store.head()?.takeIf { it.acceptedRevision > 0 }
        var rejected = false
        for (page in pages) {
            check(page.getLong("revision") == ++cursor && cursor <= revision)
            val events = page.getJSONArray("events").objects()
            if (head != null && cursor == head.acceptedRevision) {
                val requested = JSONObject(head.payload).getJSONArray("changes").objects()
                rejected = requested.filter { it.getString("kind") == "product" }.any { change ->
                    val id = change.getString("id")
                    val result = events.first { it.getString("kind") in listOf("product", "delete") &&
                        it.optString("from", it.getString("id")) == id }
                    !result.has("from") && result.optString("name") != change.getString("name")
                }
                check(store.finishCatalog(head.operationId) == 1)
            }
            for (event in events) {
                val id = event.getString("id")
                val source = event.optString("from")
                if (source.isNotEmpty() && source != id) {
                    redirects[source] = id
                    store.share(source)
                    store.redirect(CatalogRedirect(source, id))
                    if (event.getString("kind") == "category") mergeCategory(source, id)
                    else mergeProduct(source, id)
                }
                if (event.getString("kind") == "delete") deleted += id
                applyChange(event)
            }
        }
        val queue = store.queue()
        val confirmed = if (queue.firstOrNull()?.isCatalog == false) repository.catalog() else null
        var beforeNextCatalog = true
        for (pending in queue) {
            check(pending.scope == profile.scope && !pending.awaitingAck)
            val operation = JSONObject(pending.payload)
            if (redirects.isNotEmpty()) rewrite(operation, redirects)
            if (pending.isSets) {
                if (operation.toString() != pending.payload) store.update(pending.copy(payload = operation.toString()))
                continue
            }
            if (pending.isCatalog) {
                beforeNextCatalog = false
                if (deleted.isNotEmpty()) {
                    val remaining = operation.getJSONArray("changes").objects().filterNot {
                        it.getString("id") in deleted
                    }
                    if (remaining.isEmpty()) {
                        check(store.finishCatalog(pending.operationId) == 1)
                        continue
                    }
                    operation.put("changes", org.json.JSONArray(remaining))
                    for (id in deleted) operation.optJSONObject("previousNames")?.remove(id)
                }
                if (!operation.getBoolean("initial")) {
                    for (change in operation.getJSONArray("changes").objects()) applyChange(change)
                }
            } else if (beforeNextCatalog && pending.failure == null) {
                confirmed?.refreshListNames(operation)
            }
            val rewritten = operation.toString()
            if (rewritten != pending.payload) store.update(pending.copy(payload = rewritten))
        }
        repository.repairFamilyNames(snapshot = confirmed.takeIf { beforeNextCatalog })
        store.update(profile.copy(catalogCursor = cursor, catalogTarget = revision))
        return rejected
    }

    private suspend fun applyChange(change: JSONObject) {
        val id = change.getString("id")
        when (change.getString("kind")) {
            "delete" -> {
                dao.deleteAliases(id)
                dao.deletePreference(id)
                dao.deleteProduct(id)
                db.voiceCorrectionDao().deleteForProduct(id)
                store.share(id)
            }
            "category" -> {
                val name = change.getString("name")
                val key = itemNameKey(name)
                val existing = dao.categories().find { it.nameKey == key && it.id != id }
                // Its own import may still be waiting for the server's redirect.
                if (existing != null) mergeCategory(existing.id, id)
                sql.execSQL("UPDATE user_categories SET name=?, nameKey=? WHERE id=?", arrayOf(name, key, id))
                if (dao.categories().none { it.id == id }) dao.insert(UserCategory(id, name, key))
            }
            "product" -> {
                store.share(id)
                val name = change.getString("name")
                if (dao.findProduct(id) == null) dao.insert(UserProduct(id, name))
                else dao.renameProduct(id, name)
            }
            "preference" -> {
                val old = dao.preferences().find { it.productId == id } ?: ProductPreference(id)
                fun field(key: String, fallback: String?) = when {
                    !change.has(key) -> fallback
                    change.isNull(key) -> null
                    else -> change.getString(key)
                }
                val assigned = field("category", old.categoryId)
                dao.save(old.copy(preferredName = field("name", old.preferredName), categoryId = assigned))
                if (change.has("category")) {
                    val category = assigned ?: db.builtinCatalog.value.products.find { it.id == id }?.categoryId ?: "other"
                    sql.execSQL("UPDATE shopping_items SET categoryId=? WHERE productId=?", arrayOf(category, id))
                }
            }
            "alias" -> {
                val name = change.getString("name")
                val key = itemNameKey(name)
                if (change.getBoolean("remove")) dao.deleteAlias(id, key)
                else dao.insert(UserAlias(key, id, name))
            }
            else -> error("Unknown catalog event")
        }
    }

    private fun mergeCategory(source: String, target: String) {
        for (table in listOf("shopping_items", "purchase_history", "product_preferences")) {
            sql.execSQL("UPDATE $table SET categoryId=? WHERE categoryId=?", arrayOf(target, source))
        }
        sql.execSQL("DELETE FROM user_categories WHERE id=?", arrayOf(source))
    }

    private suspend fun mergeProduct(source: String, target: String) {
        for (table in listOf("shopping_items", "product_set_items")) {
            sql.execSQL("UPDATE $table SET productId=? WHERE productId=?", arrayOf(target, source))
        }
        sql.execSQL("UPDATE purchase_history SET productId=?, groupKey=? WHERE productId=?",
            arrayOf(target, "product:$target", source))
        sql.execSQL("UPDATE voice_corrections SET productId=? WHERE productId=? AND isSet=0", arrayOf(target, source))
        sql.execSQL("INSERT OR IGNORE INTO user_aliases SELECT nameKey, ?, name FROM user_aliases WHERE productId=?",
            arrayOf(target, source))
        dao.deleteAliases(source)
        val prefs = dao.preferences().associateBy { it.productId }
        val old = prefs[source]
        if (old != null) {
            val current = prefs[target] ?: ProductPreference(target)
            dao.save(current.copy(
                preferredName = current.preferredName ?: old.preferredName,
                categoryId = current.categoryId ?: old.categoryId,
                additions = current.additions + old.additions,
                lastAddedAt = listOfNotNull(current.lastAddedAt, old.lastAddedAt).maxOrNull(),
            ))
            dao.deletePreference(source)
        }
        dao.deleteProduct(source)
    }

    private fun rewrite(operation: JSONObject, redirects: Map<String, String>) {
        fun replace(row: JSONObject, field: String) {
            redirects[row.optString(field)]?.let { row.put(field, it) }
        }
        if (operation.getString("type") == "catalog") {
            val previous = operation.optJSONObject("previousNames")
            if (previous != null) {
                for ((source, target) in redirects) {
                    if (previous.has(source)) previous.put(target, previous.remove(source))
                }
            }
            for (change in operation.getJSONArray("changes").objects()) {
                replace(change, "id")
                replace(change, "category")
            }
        } else if (operation.getString("type") == "sets") {
            val change = operation.getJSONObject("change")
            for (row in change.optJSONArray("items")?.objects().orEmpty()) replace(row, "productId")
        } else {
            for (row in operation.listRows()) {
                replace(row, "productId")
                replace(row, "categoryId")
            }
        }
    }
}

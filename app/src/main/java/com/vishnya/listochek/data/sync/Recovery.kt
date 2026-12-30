package com.vishnya.listochek.data.sync

import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONException

internal fun Pending.addedId(): String? = runCatching {
    val op = JSONObject(payload)
    if (op.getString("type") != "add" || op.getString("operationId") != operationId) return null
    val rows = op.getJSONArray("items")
    if (rows.length() != 1 || rows.getJSONObject(0).getBoolean("purchased")) return null
    rows.getJSONObject(0).getString("id")
}.getOrNull()

private fun JSONArray.containsId(id: String) = (0 until length()).any { getString(it) == id }

// Вызывается только внутри транзакции. Повторная проверка после ответа учитывает
// изменения, которые пользователь успел сделать во время сетевого запроса.
internal suspend fun SyncStore.cancellation(head: Pending): List<String>? {
    val queue = queue()
    return try {
        cancellationIds(head, queue)
    } catch (invalid: JSONException) {
        null
    }
}

private fun cancellationIds(head: Pending, queue: List<Pending>): List<String>? {
    val target = head.addedId() ?: return null
    if (queue.firstOrNull() != head) return null
    val remove = mutableListOf(head.operationId)
    var deletion: String? = null
    val undoSources = mutableSetOf<String>()
    for (next in queue.drop(1)) {
        if (next.scope != head.scope || next.awaitingAck || next.failure != null) return null
        val op = JSONObject(next.payload)
        if (op.getString("operationId") != next.operationId) return null
        when (op.getString("type")) {
            "catalog", "sets" -> Unit
            "add" -> {
                val id = next.addedId() ?: return null
                if (id == target) return null
            }
            "patch" -> if (op.getString("id") == target) {
                val fields = op.getJSONObject("fields")
                if (deletion != null || fields.length() == 0 ||
                    fields.keys().asSequence().any { it !in setOf("quantity", "unit", "note") }) return null
                remove += next.operationId
            }
            "clear", "delete" -> {
                val ids = op.optJSONArray("ids") ?: JSONArray().put(op.getString("id"))
                if (ids.containsId(target)) {
                    if (ids.length() != 1 || deletion != null) return null
                    deletion = next.operationId
                    remove += next.operationId
                }
            }
            "order" -> if (op.getJSONArray("ids").containsId(target)) return null
            "undo" -> {
                if (op.getJSONArray("ids").containsId(target) || op.getJSONArray("fresh").containsId(target))
                    return null
                undoSources += op.getString("source")
            }
            else -> return null
        }
    }
    return remove.takeIf { deletion != null && undoSources.none(remove::contains) }
}

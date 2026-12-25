package com.vishnya.listochek.data.sync

import android.content.Context
import androidx.room.withTransaction
import com.vishnya.listochek.data.ShoppingListRepository
import com.vishnya.listochek.data.local.ShoppingListDatabase
import java.io.IOException
import java.util.UUID
import kotlinx.coroutines.CancellationException
import org.json.JSONArray
import org.json.JSONObject

internal interface SyncProvider {
    suspend fun exchange(scope: Scope, operation: JSONObject): JSONObject
}

internal class Rejected(message: String) : Exception(message)
internal enum class Delivery { Sent, Idle, Waiting, Blocked }

internal class SyncEngine(
    context: Context,
    private val db: ShoppingListDatabase,
    private val provider: SyncProvider,
    private val active: () -> Scope?,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private val store = db.syncStore()
    private val items = db.shoppingItemDao()
    private val snapshot = Snapshot(context, db)

    init {
        db.syncScope = active
    }

    suspend fun connect(scope: Scope): Profile = db.withTransaction {
        check(active() == scope)
        store.profile()?.let {
            check(it.scope == scope)
            return@withTransaction it
        }
        check(store.queue().isEmpty())
        val profile = Profile(scope.uid, scope.familyId, scope.membershipId, UUID.randomUUID().toString())
        snapshot.save(profile)
        val catalog = ShoppingListRepository(db).catalog()
        val rows = JSONArray()
        for (row in items.itemsToClear(false)) rows.put(catalog.encode(row))
        val payload = profile.operation("import", profile.importId).put("items", rows)
        check(active() == scope)
        store.insert(profile)
        store.insert(profile.pending(payload))
        profile
    }

    private suspend fun claim(): Pair<Delivery, Pending?> = db.withTransaction {
        val profile = store.profile() ?: return@withTransaction Delivery.Idle to null
        val head = store.head() ?: return@withTransaction Delivery.Idle to null
        if (active() != profile.scope || head.scope != profile.scope || head.failure != null) {
            return@withTransaction Delivery.Blocked to null
        }
        val now = clock()
        if (head.retryAt > now || head.leaseUntil > now) return@withTransaction Delivery.Waiting to null
        if (!profile.ready) {
            check(head.operationId == profile.importId)
            snapshot.verified(profile)
        }
        val leased = head.copy(lease = UUID.randomUUID().toString(), leaseUntil = now + 90_000)
        store.update(leased)
        Delivery.Waiting to leased
    }

    suspend fun deliver(): Delivery {
        val (status, pending) = claim()
        if (pending == null) return status
        return try {
            if (active() != pending.scope) return Delivery.Blocked
            val reply = provider.exchange(pending.scope, JSONObject(pending.payload))
            db.withTransaction {
                if (!owns(pending) || active() != pending.scope) return@withTransaction Delivery.Blocked
                applyReply(pending, reply)
                Delivery.Sent
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: IOException) {
            fail(pending, null)
        } catch (error: Rejected) {
            fail(pending, error.message ?: "rejected")
        }
    }

    private suspend fun owns(pending: Pending) =
        store.profile()?.scope == pending.scope && store.head()?.lease == pending.lease

    private suspend fun fail(pending: Pending, reason: String?): Delivery = db.withTransaction {
        if (!owns(pending) || active() != pending.scope) return@withTransaction Delivery.Blocked
        val delay = (1_000L shl pending.attempts.coerceAtMost(10)).coerceAtMost(900_000L)
        store.update(pending.copy(
            attempts = (pending.attempts + 1).coerceAtMost(11), lease = null, leaseUntil = 0,
            retryAt = clock() + delay, failure = reason,
        ))
        if (reason == null) Delivery.Waiting else Delivery.Blocked
    }

    private suspend fun applyReply(pending: Pending, reply: JSONObject) {
        val profile = requireNotNull(store.profile())
        val ack = reply.getJSONArray("acknowledgements").getJSONObject(0)
        val revision = reply.getLong("revision")
        check(reply.getInt("protocol") == 1 && ack.getString("operationId") == pending.operationId)
        check(revision >= profile.revision && ack.getLong("revision") in 1..revision)
        val aliases = ack.getJSONObject("aliases")
        val local = items.itemsToClear(false).associateBy { it.id }.toMutableMap()
        for (key in aliases.keys()) local[key]?.let { local.putIfAbsent(aliases.getString(key), it) }
        val result = linkedMapOf<String, JSONObject>()
        for (row in reply.getJSONArray("items").objects()) {
            val id = row.getString("id")
            check(UUID.fromString(id).toString() == id && result.put(id, row) == null)
        }
        check(store.acknowledge(pending.operationId, requireNotNull(pending.lease)) == 1)
        // Меняем адреса только у ещё не отправленных операций.
        for (next in store.queue()) {
            check(next.scope == pending.scope && next.lease == null)
            val op = JSONObject(next.payload)
            val id = op.optString("id")
            if (aliases.has(id)) op.put("id", aliases.getString(id))
            op.put("base", revision)
            store.update(next.copy(payload = op.toString()))
            when (op.getString("type")) {
                "delete" -> result.remove(op.getString("id"))
                "add" -> {
                    val row = op.getJSONArray("items").getJSONObject(0)
                    result[row.getString("id")] = row
                }
                "patch" -> {
                    val fields = op.getJSONObject("fields")
                    val row = result[op.getString("id")] ?: continue
                    for (key in fields.keys()) row.put(key, fields.get(key))
                }
                else -> error("Unexpected operation")
            }
        }
        val decoded = result.values.map { it.decode(local[it.getString("id")]) }
        items.clearItems(false)
        for (row in decoded) items.insert(row)
        store.update(profile.copy(revision = revision, ready = true))
    }
}

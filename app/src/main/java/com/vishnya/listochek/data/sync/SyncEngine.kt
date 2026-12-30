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
    suspend fun exchange(profile: Profile, operation: JSONObject): JSONObject
    suspend fun recover(profile: Profile, operation: JSONObject, hash: String): JSONObject =
        throw Rejected("recovery unavailable")
    suspend fun catalog(profile: Profile, operation: JSONObject? = null): JSONObject? = null
    suspend fun sets(profile: Profile, operation: JSONObject? = null): JSONObject? = null
    suspend fun events(scope: Scope, after: Long, through: Long): List<JSONObject> = emptyList()
    fun validateImport(operation: JSONObject) = Unit
}

internal class Rejected(message: String) : Exception(message)
internal enum class Delivery { Sent, Idle, Waiting, Blocked, Recover }
internal enum class SyncConflict { SkippedRows, DeletedEdit, RenameRejected, SetDeleted, SetRename, SetNumbered, ProductUnavailable, Devices, Purchases, Ingredients }

internal class SyncEngine(
    context: Context,
    private val db: ShoppingListDatabase,
    private val provider: SyncProvider,
    private val active: () -> Scope?,
    private val clock: () -> Long = System::currentTimeMillis,
    private val session: () -> Long = { 0 },
    private val conflict: (SyncConflict) -> Unit = {},
) {
    private val repository = ShoppingListRepository(db)
    private val store = db.syncStore()
    private val items = db.shoppingItemDao()
    private val snapshot = Snapshot(context, db)

    init {
        db.syncScope = active
    }

    suspend fun connect(scope: Scope, replace: Profile? = null): Profile {
        val generation = session()
        val current = store.profile()
        val proposed = current?.takeIf { it.scope == scope }
            ?: Profile(scope.uid, scope.familyId, scope.membershipId, UUID.randomUUID().toString())
        check(active() == scope)
        val capability = if (proposed.catalogCursor < 0) provider.catalog(proposed) else null
        if (capability != null) check(capability.getInt("protocol") == 3 && capability.getLong("revision") >= 0)
        val sets = if (proposed.setCursor < 0 && (capability != null || proposed.catalogCursor >= 0))
            provider.sets(proposed) else null
        return db.withTransaction {
            check(active() == scope && session() == generation)
            val profile = connectLocal(scope, replace, proposed, capability, generation)
            if (sets == null || profile.setCursor >= 0) return@withTransaction profile
            check(sets.getInt("protocol") == 4 && sets.getLong("revision") >= 0)
            snapshot.saveRecovery(profile, "sets-" + profile.importId)
            val initialized = profile.copy(setCursor = 0, setTarget = sets.getLong("revision"))
            store.update(initialized)
            val templates = db.productSetDao().all()
            val privateIds = store.privateProducts().toSet()
            val required = templates.flatMap { it.items }.map { it.productId }.toSet().intersect(privateIds)
            if (required.isNotEmpty()) {
                CatalogChanges.read(db.userCatalogDao()).enqueue(store, initialized, required = required)
            }
            for (template in templates) {
                store.enqueueSet(initialized, requireNotNull(setChange(null, template, importing = true)))
            }
            store.enqueueSet(initialized, JSONObject().put("kind", "finish"))
            check(active() == scope && session() == generation)
            initialized
        }
    }

    private suspend fun connectLocal(
        scope: Scope, replace: Profile?, proposed: Profile, capability: JSONObject?, generation: Long,
    ): Profile {
        val start = SyncLog.now()
        check(active() == scope)
        val previous = store.profile()
        if (replace != null) {
            check(previous == replace && previous.scope != scope)
            check(store.queue().all { it.scope == previous.scope })
            if (previous.catalogCursor >= 0) snapshot.detachCatalog(previous)
            if (previous.setCursor >= 0) snapshot.detachSets(previous)
            val slot = store.nextArchiveSlot()
            check(store.archiveProfile(slot) == 1)
            store.archiveQueue(slot)
            store.archiveRedirects(slot)
        } else if (previous != null) {
            check(previous.scope == scope)
            SyncLog.event("profile_restored", "ready=${previous.ready} revision=${previous.revision}")
            if (previous.catalogCursor >= 0) repository.repairFamilyNames(recoverQueue = true)
            return initializeCatalog(previous, capability, generation)
        }
        check(store.queue().isEmpty())
        val profile = proposed
        snapshot.save(profile)
        val catalog = repository.catalog()
        val rows = JSONArray()
        for (row in items.itemsToClear(false)) rows.put(catalog.encode(row))
        val payload = profile.operation("import", profile.importId).put("items", rows)
        provider.validateImport(payload)
        check(active() == scope && session() == generation)
        store.insert(profile)
        val connected = initializeCatalog(profile, capability, generation)
        store.insert(profile.pending(payload))
        SyncLog.event("import_queued", "op=${SyncLog.trace(profile.importId)} replaced=${replace != null}", start)
        return connected
    }

    private suspend fun initializeCatalog(profile: Profile, capability: JSONObject?, generation: Long): Profile {
        if (capability == null || profile.catalogCursor >= 0) return profile
        snapshot.saveRecovery(profile, "catalog-" + profile.importId)
        val initialized = profile.copy(catalogCursor = 0, catalogTarget = capability.getLong("revision"))
        store.update(initialized)
        CatalogChanges.read(db.userCatalogDao()).enqueue(store, initialized)
        check(active() == profile.scope && session() == generation)
        return initialized
    }

    suspend fun observeCatalog(scope: Scope, revision: Long) = db.withTransaction {
        val current = store.profile() ?: return@withTransaction
        if (current.scope == scope && active() == scope && current.catalogCursor >= 0 &&
            revision > current.catalogTarget) store.update(current.copy(catalogTarget = revision))
    }

    suspend fun observeSets(scope: Scope, revision: Long) = db.withTransaction {
        val current = store.profile() ?: return@withTransaction
        if (current.scope == scope && active() == scope && current.setCursor >= 0 &&
            revision > current.setTarget) store.update(current.copy(setTarget = revision))
    }

    private suspend fun pullSets(generation: Long): Delivery? {
        val profile = store.profile() ?: return null
        if (!profile.setsImported || !profile.setsPending || store.head() != null) return null
        if (active() != profile.scope || session() != generation) return Delivery.Blocked
        val reply = requireNotNull(provider.sets(profile))
        return db.withTransaction {
            val current = store.profile() ?: return@withTransaction Delivery.Blocked
            if (current != profile || store.head() != null) return@withTransaction Delivery.Sent
            check(active() == profile.scope && session() == generation)
            val revision = reply.getLong("revision")
            check(reply.getInt("protocol") == 4 && revision >= profile.setTarget)
            val catalog = reply.optLong("catalogRevision")
            if (catalog > profile.catalogCursor) {
                store.update(profile.copy(catalogTarget = maxOf(profile.catalogTarget, catalog)))
            } else {
                db.applySets(reply)
                store.update(profile.copy(setCursor = revision, setTarget = revision))
            }
            check(active() == profile.scope && session() == generation)
            Delivery.Sent
        }
    }

    private suspend fun sendSets(profile: Profile, pending: Pending, operation: JSONObject, generation: Long): Delivery {
        val reply = requireNotNull(provider.sets(profile, operation))
        val reason = reply.optString("conflict")
        val result = db.withTransaction {
            if (!owns(pending) || active() != profile.scope || session() != generation)
                return@withTransaction Delivery.Blocked
            val current = requireNotNull(store.profile())
            val revision = reply.getLong("revision")
            check(reply.getInt("protocol") == 4 && reply.getString("operationId") == pending.operationId)
            check(current.setSequence == profile.setSequence && revision > current.setCursor)
            check(store.acknowledge(pending.operationId, requireNotNull(pending.lease)) == 1)
            val finished = current.setsImported || operation.getJSONObject("change").getString("kind") == "finish"
            val catalog = maxOf(current.catalogTarget, reply.optLong("catalogRevision"))
            val apply = finished && catalog <= current.catalogCursor
            if (apply) db.applySets(reply)
            store.update(current.copy(setSequence = current.setSequence + 1, setsImported = finished,
                setNotice = current.setNotice || reason == "import", catalogTarget = catalog,
                setCursor = if (apply) revision else current.setCursor, setTarget = maxOf(current.setTarget, revision)))
            check(active() == profile.scope && session() == generation)
            Delivery.Sent
        }
        if (result == Delivery.Sent && active() == profile.scope && session() == generation) {
            when (reason) {
                "rename" -> conflict(SyncConflict.SetRename)
                "numbered" -> conflict(SyncConflict.SetNumbered)
                "deleted" -> conflict(SyncConflict.SetDeleted)
                "unavailable" -> conflict(SyncConflict.ProductUnavailable)
                "devices" -> conflict(SyncConflict.Devices)
                "purchases" -> conflict(SyncConflict.Purchases)
                "ingredients" -> conflict(SyncConflict.Ingredients)
            }
        }
        return result
    }

    private suspend fun pullCatalog(generation: Long): Delivery? {
        val profile = store.profile() ?: return null
        if (profile.catalogCursor < 0 || profile.catalogCursor >= profile.catalogTarget) return null
        val head = store.head()
        if (head?.awaitingAck == true || head?.isCatalog == true && head.acceptedRevision == 0L) return null
        if (active() != profile.scope || session() != generation) return Delivery.Blocked
        val reply = requireNotNull(provider.catalog(profile))
        val rejected = db.withTransaction {
            if (active() != profile.scope || session() != generation) return@withTransaction null
            if (store.profile() != profile || store.head()?.awaitingAck == true) return@withTransaction false
            val rejected = CatalogPages(repository).apply(profile, reply)
            check(active() == profile.scope && session() == generation)
            rejected
        } ?: return Delivery.Blocked
        if (rejected && active() == profile.scope && session() == generation) conflict(SyncConflict.RenameRejected)
        return Delivery.Sent
    }

    private suspend fun canRecover(head: Pending): Boolean {
        val target = head.addedId() ?: return false
        return items.findById(target) == null && store.cancellation(head) != null
    }

    private suspend fun claim(generation: Long): Pair<Delivery, Pending?> = db.withTransaction {
        if (session() != generation) return@withTransaction Delivery.Blocked to null
        val profile = store.profile() ?: return@withTransaction Delivery.Idle to null
        val head = store.head() ?: return@withTransaction Delivery.Idle to null
        if (active() != profile.scope || head.scope != profile.scope) {
            return@withTransaction Delivery.Blocked to null
        }
        if (head.acceptedRevision > 0) return@withTransaction Delivery.Waiting to null
        val hash = head.fullHash
        if (head.failure != null && (hash == null || head.failure.startsWith("STOP:") ||
                !profile.ready || !canRecover(head))) {
            return@withTransaction Delivery.Blocked to null
        }
        val now = clock()
        if ((head.retryAt > now && head.failure?.startsWith("FULL:") != true) || head.leaseUntil > now) {
            SyncLog.event("waiting", "retryMs=${(head.retryAt - now).coerceAtLeast(0)} leaseMs=${(head.leaseUntil - now).coerceAtLeast(0)}")
            return@withTransaction Delivery.Waiting to null
        }
        if (!profile.ready && !head.isCatalog) {
            check(head.operationId == profile.importId)
            snapshot.verified(profile)
        }
        val leased = head.copy(lease = UUID.randomUUID().toString(), leaseUntil = now + 90_000,
            failure = hash?.let { "RECOVER:$it" })
        store.update(leased)
        Delivery.Waiting to leased
    }

    suspend fun deliver(): Delivery {
        val generation = session()
        val started = SyncLog.now()
        try {
            pullCatalog(generation)?.let { return it }
            pullSets(generation)?.let { return it }
        } catch (error: IOException) {
            return Delivery.Waiting
        }
        val (status, pending) = claim(generation)
        if (pending == null) return status
        val trace = SyncLog.trace(pending.operationId)
        SyncLog.event("claimed", "op=$trace attempt=${pending.attempts}", started)
        return try {
            if (active() != pending.scope || session() != generation) return Delivery.Blocked
            val profile = requireNotNull(store.profile())
            if (profile.scope != pending.scope || session() != generation) return Delivery.Blocked
            val request = SyncLog.now()
            SyncLog.event("request", "op=$trace sequence=${profile.sequence + 1}")
            val operation = JSONObject(pending.payload)
            if (pending.isSets) return sendSets(profile, pending, operation, generation)
            if (pending.isCatalog) {
                val reply = requireNotNull(provider.catalog(profile, operation))
                return db.withTransaction {
                    if (!owns(pending) || active() != pending.scope || session() != generation)
                        return@withTransaction Delivery.Blocked
                    val current = requireNotNull(store.profile())
                    val accepted = reply.getLong("accepted")
                    val revision = reply.getLong("revision")
                    check(reply.getInt("protocol") == 3 && reply.getString("operationId") == pending.operationId)
                    check(current.catalogSequence == profile.catalogSequence && accepted in 1..revision)
                    // Ответ подтверждает запись в журнал. Результат переименования
                    // узнаём из его собственной ревизии, даже после перезапуска.
                    if (!operation.getBoolean("initial") && operation.getJSONArray("changes").objects()
                            .any { it.getString("kind") == "product" }) {
                        check(accepted > current.catalogCursor)
                        store.update(pending.copy(
                            payload = operation.put("acceptedRevision", accepted).toString(),
                            lease = null, leaseUntil = 0, attempts = 0, retryAt = 0,
                        ))
                    } else check(store.acknowledge(pending.operationId, requireNotNull(pending.lease)) == 1)
                    store.update(current.copy(catalogSequence = current.catalogSequence + 1,
                        catalogTarget = maxOf(current.catalogTarget, revision)))
                    check(active() == pending.scope && session() == generation)
                    Delivery.Sent
                }
            }
            val hash = pending.fullHash
            val reply = if (hash == null) provider.exchange(profile, operation)
                else provider.recover(profile, operation, hash)
            SyncLog.event("reply", "op=$trace revision=${reply.optLong("revision")}", request)
            if (session() != generation || active() != pending.scope) return Delivery.Blocked
            val events = readEvents(profile, reply)
            val applying = SyncLog.now()
            val result = db.withTransaction {
                if (!owns(pending) || active() != pending.scope || session() != generation) return@withTransaction Delivery.Blocked
                check(store.profile()?.copy(catalogTarget = profile.catalogTarget, setTarget = profile.setTarget,
                    setNotice = profile.setNotice) == profile)
                if (reply.has("cancellation")) {
                    check(hash != null)
                    applyCancellation(profile, pending, reply, events)
                } else applyReply(pending, reply, events)
                check(active() == pending.scope && session() == generation)
                Delivery.Sent
            }
            if (reply.has("cancellation")) return result
            val ack = reply.getJSONArray("acknowledgements").getJSONObject(0)
            if (result == Delivery.Sent && session() == generation && active() == pending.scope &&
                (ack.optJSONArray("ignored")?.length() ?: 0) > 0) {
                when (operation.getString("type")) {
                    "add" -> conflict(SyncConflict.ProductUnavailable)
                    "clear", "undo" -> conflict(SyncConflict.SkippedRows)
                    "patch" -> {
                        val fields = operation.getJSONObject("fields")
                        // Покупка и перестановка тоже используют patch.
                        if (!fields.has("purchased") && !fields.has("order")) {
                            conflict(SyncConflict.DeletedEdit)
                        }
                    }
                }
            }
            val opRevision = ack.optLong("revision")
            SyncLog.event("ack", "op=$trace result=$result opRevision=$opRevision " +
                "revision=${reply.optLong("revision")} events=${events.size}", applying)
            result
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: IOException) {
            fail(pending, generation, null)
        } catch (error: Rejected) {
            fail(pending, generation, error.message ?: "rejected")
        }
    }

    private suspend fun owns(pending: Pending) =
        store.profile()?.scope == pending.scope && store.head()?.lease == pending.lease

    private suspend fun fail(pending: Pending, generation: Long, reason: String?): Delivery = db.withTransaction {
        if (!owns(pending) || active() != pending.scope || session() != generation) return@withTransaction Delivery.Blocked
        val delay = (1_000L shl pending.attempts.coerceAtMost(10)).coerceAtMost(900_000L)
        val failure = when {
            pending.fullHash == null -> reason
            reason == null -> pending.failure
            else -> "STOP:${pending.fullHash}"
        }
        val failed = pending.copy(
            attempts = (pending.attempts + 1).coerceAtMost(11), lease = null, leaseUntil = 0,
            retryAt = clock() + delay, failure = failure,
        )
        store.update(failed)
        SyncLog.event("failed", "op=${SyncLog.trace(pending.operationId)} reason=${reason ?: "temporary"} retryMs=$delay")
        when {
            reason == null -> Delivery.Waiting
            failure?.startsWith("FULL:") == true && canRecover(failed) -> Delivery.Recover
            else -> Delivery.Blocked
        }
    }

    private suspend fun readEvents(profile: Profile, reply: JSONObject): List<JSONObject> {
        val start = if (profile.ready) profile.revision else
            reply.getJSONArray("acknowledgements").getJSONObject(0).getLong("revision")
        val through = reply.optLong("eventRevision")
        check(through <= reply.getLong("revision"))
        if (through <= start) return emptyList()
        val started = SyncLog.now()
        return provider.events(profile.scope, start, through).also {
            SyncLog.event("events", "revision=$through count=${it.size}", started)
        }
    }

    suspend fun receive(scope: Scope, reply: JSONObject): Boolean {
        val generation = session()
        val profile = store.profile() ?: return false
        if (!profile.ready || profile.scope != scope || active() != scope) return false
        val revision = reply.getLong("revision")
        if (reply.has("setRevision")) observeSets(scope, reply.getLong("setRevision"))
        if (profile.catalogCursor >= 0 && reply.optLong("catalogRevision") > profile.catalogCursor) return false
        if (revision <= profile.revision) return true
        // Отправитель получит события вместе с подтверждением. Проверяем ещё раз в транзакции.
        if (store.head()?.awaitingAck == true) {
            SyncLog.event("deferred", "revision=$revision")
            return false
        }
        val started = SyncLog.now()
        val events = readEvents(profile, reply)
        val applied = db.withTransaction {
            val current = store.profile() ?: return@withTransaction false
            if (current.scope != scope || current.importId != profile.importId || active() != scope || session() != generation)
                return@withTransaction false
            if (current.catalogCursor >= 0 && reply.optLong("catalogRevision") > current.catalogCursor) return@withTransaction false
            if (revision <= current.revision) return@withTransaction true
            // Пока возможен потерянный ответ, адреса объединённых строк известны только серверу.
            if (store.head()?.awaitingAck == true) return@withTransaction false
            applySnapshot(current, reply, events, null)
            check(session() == generation && active() == scope)
            true
        }
        SyncLog.event("received", "revision=$revision applied=$applied events=${events.size}", started)
        return applied
    }

    private suspend fun applyCancellation(
        profile: Profile,
        pending: Pending,
        reply: JSONObject,
        events: List<JSONObject>,
    ) {
        val proof = reply.getJSONObject("cancellation")
        val target = requireNotNull(pending.addedId())
        check(proof.getString("clientId") == profile.importId &&
            proof.getLong("sequence") == profile.sequence + 1 &&
            proof.getString("hash") == pending.fullHash &&
            proof.getString("operationId") == pending.operationId && proof.getString("id") == target)
        check(reply.getJSONArray("acknowledgements").length() == 0 &&
            reply.getLong("revision") >= profile.revision &&
            reply.getJSONArray("items").objects().none { it.getString("id") == target })
        val ids = requireNotNull(store.cancellation(pending))
        check(items.findById(target) == null)
        snapshot.saveRecovery(profile, pending.operationId)
        check(store.cancelRejected(ids) == ids.size)
        applySnapshot(profile, reply, events, null)
    }

    private suspend fun applyReply(pending: Pending, reply: JSONObject, events: List<JSONObject>) {
        val profile = requireNotNull(store.profile())
        val ack = reply.getJSONArray("acknowledgements").getJSONObject(0)
        val revision = reply.getLong("revision")
        check(reply.getInt("protocol") == 2 && ack.getString("operationId") == pending.operationId)
        check(revision >= profile.revision && ack.getLong("revision") in 1..revision)
        check(store.acknowledge(pending.operationId, requireNotNull(pending.lease)) == 1)
        applySnapshot(profile, reply, events, ack)
    }

    private suspend fun applySnapshot(
        profile: Profile,
        reply: JSONObject,
        events: List<JSONObject>,
        ack: JSONObject?,
    ) {
        check(reply.getInt("protocol") == 2)
        val revision = reply.getLong("revision")
        val aliases = ack?.getJSONObject("aliases") ?: JSONObject()
        val local = items.itemsToClear(false).associateBy { it.id }.toMutableMap()
        val original = local.toMap()
        for (key in aliases.keys()) {
            val target = aliases.getString(key)
            val existing = local[key] ?: continue
            if (target !in local) local[target] = existing
        }
        val result = linkedMapOf<String, JSONObject>()
        for (row in reply.getJSONArray("items").objects()) {
            val id = row.getString("id")
            check(UUID.fromString(id).toString() == id && result.put(id, row) == null)
        }
        val serverRows = result.keys.toSet()
        val history = repository.history
        val provisional = ack?.getString("operationId")
        val cleared = provisional != null && history.find(provisional) == null
        if (provisional != null) history.delete(provisional)
        val before = if (profile.catalogCursor >= 0) CatalogChanges.read(db.userCatalogDao()) else null
        val catalog = FamilyCatalog(repository, profile.catalogCursor >= 0,
            maxOf(profile.catalogTarget, reply.optLong("catalogRevision")) > profile.catalogCursor)
        for (event in events) {
            val at = event.getLong("revision")
            if (at <= profile.revision) continue
            check(at <= revision)
            if (event.has("cancel")) {
                history.delete(event.getString("cancel"))
            } else {
                val id = event.getString("eventId")
                if (cleared && ack.getLong("revision") == at) continue
                val item = event.getJSONObject("item")
                val row = catalog.resolve(item, null, historical = true)
                val purchase = with(repository) {
                    row.purchaseSnapshot(id, event.getLong("time"), item.getString("categoryName"))
                }
                if (history.find(id) == null) history.insert(purchase)
            }
        }
        val links = mutableMapOf<String, String?>()
        val skipped = ack?.optJSONArray("ignored")
        val ignored = if (skipped == null) emptySet() else List(skipped.length()) { skipped.getString(it) }.toSet()
        for (next in store.queue()) {
            check(next.scope == profile.scope && next.lease == null)
            if (next.isCatalog || next.isSets) continue
            val op = JSONObject(next.payload)
            val id = op.optString("id")
            if (aliases.has(id)) op.put("id", aliases.getString(id))
            if (op.getString("type") == "order" && aliases.length() > 0) {
                val ids = op.getJSONArray("ids")
                op.put("ids", JSONArray(List(ids.length()) {
                    val key = ids.getString(it)
                    aliases.optString(key, key)
                }.distinct()))
            }
            op.put("base", revision)
            if (ack != null) store.update(next.copy(payload = op.toString()))
            val target = op.optString("id")
            when (op.getString("type")) {
                "clear" -> {
                    val ids = op.getJSONArray("ids")
                    for (i in 0 until ids.length()) {
                        val key = ids.getString(i)
                        val row = result[key] ?: continue
                        val cutoff = op.getLong("cutoff")
                        if (row.optLong("revision") <= cutoff ||
                            (row.optString("writer") == profile.importId && row.optLong("prior") <= cutoff)) {
                            result.remove(key)
                        }
                    }
                }
                "undo" -> {
                    val ids = op.getJSONArray("ids")
                    val fresh = op.getJSONArray("fresh")
                    for (i in 0 until ids.length()) {
                        val key = ids.getString(i)
                        if (key in result || (op.getString("source") == provisional && key in ignored)) continue
                        val restored = fresh.getString(i)
                        val row = local[restored] ?: continue
                        if (restored !in result) result[restored] = catalog.encode(row)
                    }
                }
                "delete" -> result.remove(target)
                "add" -> {
                    val row = op.getJSONArray("items").getJSONObject(0)
                    result[row.getString("id")] = row
                }
                "order" -> {
                    val ids = op.getJSONArray("ids")
                    val order = List(ids.length()) { ids.getString(it) }.filter(result::containsKey)
                    val slots = result.values.filter { it.getString("id") in order }
                        .map { it.getLong("order") }.sorted()
                    order.forEachIndexed { index, key -> result.getValue(key).put("order", slots[index]) }
                }
                "patch" -> {
                    val fields = op.getJSONObject("fields")
                    val row = result[target] ?: continue
                    for (key in fields.keys()) row.put(key, fields.get(key))
                    if (fields.has("purchased")) links[target] =
                        if (fields.getBoolean("purchased")) next.operationId else null
                }
                else -> error("Unexpected operation")
            }
        }
        val decoded = result.values.sortedWith(compareBy({ it.getLong("order") }, { it.getString("id") })).map { item ->
            val id = item.getString("id")
            val row = catalog.resolve(item, local[id], fromServer = id in serverRows)
            val link = when {
                id in links -> links[id]
                !item.isNull("eventId") -> item.getString("eventId")
                row.currentPurchaseHistoryId == provisional -> null
                else -> row.currentPurchaseHistoryId
            }
            row.copy(currentPurchaseHistoryId = link?.takeIf { row.isPurchased && history.find(it) != null })
        }
        check(active() == profile.scope)
        for (key in local.keys - result.keys) items.delete(key)
        for (row in decoded) {
            val previous = original[row.id]
            if (previous == null) items.insert(row) else if (previous != row) items.update(row)
        }
        // Legacy list rows can introduce a missing product. Bootstrap only those new entries.
        if (before != null) CatalogChanges.read(db.userCatalogDao()).enqueue(store, profile, before, initial = true)
        val latest = requireNotNull(store.profile())
        val target = maxOf(latest.catalogTarget, reply.optLong("catalogRevision"))
        store.update(latest.copy(revision = revision, ready = true, catalogTarget = target,
            setTarget = maxOf(latest.setTarget, reply.optLong("setRevision")),
            sequence = profile.sequence + if (ack == null) 0 else 1))
    }
}

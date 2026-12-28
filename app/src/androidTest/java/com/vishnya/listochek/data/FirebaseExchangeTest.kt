package com.vishnya.listochek.data

import androidx.test.platform.app.InstrumentationRegistry
import com.google.android.gms.tasks.Task
import com.google.firebase.FirebaseApp
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.functions.FirebaseFunctions
import com.vishnya.listochek.BuildConfig
import com.vishnya.listochek.data.local.ShoppingListDatabase
import com.vishnya.listochek.data.sync.*
import java.io.IOException
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test

class FirebaseExchangeTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val clients = mutableListOf<Client>()

    private suspend fun <T> Task<T>.await(): T = suspendCancellableCoroutine { continuation ->
        addOnCompleteListener {
            if (it.isSuccessful) continuation.resume(it.result)
            else continuation.resumeWithException(requireNotNull(it.exception))
        }
    }

    private inner class Client(host: String) {
        val name = UUID.randomUUID().toString()
        val app = FirebaseApp.initializeApp(context, FirebaseApp.getInstance().options, name)
        val auth = FirebaseAuth.getInstance(app).apply { useEmulator(host, 9099) }
        val firestore = FirebaseFirestore.getInstance(app).apply { useEmulator(host, 8080) }
        val functions = FirebaseFunctions.getInstance(app, "me-west1").apply { useEmulator(host, 5001) }
        val provider = FirebaseSyncProvider(auth, functions, firestore)
        val db = ShoppingListDatabase.open(context, "$name.db")
        val repo = ShoppingListRepository(db)
        val messages = Channel<JSONObject>(Channel.UNLIMITED)
        var scope: Scope? = null
        var unsubscribe: (() -> Unit)? = null
        var loseReply = false
        var loseProof = false
        val conflicts = mutableListOf<SyncConflict>()
        var now = 1000L
        val engine = SyncEngine(context, db, object : SyncProvider by provider {
            override suspend fun recover(profile: Profile, operation: JSONObject, hash: String): JSONObject {
                val reply = provider.recover(profile, operation, hash)
                if (loseProof) {
                    loseProof = false
                    throw IOException("proof lost after commit")
                }
                return reply
            }

            override suspend fun exchange(profile: Profile, operation: JSONObject): JSONObject {
                val reply = provider.exchange(profile, operation)
                if (loseReply) {
                    loseReply = false
                    throw IOException("reply lost after commit")
                }
                return reply
            }
        }, { scope?.takeIf { it.uid == auth.currentUser?.uid } }, clock = { now },
            conflict = { conflicts.add(it) })

        suspend fun family(action: String, vararg fields: Pair<String, Any>): JSONObject {
            val response = functions.getHttpsCallable("family").withTimeout(25, TimeUnit.SECONDS)
                .call(mapOf("action" to action) + fields).await()
            return JSONObject(response.data as Map<*, *>)
        }

        suspend fun connect(family: JSONObject) {
            val uid = requireNotNull(auth.currentUser).uid
            val member = family.getJSONArray("members").objects().single { it.getString("uid") == uid }
            scope = Scope(uid, family.getString("id"), member.getString("membershipId"))
            val profile = engine.connect(requireNotNull(scope))
            assertTrue(Snapshot(context, db).file(profile).exists())
            unsubscribe = provider.listen(profile.scope) { result ->
                result.getOrNull()?.let { messages.trySend(it) }
                result.exceptionOrNull()?.let { messages.close(it) }
            }
            send()
        }

        suspend fun send() {
            while (db.syncStore().head() != null) assertEquals(Delivery.Sent, engine.deliver())
        }

        suspend fun receive(revision: Long) {
            withTimeout(20000) {
                while (db.syncStore().profile()!!.revision < revision) {
                    assertTrue(engine.receive(requireNotNull(scope), messages.receive()))
                }
            }
        }

        suspend fun revision() = db.syncStore().profile()!!.revision
        suspend fun rows() = db.shoppingItemDao().itemsToClear(false)
        suspend fun history() = repo.history.count(0, Long.MAX_VALUE)
        suspend fun close() {
            unsubscribe?.invoke()
            db.syncStore().profile()?.let { Snapshot(context, db).file(it).delete() }
            db.close()
            context.deleteDatabase("$name.db")
            firestore.terminate().await()
            auth.signOut()
            app.delete()
        }
    }

    @Test
    fun concurrentOverflowRecoversWithoutSkippingIndependentOperations() = runBlocking {
        assumeTrue(BuildConfig.DEMO)
        check(FirebaseApp.getInstance().options.projectId == "demo-listochek")
        val host = BuildConfig::class.java.getField("EMULATOR_HOST").get(null) as String
        val a = Client(host)
        val b = Client(host)
        try {
            withTimeout(120000) {
                val email = "${a.name}@example.org"
                val password = UUID.randomUUID().toString()
                a.auth.createUserWithEmailAndPassword(email, password).await()
                b.auth.signInAnonymously().await()
                val family = a.family("create", "epoch" to "").getJSONObject("family")
                val dao = a.db.shoppingItemDao()
                a.repo.addItem("Молоко")
                val original = a.rows().single()
                repeat(198) {
                    dao.insert(original.copy(id = UUID.randomUUID().toString(), productId = null,
                        displayName = "Товар $it", nameKey = "товар $it", sortKey = it.toLong() + 1))
                }
                a.connect(family)
                val ticket = a.family("invite", "membershipId" to a.scope!!.membershipId,
                    "revision" to family.getLong("revision")).getJSONObject("invitation").getString("token")
                val preview = b.family("preview", "token" to ticket).getJSONObject("preview")
                b.connect(b.family("accept", "token" to ticket, "epoch" to "",
                    "name" to preview.getString("name"), "inviter" to preview.getString("inviter"),
                    "memberCount" to preview.getInt("memberCount")).getJSONObject("family"))
                a.receive(b.revision())
                assertEquals(199, b.rows().size)
                val extra = (a.repo.addItem("Лишний товар") as ItemWriteResult.Saved).item
                b.repo.addItem("Хлеб")
                val store = a.db.syncStore()
                val before = store.profile()!!
                b.send()
                assertEquals(Delivery.Blocked, a.engine.deliver())
                val rejected = store.head()!!
                assertNotNull(rejected.fullHash)
                assertEquals(200, a.rows().size)
                assertEquals(before, store.profile())
                a.repo.editItem(extra.id, extra.displayName, "2", "шт", "проверка")
                a.repo.setPurchased(original.id, true)
                val deleted = a.repo.deleteItem(extra.id)!!
                a.repo.editItem(original.id, original.displayName, "3", "л", "")
                val queue = store.queue()
                assertEquals(listOf("add","patch","patch","clear","patch"),
                    queue.map { JSONObject(it.payload).getString("type") })
                a.loseProof = true
                assertEquals(Delivery.Waiting, a.engine.deliver())
                assertEquals(queue.map { it.payload }, store.queue().map { it.payload })
                assertEquals(before.sequence, store.profile()!!.sequence)
                a.now += 10000
                val parallel = async { a.engine.deliver() }
                val recovery = a.engine.deliver()
                val results = listOf(recovery, parallel.await())
                assertTrue(Delivery.Sent in results)
                assertTrue(results.all { it == Delivery.Sent || it == Delivery.Waiting })
                val remaining = store.queue()
                assertEquals(queue.filterIndexed { index, _ -> index == 2 || index == 4 }.map { it.operationId },
                    remaining.map { it.operationId })
                assertEquals(before.sequence, store.profile()!!.sequence)
                val backup = java.io.File(context.noBackupFilesDir, "recovery-${rejected.operationId}.json")
                assertTrue(backup.exists())
                backup.delete()
                assertEquals(200, a.rows().size)
                assertTrue(runCatching { a.repo.restoreItem(deleted) }.exceptionOrNull() is FamilyListFull)
                assertEquals(remaining, store.queue())
                a.send()
                b.receive(a.revision())
                assertEquals(before.sequence + 2, store.profile()!!.sequence)
                assertEquals(1, a.history())
                assertEquals(1, b.history())
                assertEquals("3", a.rows().single { it.id == original.id }.quantity)
                assertEquals(a.rows().map { it.id }, b.rows().map { it.id })
                assertTrue(store.queue().isEmpty())
                assertTrue(b.db.syncStore().queue().isEmpty())
                b.repo.deleteItem(b.rows().last { it.id != original.id }.id)
                b.send()
                a.receive(b.revision())
                assertTrue(a.repo.restoreItem(deleted) is ItemWriteResult.Saved)
                val restored = a.rows().single { it.displayName == extra.displayName }
                assertNotEquals(extra.id, restored.id)
                assertTrue(a.repo.restoreItem(deleted) is ItemWriteResult.Duplicate)
                a.send()
                b.receive(a.revision())
                assertEquals(a.rows().map { it.id }, b.rows().map { it.id })
                assertEquals(1, b.history())
            }
        } finally {
            a.close()
            b.close()
        }
    }

    @Test
    fun twoMembersAndSecondDevice() = runBlocking {
        assumeTrue(BuildConfig.DEMO)
        val options = FirebaseApp.getInstance().options
        check(options.projectId == "demo-listochek")
        val host = BuildConfig::class.java.getField("EMULATOR_HOST").get(null) as String
        fun client() = Client(host).also(clients::add)
        val a = client()
        val b = client()
        val c = client()
        try {
            withTimeout(120000) {
                val email = "${a.name}@example.org"
                val password = UUID.randomUUID().toString()
                a.auth.createUserWithEmailAndPassword(email, password).await()
                b.auth.signInAnonymously().await()
                c.auth.signInWithEmailAndPassword(email, password).await()
                a.repo.addItem("Молоко")
                b.repo.addItem("Хлеб")
                c.repo.addItem("Молоко")
                val initial = a.family("create", "epoch" to "").getJSONObject("family")
                a.connect(initial)
                val ticket = a.family("invite", "membershipId" to a.scope!!.membershipId,
                    "revision" to initial.getLong("revision")).getJSONObject("invitation").getString("token")
                val preview = b.family("preview", "token" to ticket).getJSONObject("preview")
                val joined = b.family("accept", "token" to ticket, "epoch" to "",
                    "name" to preview.getString("name"), "inviter" to preview.getString("inviter"),
                    "memberCount" to preview.getInt("memberCount")).getJSONObject("family")
                b.connect(joined)
                a.receive(b.revision())
                c.connect(a.family("get").getJSONObject("family"))
                assertEquals(a.scope, c.scope)
                assertNotEquals(a.db.syncStore().profile()!!.importId, c.db.syncStore().profile()!!.importId)
                assertEquals(2, a.rows().size)
                assertEquals(a.rows().map { it.id }, b.rows().map { it.id })
                assertEquals(a.rows().map { it.id }, c.rows().map { it.id })
                val new = (a.repo.addItem("Экзотический тестовый фрукт") as ItemWriteResult.Saved).item
                a.send()
                b.receive(a.revision())
                assertEquals(1, b.db.userCatalogDao().products().count { it.name == new.displayName })
                b.repo.editItem(new.id, new.displayName, "3", "кг", "спелый")
                b.send()
                a.receive(b.revision())
                assertEquals("3", a.rows().first().quantity)
                a.repo.moveItem(new.id, a.rows().last().id)
                a.send()
                b.receive(a.revision())
                assertEquals(new.id, b.rows().last().id)
                assertEquals("3", b.rows().last().quantity)
                a.repo.setPurchased(new.id, true)
                a.loseReply = true
                assertEquals(Delivery.Waiting, a.engine.deliver())
                a.now += 1000
                a.send()
                b.receive(a.revision())
                assertEquals(1, a.history())
                assertEquals(1, b.history())
                val event = a.rows().last().currentPurchaseHistoryId
                assertNotNull(event)
                assertEquals(event, b.rows().last().currentPurchaseHistoryId)
                b.repo.setPurchased(new.id, false)
                b.send()
                a.receive(b.revision())
                assertEquals(0, a.history())
                assertEquals(0, b.history())
                b.firestore.disableNetwork().await()
                b.repo.editItem(new.id, new.displayName, "5", "кг", "спелый")
                a.repo.setPurchased(new.id, true)
                a.send()
                a.repo.setPurchased(new.id, false)
                a.send()
                a.repo.setPurchased(new.id, true)
                a.send()
                b.firestore.enableNetwork().await()
                b.receive(a.revision())
                assertEquals("5", b.rows().last().quantity)
                assertEquals(1, b.history())
                b.send()
                a.receive(b.revision())
                assertEquals("5", a.rows().last().quantity)
                c.receive(a.revision())
                assertEquals(1, c.history())
                assertEquals("3", c.repo.history.find(c.rows().last().currentPurchaseHistoryId!!)!!.quantity)
                b.repo.deletePurchase(b.rows().last().currentPurchaseHistoryId!!)
                assertTrue(b.db.syncStore().queue().isEmpty())
                a.repo.addItem("Соль")
                a.send()
                b.receive(a.revision())
                assertEquals(0, b.history())
                assertTrue(b.db.syncStore().queue().isEmpty())
                val dialog = a.repo.startNewSheet() as NewSheetResult.ConfirmationRequired
                val independent = (b.repo.addItem("Новый товар") as ItemWriteResult.Saved).item
                b.send()
                a.receive(b.revision())
                val cleared = a.repo.startNewSheet(selection = dialog.selection) as NewSheetResult.Cleared
                assertEquals(4, cleared.deleted.size)
                assertEquals(independent.id, a.rows().single().id)
                assertEquals(1, a.db.syncStore().queue().size)
                a.loseReply = true
                assertEquals(Delivery.Waiting, a.engine.deliver())
                a.now += 1000
                a.send()
                b.receive(a.revision())
                assertEquals(independent.id, b.rows().single().id)
                assertEquals(4, a.repo.restoreItems(cleared.deleted).restoredCount)
                a.loseReply = true
                assertEquals(Delivery.Waiting, a.engine.deliver())
                a.now += 1000
                a.send()
                b.receive(a.revision())
                assertEquals(5, b.rows().size)
                assertEquals(1, a.history())
                assertEquals(0, b.history())
                val carry = a.repo.startNewSheet() as NewSheetResult.ConfirmationRequired
                val moved = a.repo.startNewSheet(selection = carry.selection, carry = true) as NewSheetResult.Cleared
                assertEquals(1, moved.deleted.size)
                assertEquals(4, a.rows().size)
                assertEquals(1, a.repo.restoreItems(moved.deleted).restoredCount)
                assertEquals(2, a.db.syncStore().queue().size)
                a.send()
                b.receive(a.revision())
                assertEquals(5, b.rows().size)
                assertEquals(1, a.history())
                // Участник меняет количество, пока другой телефон хранит очистку и её отмену.
                val target = a.rows().first { !it.isPurchased }
                val deletion = requireNotNull(a.repo.deleteItem(target.id))
                assertEquals(ItemWriteResult.Saved::class, a.repo.restoreItem(deletion)::class)
                b.repo.editItem(target.id, target.displayName, "7", "шт.", "")
                b.send()
                a.send()
                b.receive(a.revision())
                assertEquals(5, a.rows().size)
                assertEquals("7", a.rows().single { it.id == target.id }.quantity)
                assertEquals(a.rows().map { it.id }, b.rows().map { it.id })
                assertEquals(1, a.history())

                // B видит удаление и добавляет товар заново. A ещё не получил новую строку.
                val removed = requireNotNull(a.repo.deleteItem(target.id))
                a.send()
                b.receive(a.revision())
                assertFalse(b.rows().any { it.id == target.id })
                val replacement = (b.repo.addItem(target.displayName) as ItemWriteResult.Saved).item
                assertNotEquals(target.id, replacement.id)
                b.repo.editItem(replacement.id, target.displayName, "9", "шт.", "")
                b.send()
                a.conflicts.clear()
                assertTrue(a.repo.restoreItem(removed) is ItemWriteResult.Saved)
                a.loseReply = true
                assertEquals(Delivery.Waiting, a.engine.deliver())
                assertTrue(a.conflicts.isEmpty())
                a.now += 1000
                a.send()
                b.receive(a.revision())
                assertEquals(listOf(SyncConflict.SkippedRows), a.conflicts)
                for (client in listOf(a, b)) {
                    val row = client.rows().single { it.displayName == target.displayName }
                    assertEquals(replacement.id, row.id)
                    assertEquals("9", row.quantity)
                }

                // B сохранил правку до получения снимка. Сервер уже принял удаление.
                val deleted = requireNotNull(a.repo.deleteItem(replacement.id))
                a.send()
                b.repo.editItem(replacement.id, replacement.displayName, "12", "шт.", "")
                assertTrue(a.repo.restoreItem(deleted) is ItemWriteResult.Saved)
                a.send()
                b.conflicts.clear()
                b.loseReply = true
                assertEquals(Delivery.Waiting, b.engine.deliver())
                assertTrue(b.conflicts.isEmpty())
                b.now += 1000
                b.send()
                a.receive(b.revision())
                assertEquals(listOf(SyncConflict.DeletedEdit), b.conflicts)
                val restored = a.rows().single { it.displayName == target.displayName }
                assertNotEquals(replacement.id, restored.id)
                assertEquals("9", restored.quantity)
                assertEquals(restored.id, b.rows().single { it.displayName == target.displayName }.id)
                assertEquals("9", b.rows().single { it.id == restored.id }.quantity)
                assertEquals(ItemWriteResult.Missing,
                    b.repo.editItem(replacement.id, replacement.displayName, "15", "шт.", ""))
                assertTrue(b.db.syncStore().queue().isEmpty())

                b.repo.addItem("До исключения")
                a.family("remove", "membershipId" to a.scope!!.membershipId, "revision" to joined.getLong("revision"),
                    "target" to b.scope!!.membershipId)
                assertEquals(Delivery.Blocked, b.engine.deliver())
                assertEquals("PERMISSION_DENIED", b.db.syncStore().head()!!.failure)
                assertEquals(1, b.db.syncStore().queue().size)
                val old = b.scope!!
                val current = a.family("get").getJSONObject("family")
                val invite = a.family("invite", "membershipId" to a.scope!!.membershipId,
                    "revision" to current.getLong("revision")).getJSONObject("invitation").getString("token")
                val details = b.family("preview", "token" to invite).getJSONObject("preview")
                val rejoined = b.family("accept", "token" to invite, "epoch" to b.family("get").getString("epoch"),
                    "name" to details.getString("name"), "inviter" to details.getString("inviter"),
                    "memberCount" to details.getInt("memberCount")).getJSONObject("family")
                val member = rejoined.getJSONArray("members").objects().single { it.getString("uid") == old.uid }
                b.scope = old.copy(membershipId = member.getString("membershipId"))
                assertNotEquals(old, b.scope)
                assertEquals(Delivery.Blocked, b.engine.deliver())
                assertTrue(runCatching { b.engine.connect(b.scope!!) }.isFailure)
                assertEquals(old, b.db.syncStore().head()!!.scope)
                assertTrue(b.rows().any { it.displayName == "До исключения" })
                assertFalse(a.rows().any { it.displayName == "До исключения" })

                // Добровольный выход с очередью после подтверждённого импорта в новый профиль.
                val previous = b.db.syncStore().profile()!!
                b.engine.connect(b.scope!!, previous)
                b.send()
                assertEquals(old, b.db.syncStore().archivedQueue(2).single().scope)
                val leaving = (b.repo.addItem("Перед выходом") as ItemWriteResult.Saved).item
                b.family("leave", "membershipId" to b.scope!!.membershipId, "revision" to rejoined.getLong("revision"))
                assertEquals(Delivery.Blocked, b.engine.deliver())
                assertEquals("PERMISSION_DENIED", b.db.syncStore().head()!!.failure)
                assertTrue(b.rows().any { it.id == leaving.id })
                assertTrue(Snapshot(context, b.db).file(previous).delete())

                val pending = (c.repo.addItem("До закрытия") as ItemWriteResult.Saved).item
                val afterLeave = a.family("get").getJSONObject("family")
                a.family("delete", "membershipId" to a.scope!!.membershipId, "revision" to afterLeave.getLong("revision"))
                assertEquals(Delivery.Blocked, c.engine.deliver())
                assertEquals("PERMISSION_DENIED", c.db.syncStore().head()!!.failure)
                assertTrue(c.rows().any { it.id == pending.id })
            }
        } finally {
            clients.forEach { it.close() }
        }
    }
}

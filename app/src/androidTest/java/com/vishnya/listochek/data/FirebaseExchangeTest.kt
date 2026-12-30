package com.vishnya.listochek.data

import androidx.test.platform.app.InstrumentationRegistry
import com.google.android.gms.tasks.Task
import com.google.firebase.FirebaseApp
import com.google.firebase.FirebaseOptions
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.functions.FirebaseFunctions
import com.vishnya.listochek.BuildConfig
import com.vishnya.listochek.data.local.*
import com.vishnya.listochek.data.catalog.CatalogEdits
import com.vishnya.listochek.data.catalog.CategoryChoice
import com.vishnya.listochek.data.input.PurchaseMatcher
import com.vishnya.listochek.data.input.PurchaseDraftRow
import com.vishnya.listochek.data.input.SetMatch
import com.vishnya.listochek.data.input.ingredientRows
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
        // Firebase Auth caches the emulator binding by API key even after FirebaseApp.delete().
        val options = FirebaseOptions.Builder(FirebaseApp.getInstance().options)
            .setApiKey("AIza" + name.replace("-", "") + "000").build()
        val app = FirebaseApp.initializeApp(context, options, name)
        val auth = FirebaseAuth.getInstance(app).apply { useEmulator(host, 9099) }
        val firestore = FirebaseFirestore.getInstance(app).apply { useEmulator(host, 8080) }
        val functions = FirebaseFunctions.getInstance(app, "me-west1").apply { useEmulator(host, 5001) }
        val provider = FirebaseSyncProvider(auth, functions, firestore)
        var db = ShoppingListDatabase.open(context, "$name.db")
        var repo = ShoppingListRepository(db)
        val messages = Channel<JSONObject>(Channel.UNLIMITED)
        var scope: Scope? = null
        var unsubscribe: (() -> Unit)? = null
        var loseReply = false
        var loseProof = false
        var loseCatalog = false
        var loseSets = false
        val conflicts = mutableListOf<SyncConflict>()
        var now = 1000L
        private val transport = object : SyncProvider by provider {
            override suspend fun sets(profile: Profile, operation: JSONObject?): JSONObject? {
                val reply = provider.sets(profile, operation)
                if (loseSets && operation != null) {
                    loseSets = false
                    throw IOException("sets reply lost")
                }
                return reply
            }

            override suspend fun catalog(profile: Profile, operation: JSONObject?): JSONObject? {
                val reply = provider.catalog(profile, operation)
                if (operation != null && loseCatalog) {
                    loseCatalog = false
                    throw IOException("catalog reply lost")
                }
                return reply
            }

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
        }
        private fun newEngine() = SyncEngine(context, db, transport,
            { scope?.takeIf { it.uid == auth.currentUser?.uid } }, clock = { now },
            conflict = { conflicts.add(it) })
        var engine = newEngine()

        suspend fun reopen() {
            db.close()
            db = ShoppingListDatabase.open(context, "$name.db")
            repo = ShoppingListRepository(db)
            engine = newEngine()
            engine.connect(requireNotNull(scope))
        }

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
            while (true) {
                val current = db.syncStore().profile()!!
                if (db.syncStore().head() == null && current.catalogCursor == current.catalogTarget && !current.setsPending) break
                assertEquals(Delivery.Sent, engine.deliver())
            }
        }

        suspend fun receive(revision: Long) {
            withTimeout(20000) {
                while (db.syncStore().profile()!!.revision < revision) {
                    val snapshot = messages.receive()
                    engine.observeCatalog(requireNotNull(scope), snapshot.optLong("catalogRevision"))
                    send()
                    assertTrue(engine.receive(requireNotNull(scope), snapshot))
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
    fun sharedSetsSurviveLostRepliesAndMergeOpenDrafts() = runBlocking {
        assumeTrue(BuildConfig.DEMO)
        check(FirebaseApp.getInstance().options.projectId == "demo-listochek")
        val host = BuildConfig::class.java.getField("EMULATOR_HOST").get(null) as String
        val a = Client(host)
        val b = Client(host)
        try {
            withTimeout(120000) {
                a.auth.signInAnonymously().await()
                b.auth.signInAnonymously().await()
                val family = a.family("create", "epoch" to "").getJSONObject("family")
                fun draft(name: String, alias: String, quantity: String) = ProductSetDraft(
                    name = name, aliases = listOf(alias), ingredients = listOf(
                        IngredientDraft(PurchaseDraftRow("Тыква", "Тыква", quantity, "кг", templateIngredient = true)),
                    ),
                )
                assertEquals(ProductSetSaveResult.Saved, a.repo.saveProductSet(draft("Жужка","Ужин","1")))
                assertEquals(ProductSetSaveResult.Saved, b.repo.saveProductSet(draft("жужка","Суп","1")))
                assertEquals(ProductSetSaveResult.Saved, b.repo.saveProductSet(draft("Жужка (2)","Осень","2")))
                assertEquals(ProductSetSaveResult.Saved, b.repo.saveProductSet(draft("Каша","Завтрак","3")))
                assertEquals(ProductSetSaveResult.Saved, a.repo.saveProductSet(draft("Каша","Утро","4")))
                a.connect(family)
                val ticket = a.family("invite", "membershipId" to a.scope!!.membershipId,
                    "revision" to family.getLong("revision")).getJSONObject("invitation").getString("token")
                val preview = b.family("preview", "token" to ticket).getJSONObject("preview")
                b.connect(b.family("accept", "token" to ticket, "epoch" to "",
                    "name" to preview.getString("name"), "inviter" to preview.getString("inviter"),
                    "memberCount" to preview.getInt("memberCount")).getJSONObject("family"))
                suspend fun Client.pull(other: Client) {
                    val profile = other.db.syncStore().profile()!!
                    engine.observeCatalog(scope!!, profile.catalogCursor)
                    engine.observeSets(scope!!, profile.setCursor)
                    send()
                }
                val setId = a.db.productSetDao().all().single { it.set.name == "Жужка" }.set.id
                suspend fun Client.template() = db.productSetDao().all().single { it.set.id == setId }
                a.pull(b)
                assertTrue(b.db.productSetDao().all().any { it.set.name == "Каша (2)" })
                b.reopen()
                assertTrue(b.repo.consumeSetNotice())
                assertFalse(b.repo.consumeSetNotice())
                assertEquals(setOf("Ужин","Суп"), a.template().aliases.map { it.name }.toSet())
                assertEquals(a.template().set.id, b.template().set.id)
                assertEquals(a.template().items.single().productId, b.template().items.single().productId)
                val original = ProductSetDraft(a.template())
                val frozen = SetMatch(a.template()).ingredientRows(emptyList()).single()
                val other = ProductSetDraft(b.template())
                val modified = other.copy(ingredients = other.ingredients.map { it.copy(row = it.row.copy(note = "свежая")) },
                    aliases = other.aliases + "Тыквенный суп")
                assertEquals(ProductSetSaveResult.Saved, b.repo.saveProductSet(modified, other))
                b.send()
                a.pull(b)
                assertEquals("", frozen.note)
                assertEquals("свежая", a.template().items.single().note)
                val updated = original.copy(ingredients = original.ingredients.map { it.copy(row = it.row.copy(quantity = "2")) })
                assertEquals(ProductSetSaveResult.Saved, a.repo.saveProductSet(updated, original))
                a.loseSets = true
                assertEquals(Delivery.Waiting, a.engine.deliver())
                val queue = a.db.syncStore().queue()
                a.reopen()
                assertEquals(queue, a.db.syncStore().queue())
                a.now += 1000
                a.send()
                b.pull(a)
                assertEquals("2", b.template().items.single().quantity)
                assertEquals("свежая", b.template().items.single().note)
                assertTrue(b.template().aliases.any { it.name == "Тыквенный суп" })
                suspend fun Client.rename(name: String) {
                    val current = ProductSetDraft(template())
                    assertEquals(ProductSetSaveResult.Saved, repo.saveProductSet(current.copy(name = name), current))
                }
                a.rename("Густой суп")
                a.rename("Тыквенный обед")
                assertTrue(a.template().aliases.any { it.name == "Густой суп" })
                assertTrue(a.db.syncStore().queue().all {
                    JSONObject(it.payload).getJSONObject("change").getJSONArray("aliases").length() == 0
                })
                b.rename("Суп дня")
                b.send()
                a.loseSets = true
                assertEquals(Delivery.Waiting, a.engine.deliver())
                a.reopen()
                a.now += 1000
                a.send()
                b.pull(a)
                val expected = setOf("Ужин", "Суп", "Тыквенный суп", "Жужка", "Суп дня", "Густой суп")
                for (client in listOf(a, b)) {
                    val result = client.template()
                    assertEquals("Тыквенный обед", result.set.name)
                    assertEquals(expected, result.aliases.map { it.name }.toSet())
                    assertEquals(expected.size, result.aliases.size)
                    assertEquals("2", result.items.single().quantity)
                }
                a.rename("Свободное имя")
                val otherSet = b.db.productSetDao().all().first { it.set.id != setId }
                val otherDraft = ProductSetDraft(otherSet)
                assertEquals(ProductSetSaveResult.Saved, b.repo.saveProductSet(
                    otherDraft.copy(name = "Свободное имя"), otherDraft))
                b.send()
                a.send()
                b.pull(a)
                assertEquals("Тыквенный обед", a.template().set.name)
                assertEquals(expected, a.template().aliases.map { it.name }.toSet())
                assertTrue(a.repo.addPurchases(listOf(frozen.toAddition())) is PurchaseGroupResult.Saved)
                a.send()
                assertEquals("1", a.rows().single().quantity)
                b.repo.deleteProductSet(b.template().set.id)
                b.send()
                a.pull(b)
                assertEquals(ProductSetSaveResult.Deleted, a.repo.saveProductSet(updated, original))
                assertEquals("1", a.rows().single().quantity)
                assertTrue(a.db.productSetDao().all().none { it.set.id == original.id })
                assertTrue(a.db.syncStore().queue().isEmpty())
            }
        } finally {
            a.close()
            b.close()
        }
    }

    @Test
    fun familyCatalogMergesReferencesAndRetriesWithoutSendingPersonalData() = runBlocking {
        assumeTrue(BuildConfig.DEMO)
        check(FirebaseApp.getInstance().options.projectId == "demo-listochek")
        val host = BuildConfig::class.java.getField("EMULATOR_HOST").get(null) as String
        val a = Client(host)
        val b = Client(host)
        try {
            withTimeout(120000) {
                a.auth.signInAnonymously().await()
                b.auth.signInAnonymously().await()
                val family = a.family("create", "epoch" to "").getJSONObject("family")
                val first = (a.repo.addItem("Картофель молодой") as ItemWriteResult.Saved).item
                val duplicate = (b.repo.addItem("картофель   МОЛОДОЙ") as ItemWriteResult.Saved).item
                val localId = duplicate.productId!!
                val canonical = first.productId!!
                a.repo.editItem(first.id, first.displayName, "", "", "",
                    CatalogEdits(CategoryChoice.New("Ферма"), listOf("Ранний урожай")))
                b.repo.editItem(duplicate.id, duplicate.displayName, "", "", "",
                    CatalogEdits(CategoryChoice.New("ФЕРМА"), listOf("Ранний картофель")))
                b.repo.setPurchased(duplicate.id, true)
                val history = b.repo.history.find(b.rows().single().currentPurchaseHistoryId!!)!!
                val sets = b.db.productSetDao()
                val setId = UUID.randomUUID().toString()
                sets.save(ProductSet(setId, "Обед", "обед", 1, 1))
                sets.insertItems(listOf(ProductSetItem(UUID.randomUUID().toString(), setId, localId, "Картофель", null, null, null, 0)))
                b.db.voiceCorrectionDao().save(VoiceCorrection("ru", "картофл", "картофл", localId, 1, "r"))
                b.repo.addItem("Молодая картошка")
                a.connect(family)
                val ticket = a.family("invite", "membershipId" to a.scope!!.membershipId,
                    "revision" to family.getLong("revision")).getJSONObject("invitation").getString("token")
                val preview = b.family("preview", "token" to ticket).getJSONObject("preview")
                b.connect(b.family("accept", "token" to ticket, "epoch" to "",
                    "name" to preview.getString("name"), "inviter" to preview.getString("inviter"),
                    "memberCount" to preview.getInt("memberCount")).getJSONObject("family"))
                a.receive(b.revision())
                assertEquals(2, b.db.userCatalogDao().products().size)
                assertEquals(1, b.db.userCatalogDao().categories().size)
                assertEquals(a.repo.catalog().categoryId(canonical), b.repo.catalog().categoryId(canonical))
                assertEquals(canonical, sets.all().single().ingredients.single().productId)
                assertEquals(canonical, b.db.voiceCorrectionDao().get("ru", "картофл")!!.productId)
                assertNull(a.db.voiceCorrectionDao().get("ru", "картофл"))
                assertEquals(history.copy(productId = canonical, groupKey = "product:$canonical",
                    categoryId = a.repo.catalog().categoryId(canonical)), b.repo.history.find(history.id))
                assertEquals(1L, b.repo.catalog().preference(canonical).additions)
                assertEquals(1L, a.repo.catalog().preference(canonical).additions)
                assertEquals(0L, a.repo.catalog().preference(b.repo.catalog().resolve("Молодая картошка")!!).additions)
                assertEquals(canonical, a.repo.catalog().resolve("Ранний картофель"))
                assertTrue(a.repo.catalogDeletion(canonical)!!.family)
                assertFalse(a.repo.deleteCatalogProduct(canonical))
                val before = b.db.syncStore().profile()!!
                val merged = b.rows().single { it.productId == canonical }
                b.repo.editItem(merged.id, merged.displayName, "", "", "",
                    CatalogEdits(addedAliases = listOf("Для супа"), removedAliases = setOf("ранний урожай")))
                b.loseCatalog = true
                assertEquals(Delivery.Waiting, b.engine.deliver())
                assertEquals(before.catalogSequence, b.db.syncStore().profile()!!.catalogSequence)
                b.now += 1000
                b.send()
                assertEquals(before.catalogSequence + 1, b.db.syncStore().profile()!!.catalogSequence)
                val target = b.db.syncStore().profile()!!.catalogCursor
                a.engine.observeCatalog(a.scope!!, target)
                a.send()
                assertEquals(canonical, a.repo.catalog().resolve("Для супа"))
                assertNull(a.repo.catalog().resolve("Ранний урожай"))
                assertEquals(canonical, a.repo.catalog().resolve("Ранний картофель"))
                assertEquals(b.db.syncStore().profile(), b.engine.connect(b.scope!!))
                assertTrue(b.db.syncStore().queue().isEmpty())

                // A protocol-2 writer sends only a list row after both clients initialized the catalog.
                a.repo.editItem(first.id, "Картофель из деревни", "", "", "")
                assertEquals(canonical, a.repo.catalog().resolve(first.displayName))
                assertTrue(a.repo.catalog().aliases(canonical).any { it.name == first.displayName && it.userDefined })
                val rename = a.db.syncStore().head()!!
                assertTrue(rename.isCatalog)
                assertFalse(rename.payload.contains("\"kind\":\"alias\""))
                a.loseCatalog = true
                assertEquals(Delivery.Waiting, a.engine.deliver())
                a.now += 1000
                a.send()
                b.engine.observeCatalog(b.scope!!, a.db.syncStore().profile()!!.catalogCursor)
                b.send()
                for (client in listOf(a, b)) {
                    val catalog = client.repo.catalog()
                    assertEquals(canonical, catalog.exactUser("Картофель из деревни"))
                    assertEquals("Картофель из деревни", client.rows().single { it.productId == canonical }.displayName)
                    assertEquals(canonical, catalog.resolve(first.displayName))
                    assertEquals(canonical, catalog.resolve("Для супа"))
                    assertEquals(canonical, catalog.resolve("Ранний картофель"))
                    assertEquals(1, client.db.userCatalogDao().aliases().count {
                        it.productId == canonical && it.nameKey == itemNameKey(first.displayName)
                    })
                    assertEquals(2, client.db.userCatalogDao().products().size)
                }
                assertEquals(canonical, sets.all().single().ingredients.single().productId)
                assertEquals(canonical, b.repo.history.find(history.id)!!.productId)
                assertEquals(canonical, b.db.voiceCorrectionDao().get("ru", "картофл")!!.productId)
                assertEquals(1L, b.repo.catalog().preference(canonical).additions)
                val cottage = (a.repo.addItem("Тестовый творог") as ItemWriteResult.Saved).item
                a.repo.editItem(cottage.id, cottage.displayName, "", "", "",
                    CatalogEdits(addedAliases = listOf("Творожок тестовый")))
                a.send()
                b.receive(a.revision())
                val other = (b.repo.addItem("Творог контрольный") as ItemWriteResult.Saved).item
                b.send()
                a.repo.editItem(cottage.id, "Творог контрольный", "", "", "")
                a.send()
                b.receive(a.revision())
                for (client in listOf(a, b)) {
                    val catalog = client.repo.catalog()
                    assertEquals(cottage.productId, catalog.exactUser(cottage.displayName))
                    assertEquals(cottage.displayName, catalog.inputLabel(cottage.productId!!))
                    assertEquals(other.productId, catalog.exactUser("Творог контрольный"))
                    assertEquals(listOf("Творожок тестовый"), catalog.aliases(cottage.productId).map { it.name })
                }

                val builtin = (a.repo.addItem("Молоко") as ItemWriteResult.Saved).item
                val builtinId = builtin.productId!!
                a.repo.editItem(builtin.id, "Молоко для кофе", "", "", "")
                a.send()
                a.repo.editItem(builtin.id, "Молоко для чая", "", "", "")
                a.send()
                b.receive(a.revision())
                assertEquals(builtinId, b.repo.catalog().resolve("Молоко для кофе"))
                assertEquals("Молоко для чая", b.repo.catalog().inputLabel(builtinId))
                assertEquals("Молоко для чая", b.rows().single { it.productId == builtinId }.displayName)
                a.repo.editItem(builtin.id, "Молоко", "", "", "", CatalogEdits(resetBuiltin = true))
                a.send()
                b.receive(a.revision())
                for (client in listOf(a, b)) {
                    val catalog = client.repo.catalog()
                    assertNull(catalog.preference(builtinId).preferredName)
                    assertNull(catalog.preference(builtinId).categoryId)
                    assertEquals(builtinId, catalog.resolve("Молоко для кофе"))
                    assertNull(catalog.resolve("Молоко для чая"))
                    assertEquals(catalog.builtinLabel(builtinId), client.rows().single { it.productId == builtinId }.displayName)
                }

                val legacy = b.db.syncStore().profile()!!
                val original = a.repo.catalog().preference(canonical)
                assertEquals("Картофель из деревни", original.preferredName)
                assertNotNull(original.categoryId)
                val newId = "user:" + UUID.randomUUID()
                val row = b.repo.catalog().encode(merged)
                    .put("id", UUID.randomUUID().toString()).put("productId", newId)
                    .put("name", "Тыква с фермы").put("key", "name:тыква с фермы")
                    .put("categoryId", "other").put("categoryName", "Другое").put("purchased", false)
                val reply = b.provider.exchange(legacy, legacy.operation("add")
                    .put("items", org.json.JSONArray().put(row)))
                assertEquals(legacy.catalogCursor, reply.getLong("catalogRevision"))
                a.receive(reply.getLong("revision"))
                assertEquals(newId, a.rows().single { it.displayName == "Тыква с фермы" }.productId)
                assertEquals(newId, a.repo.catalog().exactUser("Тыква с фермы"))
                assertEquals(original, a.repo.catalog().preference(canonical))
                assertEquals("other", a.repo.catalog().categoryId(newId))
                a.send()
                b.engine.observeCatalog(b.scope!!, a.db.syncStore().profile()!!.catalogCursor)
                b.send()
                assertEquals(newId, b.repo.catalog().exactUser("Тыква с фермы"))
                assertEquals(original.categoryId, b.repo.catalog().preference(canonical).categoryId)
                assertEquals(original.preferredName, b.repo.catalog().preference(canonical).preferredName)
                assertEquals(canonical, b.repo.catalog().resolve("Для супа"))
                assertTrue(a.db.syncStore().queue().isEmpty())

            }
        } finally {
            a.close()
            b.close()
        }
    }

    @Test
    fun conflictingOfflineRenameRestoresBothRowsAfterRestartAndLostReply() = runBlocking {
        assumeTrue(BuildConfig.DEMO)
        check(FirebaseApp.getInstance().options.projectId == "demo-listochek")
        val host = BuildConfig::class.java.getField("EMULATOR_HOST").get(null) as String
        val main = Client(host)
        val offline = Client(host)
        try {
            withTimeout(120000) {
                main.auth.signInAnonymously().await()
                offline.auth.signInAnonymously().await()
                val family = main.family("create", "epoch" to "").getJSONObject("family")
                val original = "Творог домашний"
                val occupied = "Творог особый"
                val aliases = listOf("Творог фермерский", "Творожок фермерский", "Творог деревенский", "Творог свежий")
                val first = (main.repo.addItem(original) as ItemWriteResult.Saved).item
                main.repo.editItem(first.id, original, "2", "шт.", "на завтрак", CatalogEdits(addedAliases = aliases))
                main.connect(family)
                val ticket = main.family("invite", "membershipId" to main.scope!!.membershipId,
                    "revision" to family.getLong("revision")).getJSONObject("invitation").getString("token")
                val preview = offline.family("preview", "token" to ticket).getJSONObject("preview")
                offline.connect(offline.family("accept", "token" to ticket, "epoch" to "",
                    "name" to preview.getString("name"), "inviter" to preview.getString("inviter"),
                    "memberCount" to preview.getInt("memberCount")).getJSONObject("family"))
                main.receive(offline.revision())
                val before = offline.rows().single()
                offline.repo.editItem(first.id, occupied, "2", "шт.", "на завтрак")
                offline.reopen()
                assertEquals(occupied, offline.rows().single().displayName)
                assertEquals(first.productId, offline.repo.catalog().resolve(original))
                val other = (main.repo.addItem(occupied) as ItemWriteResult.Saved).item
                main.repo.editItem(first.id, original, "3", "шт.", "свежий")
                main.send()
                offline.loseCatalog = true
                assertEquals(Delivery.Waiting, offline.engine.deliver())
                offline.now += 1000
                assertEquals(Delivery.Sent, offline.engine.deliver())
                assertTrue(offline.conflicts.isEmpty())
                offline.reopen()
                assertEquals(Delivery.Sent, offline.engine.deliver())
                assertEquals(original, offline.rows().single().displayName)
                val fields = JSONObject(offline.db.syncStore().head()!!.payload).getJSONObject("fields")
                assertEquals(original, fields.getString("name"))
                assertFalse(fields.has("quantity"))
                assertFalse(fields.has("note"))
                offline.send()
                main.receive(offline.revision())
                for (client in listOf(main, offline)) {
                    val rows = client.rows().associateBy { it.id }
                    assertEquals(setOf(first.id, other.id), rows.keys)
                    val restored = rows.getValue(first.id)
                    assertEquals(before.productId, restored.productId)
                    assertEquals(before.sortKey, restored.sortKey)
                    assertEquals(original, restored.displayName)
                    assertEquals(itemNameKey(original), restored.nameKey)
                    assertEquals("3", restored.quantity)
                    assertEquals("свежий", restored.note)
                    assertEquals(occupied, rows.getValue(other.id).displayName)
                    val catalog = client.repo.catalog()
                    assertEquals(aliases.toSet(), catalog.aliases(first.productId).map { it.name }.toSet())
                    assertEquals(other.productId, catalog.resolve(occupied))
                    for (voice in listOf(null, "ru-RU")) {
                        val match = PurchaseMatcher(catalog, "ru-RU", voice).analyze(aliases.first()).single()
                        assertEquals(first.productId, match.productId)
                        assertEquals(original, match.name)
                    }
                    assertEquals(listOf(original), catalog.suggest(aliases.first(), emptyList(), 0)
                        .filter { it.productId == first.productId }.map { it.label })
                    client.reopen()
                    assertEquals(Delivery.Idle, client.engine.deliver())
                    assertTrue(client.db.syncStore().queue().isEmpty())
                }
                assertEquals(listOf(SyncConflict.RenameRejected), offline.conflicts)
                assertTrue(main.conflicts.isEmpty())
            }
        } finally {
            main.close()
            offline.close()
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
                // The new product is committed before its list add can be rejected.
                assertEquals(Delivery.Sent, a.engine.deliver())
                assertEquals(Delivery.Sent, a.engine.deliver())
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
                assertEquals(listOf("catalog", "add"), b.db.syncStore().queue().map { JSONObject(it.payload).getString("type") })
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
                assertEquals(listOf(old, old), b.db.syncStore().archivedQueue(2).map { it.scope })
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

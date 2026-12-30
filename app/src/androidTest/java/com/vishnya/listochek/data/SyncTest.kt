package com.vishnya.listochek.data

import android.database.sqlite.SQLiteDatabase
import androidx.room.withTransaction
import androidx.test.platform.app.InstrumentationRegistry
import com.vishnya.listochek.data.local.ShoppingListDatabase
import com.vishnya.listochek.data.input.PurchaseAddition
import com.vishnya.listochek.data.input.PurchaseDraftRow
import com.vishnya.listochek.data.input.SetIngredientSource
import com.vishnya.listochek.data.sync.*
import java.io.IOException
import java.util.UUID
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.flow.first
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Test

class SyncTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val name = "sync-${UUID.randomUUID()}.db"
    private val scope = Scope("alice", "family", "membership")
    private var active: Scope? = scope
    private var now = 1000L
    private var session = 0L
    private lateinit var db: ShoppingListDatabase
    private val fake = TestProvider()

    private fun open(): SyncEngine {
        db = ShoppingListDatabase.open(context, name)
        return SyncEngine(context, db, fake, { active }, { now }, { session })
    }

    @After
    fun close() {
        if (::db.isInitialized) {
            runBlocking { db.syncStore().profile()?.let { Snapshot(context, db).file(it).delete() } }
            db.close()
        }
        context.deleteDatabase(name)
    }

    @Test
    fun cloudRequiresThreeRevisionsAndAnEmptyOutbox() {
        val profile = Profile(scope.uid, scope.familyId, scope.membershipId, "client", revision = 7,
            ready = true, catalogCursor = 4, catalogTarget = 4, setsImported = true, setCursor = 8, setTarget = 8)
        assertFalse(profile.copy(setsImported = false).confirmedBy(scope, null, 7, 4, 8))
        assertFalse(profile.copy(setTarget = 9).confirmedBy(scope, null, 7, 4, 9))
        assertFalse(profile.confirmedBy(scope, null, 7, 4, null))
        assertFalse(profile.confirmedBy(scope, null, 7, 4, 7))
        assertFalse(profile.confirmedBy(scope, null, 7, 4, 9))
        assertTrue(profile.confirmedBy(scope, null, 7, 4, 8))
        assertFalse(profile.confirmedBy(scope, null, 6, 4, 8))
        assertFalse(profile.confirmedBy(scope, null, 7, 3, 8))
        assertFalse(profile.confirmedBy(scope, null, 7, null, 8))
        assertFalse(profile.copy(catalogCursor = -1).confirmedBy(scope, null, 7, 4, 8))
        assertFalse(profile.copy(catalogTarget = 5).confirmedBy(scope, null, 7, 5, 8))
        assertFalse(profile.confirmedBy(scope, profile.pending(profile.operation("catalog")), 7, 4, 8))
        assertFalse(profile.confirmedBy(scope.copy(uid = "other"), null, 7, 4, 8))
    }

    @Test
    fun importApprovalIsBoundToMembershipAndSession() {
        val first = ImportConsent(null, scope, 1)
        assertEquals(!com.vishnya.listochek.BuildConfig.DEMO, first.requiresApproval(null))
        assertFalse(first.requiresApproval(first))
        val previous = Profile(scope.uid, scope.familyId, scope.membershipId, UUID.randomUUID().toString())
        val next = ImportConsent(previous, scope.copy(uid = "bob"), 2)
        assertTrue(next.requiresApproval(null))
        assertTrue(next.requiresApproval(first))
        assertTrue(next.requiresApproval(next.copy(session = 1)))
        assertTrue(next.requiresApproval(next.copy(target = scope)))
        assertFalse(next.requiresApproval(next))
        assertFalse(ImportConsent(previous, scope, 2).requiresApproval(null))
    }

    @Test
    fun deletedFamilyProductRejectsFrozenPreviewAndDropsPendingCatalogEdit() = runBlocking {
        open()
        val repo = ShoppingListRepository(db)
        val product = "user:" + UUID.randomUUID()
        val profile = Profile(scope.uid, scope.familyId, scope.membershipId, UUID.randomUUID().toString(),
            ready = true, catalogCursor = 2, catalogTarget = 3, setsImported = true, setCursor = 1, setTarget = 2)
        val store = db.syncStore()
        store.insert(profile)
        val catalog = db.userCatalogDao()
        catalog.insert(com.vishnya.listochek.data.local.UserProduct(product, "Тыква"))
        catalog.save(com.vishnya.listochek.data.local.ProductPreference(product, additions = 3))
        catalog.insert(com.vishnya.listochek.data.local.UserAlias("овощ", product, "Овощ"))
        val pending = profile.operation("catalog").put("initial", false).put("changes", JSONArray().put(
            JSONObject().put("kind", "product").put("id", product).put("name", "Тыква новая")))
        store.insert(profile.pending(pending))
        val preview = PurchaseAddition("Тыква", product, sourceSet = SetIngredientSource(
            UUID.randomUUID().toString(), "Обед", UUID.randomUUID().toString(), false))
        val page = JSONObject().put("revision", 3).put("events", JSONArray().put(
            JSONObject().put("kind", "delete").put("id", product)))
        db.withTransaction {
            CatalogPages(repo).apply(profile, JSONObject().put("protocol", 3).put("revision", 3)
                .put("pages", JSONArray().put(page)))
        }
        assertNull(catalog.findProduct(product))
        assertTrue(catalog.aliases().isEmpty())
        assertTrue(catalog.preferences().isEmpty())
        assertTrue(store.queue().isEmpty())
        val result = repo.addPurchases(listOf(preview)) as PurchaseGroupResult.Conflict
        assertTrue(result.unavailable)
        assertTrue(db.shoppingItemDao().itemsToClear(false).isEmpty())
        assertTrue(store.queue().isEmpty())
    }

    @Test
    fun migrateTenKeepsProfileOutboxAndTemplates() = runBlocking {
        val assets = InstrumentationRegistry.getInstrumentation().context.assets
        val schema = assets.open("${ShoppingListDatabase::class.java.name}/10.json").bufferedReader().use { it.readText() }
        val metadata = JSONObject(schema).getJSONObject("database")
        context.getDatabasePath(name).parentFile?.mkdirs()
        SQLiteDatabase.openOrCreateDatabase(context.getDatabasePath(name), null).use { sql ->
            for (entity in metadata.getJSONArray("entities").objects()) {
                val table = entity.getString("tableName")
                sql.execSQL(entity.getString("createSql").replace("${'$'}{TABLE_NAME}", table))
                for (index in entity.optJSONArray("indices")?.objects().orEmpty()) {
                    sql.execSQL(index.getString("createSql").replace("${'$'}{TABLE_NAME}", table))
                }
            }
            val setup = metadata.getJSONArray("setupQueries")
            for (i in 0 until setup.length()) sql.execSQL(setup.getString(i))
            sql.execSQL("INSERT INTO sync_profile VALUES ('alice','family','membership','client',7,1,4,1,5,3,5)")
            sql.execSQL("INSERT INTO sync_outbox VALUES ('op','alice','family','membership','{}',2,100,NULL,0,NULL,1)")
            sql.execSQL("INSERT INTO product_sets VALUES ('s','Обед','обед',1,2)")
            sql.execSQL("INSERT INTO product_set_items VALUES ('i','s','b0001','Чай','1','л','горячий',0)")
            sql.execSQL("INSERT INTO product_set_aliases VALUES ('a','s','Чаепитие','чаепитие')")
            sql.version = 10
        }
        open()
        val profile = db.syncStore().profile()!!
        assertEquals(7L, profile.revision)
        assertEquals(4L, profile.sequence)
        assertEquals(5L, profile.catalogCursor)
        assertEquals(3L, profile.catalogSequence)
        assertEquals(-1L, profile.setCursor)
        assertFalse(profile.setsImported)
        assertEquals(2, db.syncStore().head()!!.attempts)
        val set = db.productSetDao().all().single()
        assertEquals("горячий", set.ingredients.single().note)
        assertEquals("Чаепитие", set.aliases.single().name)
    }

    @Test
    fun migrateNineAndResumeCatalogWithoutRepeatingListImport() = runBlocking {
        val assets = InstrumentationRegistry.getInstrumentation().context.assets
        val schema = assets.open("${ShoppingListDatabase::class.java.name}/9.json").bufferedReader().use { it.readText() }
        val metadata = JSONObject(schema).getJSONObject("database")
        val client = UUID.randomUUID().toString()
        val product = "user:" + UUID.randomUUID()
        context.getDatabasePath(name).parentFile?.mkdirs()
        SQLiteDatabase.openOrCreateDatabase(context.getDatabasePath(name), null).use { sql ->
            for (entity in metadata.getJSONArray("entities").objects()) {
                val table = entity.getString("tableName")
                sql.execSQL(entity.getString("createSql").replace("${'$'}{TABLE_NAME}", table))
                for (index in entity.optJSONArray("indices")?.objects().orEmpty()) {
                    sql.execSQL(index.getString("createSql").replace("${'$'}{TABLE_NAME}", table))
                }
            }
            val setup = metadata.getJSONArray("setupQueries")
            for (i in 0 until setup.length()) sql.execSQL(setup.getString(i))
            sql.execSQL("INSERT INTO sync_profile(uid,familyId,membershipId,importId,revision,ready,sequence,slot) " +
                "VALUES ('alice','family','membership',?,15,1,7,1)", arrayOf(client))
            sql.execSQL("INSERT INTO user_products VALUES (?, 'Чай')", arrayOf(product))
            sql.execSQL("INSERT INTO user_aliases VALUES ('чайок',?,'Чайок')", arrayOf(product))
            sql.execSQL("INSERT INTO product_preferences VALUES (?,NULL,NULL,17,42)", arrayOf(product))
            sql.version = 9
        }
        open()
        val provider = object : SyncProvider by fake {
            val pages = JSONArray()
            override suspend fun catalog(profile: Profile, operation: JSONObject?): JSONObject {
                val reply = JSONObject().put("protocol", 3)
                if (operation != null) {
                    val sequence = profile.catalogSequence + 1
                    assertEquals(pages.length() + 1L, sequence)
                    pages.put(JSONObject().put("revision", sequence).put("events", operation.getJSONArray("changes")))
                    reply.put("accepted", sequence).put("operationId", operation.getString("operationId"))
                } else reply.put("pages", JSONArray(pages.objects().drop(profile.catalogCursor.coerceAtLeast(0).toInt())))
                return reply.put("revision", pages.length())
            }
        }
        val engine = SyncEngine(context, db, provider, { active }, session = { session })
        val profile = engine.connect(scope)
        assertEquals(client, profile.importId)
        assertEquals(7L, profile.sequence)
        assertEquals(15L, profile.revision)
        assertEquals(17L, db.userCatalogDao().preferences().single().additions)
        val queued = db.syncStore().queue().single()
        assertTrue(queued.isCatalog)
        assertFalse(queued.payload.contains("additions"))
        assertEquals(Delivery.Sent, engine.deliver())
        db.close()
        open()
        val resumed = SyncEngine(context, db, provider, { active }, session = { session })
        assertEquals(1L, resumed.connect(scope).catalogSequence)
        assertEquals(Delivery.Sent, resumed.deliver())
        assertEquals(Delivery.Idle, resumed.deliver())
        assertEquals(1L, db.syncStore().profile()!!.catalogCursor)
        assertEquals("Чайок", db.userCatalogDao().aliases().single().name)
        assertEquals(0, fake.calls)
        val remote = "user:" + UUID.randomUUID()
        db.userCatalogDao().insert(com.vishnya.listochek.data.local.UserProduct(remote, "Семейный товар"))
        val previous = db.syncStore().profile()!!
        active = scope.copy(uid = "bob", membershipId = "new")
        resumed.connect(active!!, previous)
        assertTrue(db.syncStore().queue().none { it.payload.contains(remote) })
        assertEquals(17L, db.userCatalogDao().preferences().single().additions)
        assertEquals(previous.copy(slot = 2), db.syncStore().archivedProfile(2))
    }

    @Test
    fun migrationAndRestore() = runBlocking {
        val assets = InstrumentationRegistry.getInstrumentation().context.assets
        val schema = assets.open("${ShoppingListDatabase::class.java.name}/6.json").bufferedReader().use { it.readText() }
        val metadata = JSONObject(schema).getJSONObject("database")
        context.getDatabasePath(name).parentFile?.mkdirs()
        SQLiteDatabase.openOrCreateDatabase(context.getDatabasePath(name), null).use { sql ->
            for (entity in metadata.getJSONArray("entities").objects()) {
                val table = entity.getString("tableName")
                sql.execSQL(entity.getString("createSql").replace("${'$'}{TABLE_NAME}", table))
                for (index in entity.optJSONArray("indices")?.objects().orEmpty()) {
                    sql.execSQL(index.getString("createSql").replace("${'$'}{TABLE_NAME}", table))
                }
            }
            val setup = metadata.getJSONArray("setupQueries")
            for (i in 0 until setup.length()) sql.execSQL(setup.getString(i))
            sql.execSQL("INSERT INTO shopping_items(id,displayName,nameKey,sortKey,isPurchased) VALUES ('id','Чай','чай',-5,1)")
            sql.execSQL("INSERT INTO user_products VALUES ('custom','Чай')")
            sql.execSQL("INSERT INTO user_categories VALUES ('c','Напитки','напитки')")
            sql.execSQL("INSERT INTO user_aliases VALUES ('чайок','custom','Чайок')")
            sql.execSQL("INSERT INTO product_sets VALUES ('s','Завтрак','завтрак',1,1)")
            sql.execSQL("INSERT INTO product_set_items(id,setId,productId,name,position) VALUES ('i','s','custom','Чай',0)")
            sql.execSQL("INSERT INTO purchase_history(id,shoppingItemId,displayName,nameKey,groupKey,categoryId," +
                "purchasedAt,createdAt,updatedAt) VALUES ('h','id','Чай','чай','custom','c',1,1,1)")
            sql.execSQL("UPDATE shopping_items SET currentPurchaseHistoryId = 'h'")
            sql.execSQL("INSERT INTO voice_corrections(language,spellingKey,spelling,productId,updatedAt,revision) " +
                "VALUES ('ru','чяй','чяй','custom',1,'r')")
            sql.version = 6
        }
        val engine = open()
        val expected = db.shoppingItemDao().itemsToClear(false).single()
        assertEquals("id", expected.id)
        assertTrue(expected.isPurchased)
        assertEquals(-5L, expected.sortKey)
        val profile = engine.connect(scope)
        val snapshot = Snapshot(context, db)
        val before = snapshot.verified(profile)
        for (table in listOf("user_aliases", "user_categories", "voice_corrections", "product_sets")) {
            assertEquals(1, before.getJSONArray(table).length())
        }
        db.close()
        val restoredName = "restore-$name"
        val restored = ShoppingListDatabase.open(context, restoredName)
        try {
            Snapshot(context, restored).restore(profile)
            assertEquals(expected, restored.shoppingItemDao().itemsToClear(false).single())
            assertEquals("Чайок", restored.userCatalogDao().aliases().single().name)
            assertEquals("Завтрак", restored.productSetDao().all().single().set.name)
            assertEquals("i", restored.productSetDao().all().single().ingredients.single().id)
            assertEquals("id", restored.purchaseHistoryDao().find("h")!!.shoppingItemId)
        } finally {
            restored.close()
            context.deleteDatabase(restoredName)
        }
        val retry = open()
        snapshot.file(profile).writeText("broken")
        assertTrue(runCatching { retry.deliver() }.isFailure)
        assertEquals(0, fake.calls)
        assertEquals(expected, db.shoppingItemDao().itemsToClear(false).single())
    }

    @Test
    fun atomicQueueRestartAndLostReply() = runBlocking {
        val engine = open()
        val repo = ShoppingListRepository(db)
        val item = (repo.addItem("Молоко") as ItemWriteResult.Saved).item
        val profile = engine.connect(scope)
        val original = Snapshot(context, db).file(profile).readBytes()
        assertEquals(profile, engine.connect(scope))
        assertTrue(runCatching {
            db.withTransaction {
                repo.setPurchased(item.id, true)
                error("rollback")
            }
        }.isFailure)
        assertFalse(db.shoppingItemDao().findById(item.id)!!.isPurchased)
        assertEquals(1, db.syncStore().queue().size)
        fake.loseReply = true
        assertEquals(Delivery.Waiting, engine.deliver())
        assertEquals(Delivery.Waiting, engine.deliver())
        repo.setPurchased(item.id, true)
        db.close()
        val resumed = open()
        assertEquals(2, db.syncStore().queue().size)
        now += 1000
        active = scope.copy(uid = "bob")
        val reopened = ShoppingListRepository(db)
        assertEquals(1, reopened.observeItems().first().size)
        assertEquals(Delivery.Blocked, resumed.deliver())
        assertTrue(runCatching { ShoppingListRepository(db).addItem("Чужой товар") }.isFailure)
        assertEquals(2, db.syncStore().queue().size)
        active = scope.copy(membershipId = "new")
        assertEquals(Delivery.Blocked, resumed.deliver())
        active = scope
        assertEquals(Delivery.Sent, resumed.deliver())
        assertEquals(1, fake.applied)
        assertTrue(db.shoppingItemDao().findById(item.id)!!.isPurchased)
        assertArrayEquals(original, Snapshot(context, db).file(profile).readBytes())
        assertEquals(Delivery.Sent, resumed.deliver())
        assertTrue(db.syncStore().queue().isEmpty())
        assertEquals(2, fake.applied)
        assertTrue(db.syncStore().profile()!!.ready)
        assertEquals(1, Snapshot(context, db).verified(profile).getJSONArray("shopping_items").length())
    }

    @Test
    fun offlineQueueKeepsOrderAcrossRepeatedFailuresAndReopen() = runBlocking {
        var engine = open()
        val repo = ShoppingListRepository(db)
        val item = (repo.addItem("Молоко") as ItemWriteResult.Saved).item
        engine.connect(scope)
        assertEquals(Delivery.Sent, engine.deliver())
        repeat(64) { index ->
            repo.editItem(item.id, item.displayName, (index + 1).toString(), "шт.", "")
        }
        val ids = db.syncStore().queue().map { it.operationId }
        assertEquals(64, ids.size)
        now += 7 * 24 * 60 * 60 * 1000L
        db.close()
        engine = open()
        val store = db.syncStore()
        for ((index, id) in ids.withIndex()) {
            assertEquals(id, store.head()!!.operationId)
            if (index % 8 == 0) {
                fake.loseReply = true
                assertEquals(Delivery.Waiting, engine.deliver())
                val pending = store.head()!!
                assertEquals(id, pending.operationId)
                assertEquals(Delivery.Waiting, engine.deliver())
                now = pending.retryAt
            }
            assertEquals(Delivery.Sent, engine.deliver())
            assertEquals("64", db.shoppingItemDao().findById(item.id)!!.quantity)
        }
        assertEquals(65, fake.applied)
        assertEquals(65L, store.profile()!!.sequence)
        assertTrue(store.queue().isEmpty())
    }

    @Test
    fun inFlightChangesAndLease() = runBlocking {
        val engine = open()
        val repo = ShoppingListRepository(db)
        val item = (repo.addItem("Картошка") as ItemWriteResult.Saved).item
        engine.connect(scope)
        val sharedId = UUID.randomUUID().toString()
        fake.sharedId = sharedId
        val imported = JSONObject(db.syncStore().head()!!.payload).getJSONArray("items").getJSONObject(0)
        assertEquals("builtin:b0001", imported.getString("key"))
        fake.pause = true
        val job = async { engine.deliver() }
        fake.started.await()
        assertEquals(Delivery.Waiting, engine.deliver())
        repo.editItem(item.id, item.displayName, "3", "кг", "новый")
        repo.addItem("Чай")
        fake.resume.complete(Unit)
        assertEquals(Delivery.Sent, job.await())
        assertEquals(2, db.shoppingItemDao().itemsToClear(false).size)
        assertEquals("3", db.shoppingItemDao().findById(sharedId)!!.quantity)
        assertEquals(sharedId, JSONObject(db.syncStore().head()!!.payload).getString("id"))
        assertEquals(2, db.syncStore().queue().size)
        assertEquals(1, fake.calls)
    }

    @Test
    fun newMembershipArchivesPendingWithoutReplayingIt() = runBlocking {
        val engine = open()
        val repo = ShoppingListRepository(db)
        val store = db.syncStore()
        repo.addItem("Хлеб")
        val old = engine.connect(scope)
        repo.addItem("Сыр")
        val queue = store.queue()
        val backup = Snapshot(context, db).file(old)
        val original = backup.readBytes()
        val next = Scope("bob", "other", "new")
        active = next
        assertTrue(runCatching { engine.connect(next) }.isFailure)
        assertEquals(Delivery.Blocked, engine.deliver())
        assertEquals(0, fake.calls)
        assertEquals(queue, store.queue())
        assertTrue(runCatching { engine.connect(next, old.copy(sequence = 1)) }.isFailure)
        val fresh = engine.connect(next, old)
        assertEquals(old.copy(slot = 2), store.archivedProfile(2))
        assertEquals(queue.map { it.copy(slot = 2) }, store.archivedQueue(2))
        assertArrayEquals(original, backup.readBytes())
        val pending = store.queue().single()
        assertEquals(next, pending.scope)
        assertNotEquals(old.importId, fresh.importId)
        assertEquals(fresh.importId, pending.operationId)
        assertEquals(2, JSONObject(pending.payload).getJSONArray("items").length())
        assertEquals(Delivery.Sent, engine.deliver())
        assertEquals(1, fake.calls)
        assertEquals(2, db.shoppingItemDao().itemsToClear(false).size)
        assertEquals(queue.map { it.copy(slot = 2) }, store.archivedQueue(2))
        backup.delete()
        Unit
    }

    @Test
    fun accountChangeDuringReplyAndPermanentError() = runBlocking {
        val engine = open()
        engine.connect(scope)
        fake.pause = true
        val job = async { engine.deliver() }
        fake.started.await()
        active = null
        fake.resume.complete(Unit)
        assertEquals(Delivery.Blocked, job.await())
        assertFalse(db.syncStore().profile()!!.ready)
        assertEquals(1, db.syncStore().queue().size)
        active = scope
        now += 90_001L
        fake.deny = true
        assertEquals(Delivery.Blocked, engine.deliver())
        assertEquals("denied", db.syncStore().head()!!.failure)
        assertEquals(Delivery.Blocked, engine.deliver())
        assertEquals(2, fake.calls)
    }

    @Test
    fun lateSnapshotAfterReturningToSameMembership() = runBlocking {
        val engine = open()
        val repo = ShoppingListRepository(db)
        repo.addItem("Хлеб")
        engine.connect(scope)
        assertEquals(Delivery.Sent, engine.deliver())
        val snapshot = JSONObject(fake.lastReply.toString()).put("revision", 2).put("eventRevision", 2)
        snapshot.put("items", JSONArray())
        fake.pause = true
        val job = async { engine.receive(scope, snapshot) }
        fake.started.await()
        active = null
        session++
        active = scope
        fake.resume.complete(Unit)
        assertFalse(job.await())
        assertEquals(1L, db.syncStore().profile()!!.revision)
        assertEquals("Хлеб", db.shoppingItemDao().itemsToClear(false).single().displayName)
    }

    @Test
    fun lateReplyAfterReturningToSameMembership() = runBlocking {
        val engine = open()
        val profile = engine.connect(scope)
        fake.pause = true
        val job = async { engine.deliver() }
        fake.started.await()
        active = null
        session++
        active = scope
        fake.resume.complete(Unit)
        assertEquals(Delivery.Blocked, job.await())
        assertEquals(profile, db.syncStore().profile())
        assertEquals(1, db.syncStore().queue().size)
        now += 90_001
        assertEquals(Delivery.Sent, engine.deliver())
        assertEquals(1, fake.applied)
        assertTrue(db.syncStore().queue().isEmpty())
    }

    @Test
    fun familyCleanupAndOfflineUndoSurviveRestart() = runBlocking {
        val engine = open()
        val repo = ShoppingListRepository(db)
        val milk = (repo.addItem("Молоко") as ItemWriteResult.Saved).item
        engine.connect(scope)
        assertEquals(Delivery.Sent, engine.deliver())
        repo.setPurchased(milk.id, true)
        val deleted = (repo.startNewSheet() as NewSheetResult.Cleared).deleted
        assertEquals(1, deleted.size)
        assertEquals(1, repo.history.count(0, Long.MAX_VALUE))
        assertTrue(db.shoppingItemDao().itemsToClear(false).isEmpty())
        assertEquals(1, repo.restoreItems(deleted).restoredCount)
        assertEquals(0, repo.restoreItems(deleted).restoredCount)
        val fresh = db.shoppingItemDao().itemsToClear(false).single()
        assertNotEquals(milk.id, fresh.id)
        db.close()
        val resumed = open()
        resumed.connect(scope)
        assertEquals(listOf("patch","clear","undo"), db.syncStore().queue().map {
            JSONObject(it.payload).getString("type")
        })
        assertEquals(fresh, db.shoppingItemDao().itemsToClear(false).single())
        val next = ShoppingListRepository(db)
        val cleared = next.clearPurchased()
        assertEquals(1, cleared.size)
        assertEquals(1, next.history.count(0, Long.MAX_VALUE))
        assertEquals(1, next.restoreItems(cleared).restoredCount)
        val single = next.deleteItem(db.shoppingItemDao().itemsToClear(false).single().id)!!
        assertEquals(1, next.restoreItems(listOf(single)).restoredCount)
        active = null
        assertEquals(Delivery.Blocked, resumed.deliver())
    }

    @Test
    fun upgradeRepairsOnlyLinkedCurrentNamesWithoutQueueOrHistoryChanges() = runBlocking {
        open()
        val repo = ShoppingListRepository(db)
        val first = (repo.addItem("Чай с травами") as ItemWriteResult.Saved).item
        val second = (repo.addItem("Чай с жасмином") as ItemWriteResult.Saved).item
        repo.editItem(first.id, first.displayName, "2", "шт.", "с рынка")
        repo.setPurchased(first.id, true)
        val items = db.shoppingItemDao()
        val saved = items.findById(first.id)!!
        val history = repo.history.find(saved.currentPurchaseHistoryId!!)!!
        val prefs = db.userCatalogDao().preferences()
        val profile = Profile(scope.uid, scope.familyId, scope.membershipId, UUID.randomUUID().toString(),
            ready = true, catalogCursor = 5, catalogTarget = 5)
        db.syncStore().insert(profile)
        val broken = saved.copy(displayName = second.displayName, nameKey = itemNameKey(second.displayName))
        items.update(broken)
        val orphan = broken.copy(id = UUID.randomUUID().toString(), productId = "user:" + UUID.randomUUID(),
            currentPurchaseHistoryId = null, isPurchased = false, sortKey = 100)
        items.insert(orphan)
        db.close()
        val engine = open()
        val restored = ShoppingListRepository(db)
        assertEquals(first.displayName, restored.observeItems().first().single { it.id == first.id }.displayName)
        assertEquals(saved, db.shoppingItemDao().findById(first.id))
        assertEquals(orphan, db.shoppingItemDao().findById(orphan.id))
        assertEquals(history, restored.history.find(history.id))
        assertEquals(prefs, db.userCatalogDao().preferences())
        assertEquals(profile, engine.connect(scope))
        assertEquals(Delivery.Idle, engine.deliver())
        assertTrue(db.syncStore().queue().isEmpty())
        assertEquals(0, fake.calls)
    }

    @Test
    fun listAndCatalogInEitherOrderKeepStableIdsAndNeverRestoreLateNames() = runBlocking {
        val engine = open()
        val repo = ShoppingListRepository(db)
        val known = (repo.addItem("Кофе с орехом") as ItemWriteResult.Saved).item
        val profile = Profile(scope.uid, scope.familyId, scope.membershipId, UUID.randomUUID().toString(),
            ready = true, catalogCursor = 0, catalogTarget = 0)
        val store = db.syncStore()
        store.insert(profile)
        val other = "user:" + UUID.randomUUID()
        val row = repo.catalog().encode(db.shoppingItemDao().findById(known.id)!!)
            .put("productId", other).put("id", UUID.randomUUID().toString())
        val reply = JSONObject().put("protocol", 2).put("revision", 1).put("items", JSONArray().put(row))
        assertTrue(engine.receive(scope, reply))
        assertEquals(other, db.shoppingItemDao().itemsToClear(false).single().productId)
        assertNull(db.userCatalogDao().findProduct(other))
        val renamed = "Кофе с кардамоном"
        val page = JSONObject().put("revision", 1).put("events", JSONArray().put(
            JSONObject().put("kind", "product").put("id", other).put("name", renamed)))
        val catalog = JSONObject().put("protocol", 3).put("revision", 1).put("pages", JSONArray().put(page))
        db.withTransaction { CatalogPages(repo).apply(store.profile()!!, catalog) }
        assertEquals(renamed, db.shoppingItemDao().itemsToClear(false).single().displayName)
        assertTrue(engine.receive(scope, reply.put("revision", 2).put("catalogRevision", 1)))
        assertEquals(renamed, db.shoppingItemDao().itemsToClear(false).single().displayName)
        assertTrue(store.queue().isEmpty())
    }

    @Test
    fun laterOfflineRenameSurvivesEarlierRejectionAndOnlyAcceptedNamesReachList() = runBlocking {
        open()
        val repo = ShoppingListRepository(db)
        val first = (repo.addItem("Чай садовый") as ItemWriteResult.Saved).item
        val product = first.productId!!
        val store = db.syncStore()
        store.insert(Profile(scope.uid, scope.familyId, scope.membershipId, UUID.randomUUID().toString(),
            ready = true, catalogCursor = 0))
        val conflicts = mutableListOf<SyncConflict>()
        val provider = object : SyncProvider by fake {
            val pages = JSONArray()
            val sentNames = mutableListOf<String>()
            override suspend fun catalog(profile: Profile, operation: JSONObject?): JSONObject {
                val result = JSONObject().put("protocol", 3)
                if (operation == null) {
                    result.put("pages", JSONArray(pages.objects().drop(profile.catalogCursor.toInt())))
                } else {
                    val events = JSONArray(operation.getJSONArray("changes").toString())
                    val accepted = if (pages.length() == 0) first.displayName else "Чай летний"
                    for (event in events.objects()) event.put("name", accepted)
                    pages.put(JSONObject().put("revision", pages.length() + 1).put("events", events))
                    result.put("operationId", operation.getString("operationId")).put("accepted", pages.length())
                }
                return result.put("revision", pages.length())
            }

            override suspend fun exchange(profile: Profile, operation: JSONObject): JSONObject {
                val fields = operation.getJSONObject("fields")
                sentNames += fields.getString("name")
                return fake.exchange(profile, operation)
            }
        }
        val engine = SyncEngine(context, db, provider, { active }, conflict = { conflicts.add(it) })
        fake.items.put(repo.catalog().encode(db.shoppingItemDao().findById(first.id)!!))
        repo.editItem(first.id, "Чай занятый", "", "", "")
        repo.editItem(first.id, "Чай летний", "", "", "")
        assertEquals(Delivery.Sent, engine.deliver())
        assertEquals(Delivery.Sent, engine.deliver())
        assertEquals("Чай летний", db.shoppingItemDao().findById(first.id)!!.displayName)
        assertEquals(listOf(SyncConflict.RenameRejected), conflicts)
        assertEquals(Delivery.Sent, engine.deliver())
        assertEquals(listOf(first.displayName), provider.sentNames)
        assertEquals("Чай летний", db.shoppingItemDao().findById(first.id)!!.displayName)
        repeat(3) { assertEquals(Delivery.Sent, engine.deliver()) }
        assertEquals(Delivery.Idle, engine.deliver())
        assertEquals(listOf(first.displayName, "Чай летний"), provider.sentNames)
        assertEquals(listOf(SyncConflict.RenameRejected), conflicts)
        assertEquals(product, repo.catalog().exactUser("Чай летний"))
        assertTrue(store.queue().isEmpty())
    }

    @Test
    fun staleSnapshotAndUnsentEdits() = runBlocking {
        val engine = open()
        val repo = ShoppingListRepository(db)
        val item = (repo.addItem("Хлеб") as ItemWriteResult.Saved).item
        engine.connect(scope)
        assertEquals(Delivery.Sent, engine.deliver())
        val imported = JSONObject(fake.lastReply.toString())
        repo.editItem(item.id, item.displayName, "2", "шт.", "")
        val remote = JSONObject(imported.toString()).put("revision", 2)
        remote.getJSONArray("items").getJSONObject(0).put("note", "свежий")
        assertTrue(engine.receive(scope, remote))
        assertTrue(engine.receive(scope, imported))
        val current = db.shoppingItemDao().findById(item.id)!!
        assertEquals("2", current.quantity)
        assertEquals("свежий", current.note)
        assertEquals(1, db.syncStore().queue().size)
        assertEquals(2L, db.syncStore().profile()!!.revision)
        active = scope.copy(membershipId = "replaced")
        assertFalse(engine.receive(scope, remote.put("revision", 3)))
    }

    @Test
    fun familyLimitCountsPurchasedAndRollsBackWholeGroup() = runBlocking {
        val engine = open()
        val repo = ShoppingListRepository(db)
        val milk = (repo.addItem("Молоко") as ItemWriteResult.Saved).item
        repo.setPurchased(milk.id, true)
        val dao = db.shoppingItemDao()
        val row = dao.findById(milk.id)!!
        db.withTransaction {
            repeat(198) {
                dao.insert(row.copy(id = UUID.randomUUID().toString(), displayName = "Товар $it",
                    nameKey = "товар $it", productId = null, sortKey = it.toLong() + 1,
                    isPurchased = false, currentPurchaseHistoryId = null))
            }
        }
        val historyId = row.currentPurchaseHistoryId!!
        repo.deleteItem(milk.id)
        repo.addItem("Хлеб")
        val cheese = (repo.addItem("Сыр") as ItemWriteResult.Saved).item
        repo.setPurchased(cheese.id, true)
        assertEquals(200, dao.itemsToClear(false).size)
        val set = ProductSetDraft(name = "Завтрак", ingredients = listOf(
            IngredientDraft(PurchaseDraftRow("Чай", "Чай", "", "", null))))
        repo.saveProductSet(set)
        val template = db.productSetDao().all().single()
        engine.connect(scope)
        val store = db.syncStore()
        val removed = repo.deleteItem(cheese.id)!!
        val pear = (repo.addItem("Груша") as ItemWriteResult.Saved).item
        repo.setPurchased(pear.id, true)
        val before = store.queue()
        val rows = dao.itemsToClear(false)
        suspend fun denied(source: String, action: suspend () -> Unit) {
            val failure = runCatching { action() }.exceptionOrNull()
            assertTrue("$source: $failure", failure is FamilyListFull)
            assertEquals(before, store.queue())
            assertEquals(rows, dao.itemsToClear(false))
        }
        denied("keyboard") { repo.addItem("Яблоко") }
        denied("voice") { repo.addPurchases(listOf(PurchaseAddition("Сок", voiceLabel = "Сок"))) }
        denied("set") { repo.addPurchases(listOf(PurchaseAddition("Чай",
            sourceSet = SetIngredientSource(template.set.id, template.set.name,
                template.items.single().id, false)))) }
        denied("history") { repo.repeatPurchases(listOf(historyId)) }
        denied("undo") { repo.restoreItem(removed) }
        val bread = rows.single { it.displayName == "Хлеб" }
        repo.setPurchased(bread.id, true)
        assertTrue(repo.addItem("Хлеб", bread.productId) is ItemWriteResult.Repeated)
        assertEquals(200, dao.itemsToClear(false).size)
        repo.deleteItem(bread.id)
        val prior = store.queue()
        val saved = dao.itemsToClear(false)
        val products = db.userCatalogDao().products()
        val group = listOf("Новинка А", "Новинка Б").map { PurchaseAddition(it) }
        assertTrue(runCatching { repo.addPurchases(group) }.exceptionOrNull() is FamilyListFull)
        assertEquals(prior, store.queue())
        assertEquals(saved, dao.itemsToClear(false))
        assertEquals(products, db.userCatalogDao().products())
        assertTrue(repo.addItem("Яблоко") is ItemWriteResult.Saved)
        assertEquals(200, dao.itemsToClear(false).size)
    }

    @Test
    fun restartDuringRecoveryAndUndoUseOnlyFreshOperations() = runBlocking {
        val engine = open()
        val repo = ShoppingListRepository(db)
        engine.connect(scope)
        engine.deliver()
        val store = db.syncStore()
        val extra = (repo.addItem("Хлеб") as ItemWriteResult.Saved).item
        val head = store.head()!!
        val hash = "a".repeat(64)
        store.update(head.copy(failure = "FULL:$hash", attempts = 1))
        val deleted = repo.deleteItem(extra.id)!!
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        var corrupt = false
        val provider = object : SyncProvider by fake {
            override suspend fun recover(profile: Profile, operation: JSONObject, hash: String): JSONObject {
                started.complete(Unit)
                release.await()
                return JSONObject(fake.lastReply.toString()).put("acknowledgements", JSONArray())
                    .put("cancellation", JSONObject().put("clientId", profile.importId)
                        .put("operationId", head.operationId).put("id", extra.id)
                        .put("sequence", profile.sequence + 1).put("hash", if (corrupt) "wrong" else hash))
            }
        }
        fun recovering() = SyncEngine(context, db, provider, { active }, { now }, { session })
        val inFlight = async { recovering().deliver() }
        started.await()
        assertEquals(Delivery.Waiting, recovering().deliver())
        assertTrue(repo.restoreItem(deleted) is ItemWriteResult.Saved)
        val fresh = db.shoppingItemDao().itemsToClear(false).single()
        assertNotEquals(extra.id, fresh.id)
        val queue = store.queue()
        assertEquals(3, queue.size)
        assertEquals("add", JSONObject(queue.last().payload).getString("type"))
        session++
        release.complete(Unit)
        assertEquals(Delivery.Blocked, inFlight.await())
        assertEquals(queue, store.queue())
        db.close()
        open()
        val resumed = recovering()
        assertEquals(Delivery.Waiting, resumed.deliver())
        now += 90_001
        corrupt = true
        assertTrue(runCatching { resumed.deliver() }.isFailure)
        assertEquals(queue.map { it.payload }, db.syncStore().queue().map { it.payload })
        assertEquals(1L, db.syncStore().profile()!!.sequence)
        now += 90_001
        corrupt = false
        val backup = java.io.File(context.noBackupFilesDir, "recovery-${head.operationId}.json")
        try {
            assertEquals(Delivery.Sent, resumed.deliver())
            assertTrue(backup.exists())
            assertEquals(listOf(queue.last()), db.syncStore().queue())
            assertEquals(Delivery.Sent, resumed.deliver())
            assertEquals(2L, db.syncStore().profile()!!.sequence)
            assertEquals(fresh.id, db.shoppingItemDao().itemsToClear(false).single().id)
            assertTrue(db.syncStore().queue().isEmpty())
        } finally {
            backup.delete()
        }
    }

    @Test
    fun unsafeDependenciesAndUnknownFailurePreserveQueue() = runBlocking {
        val engine = open()
        val repo = ShoppingListRepository(db)
        val milk = (repo.addItem("Молоко") as ItemWriteResult.Saved).item
        engine.connect(scope)
        engine.deliver()
        val store = db.syncStore()
        val extra = (repo.addItem("Хлеб") as ItemWriteResult.Saved).item
        val head = store.head()!!
        val rejected = head.copy(failure = "FULL:" + "a".repeat(64), attempts = 1)
        store.update(rejected)
        repo.moveItem(extra.id, milk.id)
        repo.setPurchased(extra.id, true)
        repo.deleteItem(extra.id)
        val queue = store.queue()
        assertNull(store.cancellation(rejected))
        assertEquals(Delivery.Blocked, engine.deliver())
        assertEquals(queue, store.queue())
        assertEquals(1, repo.history.count(0, Long.MAX_VALUE))
        val clear = queue.last()
        val patch = queue.single { JSONObject(it.payload).optJSONObject("fields")?.has("purchased") == true }
        val order = queue.single { JSONObject(it.payload).getString("type") == "order" }
        for (dependent in listOf(patch, order)) {
            store.cancelRejected(listOf(patch.operationId, order.operationId))
            store.insert(dependent)
            assertNull(store.cancellation(rejected))
        }
        store.cancelRejected(listOf(order.operationId))
        val group = JSONObject(clear.payload).put("ids", JSONArray(listOf(extra.id, milk.id)))
        store.update(clear.copy(payload = group.toString()))
        assertNull(store.cancellation(rejected))
        store.update(clear)
        store.update(rejected.copy(failure = "INVALID_ARGUMENT"))
        val unchanged = store.queue()
        assertEquals(Delivery.Blocked, engine.deliver())
        assertEquals(unchanged, store.queue())
    }

    @Test
    fun oversizedImportPreservesLocalListAndBackup() = runBlocking {
        open()
        val repo = ShoppingListRepository(db)
        val row = (repo.addItem("Молоко") as ItemWriteResult.Saved).item
        val items = db.shoppingItemDao()
        val original = items.findById(row.id)!!
        val first = UUID.randomUUID().toString()
        val legacy = FirebaseSyncProvider(
            com.google.firebase.auth.FirebaseAuth.getInstance(),
            com.google.firebase.functions.FirebaseFunctions.getInstance("me-west1"),
        )
        // Validate the list request locally, without a signed-in account or a capability probe.
        val engine = SyncEngine(context, db, object : SyncProvider by legacy {
            override suspend fun catalog(profile: Profile, operation: JSONObject?): JSONObject? = null
        }, { active })
        val files = context.noBackupFilesDir.listFiles().orEmpty().toSet()
        try {
            db.withTransaction {
                repeat(200) { index ->
                    items.insert(original.copy(id = if (index == 0) first else UUID.randomUUID().toString()))
                }
            }
            assertTrue(runCatching { engine.connect(scope) }.exceptionOrNull() is Rejected)
            assertEquals(201, items.itemsToClear(false).size)
            assertTrue(repo.addItem("Локальная покупка") is ItemWriteResult.Saved)
            assertEquals(202, items.itemsToClear(false).size)
            items.delete(items.itemsToClear(false).first { it.displayName == "Локальная покупка" }.id)
            assertTrue(db.syncStore().queue().isEmpty())
            assertNull(db.syncStore().profile())
            val backup = context.noBackupFilesDir.listFiles().orEmpty().single { it !in files && it.name.startsWith("before-") }
            assertTrue(backup.length() > 32)
            items.delete(first)
            assertEquals(200, items.itemsToClear(false).size)
            engine.connect(scope)
            assertEquals(1, db.syncStore().queue().size)
            assertTrue(backup.exists())
        } finally {
            context.noBackupFilesDir.listFiles().orEmpty().singleOrNull { it !in files && it.name.startsWith("before-") }?.delete()
        }
    }

    private class TestProvider : SyncProvider {
        lateinit var lastReply: JSONObject
        var sharedId: String? = null
        var deny = false
        var calls = 0
        var applied = 0
        var loseReply = false
        var pause = false
        val started = CompletableDeferred<Unit>()
        val resume = CompletableDeferred<Unit>()
        private val receipts = mutableMapOf<String, JSONObject>()
        val items = JSONArray()

        override suspend fun events(scope: Scope, after: Long, through: Long): List<JSONObject> {
            started.complete(Unit)
            resume.await()
            return emptyList()
        }

        override suspend fun exchange(profile: Profile, operation: JSONObject): JSONObject {
            calls++
            if (deny) throw Rejected("denied")
            val id = operation.getString("operationId")
            val receipt = receipts.getOrPut(id) {
                applied++
                val aliases = JSONObject()
                if (operation.has("items")) {
                    for (row in operation.getJSONArray("items").objects()) {
                        sharedId?.let {
                            aliases.put(row.getString("id"), it)
                            row.put("id", it)
                        }
                        items.put(row)
                    }
                } else {
                    val target = items.objects().single { it.getString("id") == operation.getString("id") }
                    val fields = operation.getJSONObject("fields")
                    for (key in fields.keys()) target.put(key, fields.get(key))
                }
                JSONObject().put("operationId", id).put("revision", applied).put("aliases", aliases)
            }
            if (pause) {
                started.complete(Unit)
                resume.await()
            }
            if (loseReply) {
                loseReply = false
                throw IOException("lost reply")
            }
            lastReply = JSONObject().put("protocol", 2).put("revision", applied)
                .put("acknowledgements", JSONArray().put(receipt)).put("items", items)
            return lastReply
        }
    }
}

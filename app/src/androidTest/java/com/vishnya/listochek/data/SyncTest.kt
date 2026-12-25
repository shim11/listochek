package com.vishnya.listochek.data

import android.database.sqlite.SQLiteDatabase
import androidx.room.withTransaction
import androidx.test.platform.app.InstrumentationRegistry
import com.vishnya.listochek.data.local.ShoppingListDatabase
import com.vishnya.listochek.data.sync.*
import java.io.IOException
import java.util.UUID
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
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
    private lateinit var db: ShoppingListDatabase
    private val fake = TestProvider()

    private fun open(): SyncEngine {
        db = ShoppingListDatabase.open(context, name)
        return SyncEngine(context, db, fake, { active }, { now })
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

    private class TestProvider : SyncProvider {
        var sharedId: String? = null
        var deny = false
        var calls = 0
        var applied = 0
        var loseReply = false
        var pause = false
        val started = CompletableDeferred<Unit>()
        val resume = CompletableDeferred<Unit>()
        private val receipts = mutableMapOf<String, JSONObject>()
        private val items = JSONArray()

        override suspend fun exchange(scope: Scope, operation: JSONObject): JSONObject {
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
            return JSONObject().put("protocol", 1).put("revision", applied)
                .put("acknowledgements", JSONArray().put(receipt)).put("items", items)
        }
    }
}

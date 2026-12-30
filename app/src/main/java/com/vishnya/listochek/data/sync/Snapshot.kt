package com.vishnya.listochek.data.sync

import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.util.AtomicFile
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.room.withTransaction
import com.vishnya.listochek.data.local.ShoppingListDatabase
import com.vishnya.listochek.ui.store
import com.vishnya.listochek.ui.voiceStore
import java.io.File
import java.security.MessageDigest
import kotlinx.coroutines.flow.first
import org.json.JSONArray
import org.json.JSONObject

internal class Snapshot(context: Context, private val db: ShoppingListDatabase) {
    private val app = context.applicationContext
    private val tables = listOf(
        "shopping_items", "user_products", "user_categories", "user_aliases", "product_preferences",
        "voice_corrections", "product_sets", "product_set_items", "product_set_aliases", "purchase_history",
    )
    private val settings = mapOf("appearance" to app.store, "voice" to app.voiceStore)
    private val sql get() = db.openHelper.writableDatabase

    private fun header(profile: Profile) = JSONObject()
        .put("schema", 7).put("uid", profile.uid).put("familyId", profile.familyId)
        .put("membershipId", profile.membershipId).put("importId", profile.importId)

    internal fun file(profile: Profile) = File(app.noBackupFilesDir, "before-" + profile.importId + ".json")

    private val recoveryTables = tables + listOf("sync_profile", "sync_outbox", "catalog_redirects", "catalog_private")

    fun saveRecovery(profile: Profile, operationId: String) {
        val target = AtomicFile(File(app.noBackupFilesDir, "recovery-$operationId.json"))
        val data = header(profile).put("operationId", operationId)
        for (table in recoveryTables) data.put(table, rows(table))
        write(target, data)
        val copy = read(target)
        require(copy.toString() == data.toString())
        verifyTables(copy, recoveryTables)
    }

    // Restore the templates present before joining this membership.
    fun detachSets(profile: Profile) {
        val operationId = "sets-" + profile.importId
        val local = read(AtomicFile(File(app.noBackupFilesDir, "recovery-$operationId.json")))
        val expected = header(profile).put("operationId", operationId)
        for (key in expected.keys()) require(local.get(key) == expected.get(key))
        verifyTables(local, recoveryTables)
        val templates = listOf("product_sets", "product_set_items", "product_set_aliases")
        sql.execSQL("DELETE FROM product_sets")
        load(local, templates, sql::execSQL)
        sql.execSQL("DELETE FROM voice_corrections WHERE isSet=1 AND productId NOT IN (SELECT id FROM product_sets)")
    }

    // Restore the pre-family shared layer only. Personal usage and history remain live.
    fun detachCatalog(profile: Profile) {
        val operationId = "catalog-" + profile.importId
        val local = read(AtomicFile(File(app.noBackupFilesDir, "recovery-$operationId.json")))
        val expected = header(profile).put("operationId", operationId)
        for (key in expected.keys()) require(local.get(key) == expected.get(key))
        verifyTables(local, recoveryTables)
        saveRecovery(profile, "archive-" + profile.importId)
        sql.execSQL("DELETE FROM user_aliases")
        sql.execSQL("DELETE FROM user_categories")
        sql.execSQL("UPDATE product_preferences SET preferredName=NULL, categoryId=NULL")
        sql.execSQL("INSERT OR IGNORE INTO catalog_private SELECT id FROM user_products")
        val shared = listOf("user_products", "user_categories", "user_aliases", "product_preferences")
        load(local, shared) { statement, values ->
            val table = statement.substringAfter("INSERT INTO ").substringBefore("(")
            val insert = statement.replace("rowid, ", "").replaceFirst("?, ", "")
            val data = values.copyOfRange(1, values.size)
            if (table == "product_preferences") {
                sql.execSQL(insert.replaceFirst("INSERT INTO", "INSERT OR IGNORE INTO"), data)
                sql.execSQL("UPDATE product_preferences SET preferredName=?, categoryId=? WHERE productId=?",
                    arrayOf(data[1], data[2], data[0]))
            } else {
                sql.execSQL(insert.replaceFirst("INSERT INTO", "INSERT OR REPLACE INTO"), data)
                if (table == "user_products") sql.execSQL("DELETE FROM catalog_private WHERE id=?", arrayOf(data[0]))
            }
        }
        val privateIds = local.getJSONArray("catalog_private")
        for (index in 0 until privateIds.length()) {
            val privateId = privateIds.getJSONArray(index)
            sql.execSQL("INSERT OR IGNORE INTO catalog_private(id) VALUES (?)", arrayOf(privateId.getString(1)))
        }
        sql.execSQL("UPDATE shopping_items SET categoryId='other' WHERE categoryId LIKE 'user:%' " +
            "AND categoryId NOT IN (SELECT id FROM user_categories)")
    }

    // Снимок и данные импорта читаются в одной транзакции Room.
    suspend fun save(profile: Profile) {
        val target = AtomicFile(file(profile))
        if (!target.baseFile.exists()) {
            val data = header(profile)
            for ((name, store) in settings) {
                val prefs = JSONObject()
                for ((key, value) in store.data.first().asMap()) {
                    require(value is String || value is Boolean)
                    prefs.put(key.name, value)
                }
                data.put(name, prefs)
            }
            for (table in tables) data.put(table, rows(table))
            write(target, data)
        }
        verified(profile)
    }

    private fun rows(table: String): JSONArray {
        val rows = JSONArray()
        sql.query("SELECT rowid, * FROM $table ORDER BY rowid").use { cursor ->
            while (cursor.moveToNext()) {
                val values = JSONArray()
                for (i in 0 until cursor.columnCount) {
                    values.put(when (cursor.getType(i)) {
                        Cursor.FIELD_TYPE_NULL -> JSONObject.NULL
                        Cursor.FIELD_TYPE_INTEGER -> cursor.getLong(i)
                        Cursor.FIELD_TYPE_STRING -> cursor.getString(i)
                        else -> error("Unsupported column")
                    })
                }
                rows.put(values)
            }
        }
        return rows
    }

    private fun write(target: AtomicFile, data: JSONObject) {
        val bytes = data.toString().toByteArray()
        val stream = target.startWrite()
        try {
            stream.write(checksum(bytes))
            stream.write(bytes)
            stream.fd.sync()
            target.finishWrite(stream)
        } catch (failure: Throwable) {
            target.failWrite(stream)
            throw failure
        }
    }

    private fun checksum(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes)

    private fun read(target: AtomicFile): JSONObject {
        val bytes = target.readFully()
        require(bytes.size > 32)
        val payload = bytes.copyOfRange(32, bytes.size)
        require(MessageDigest.isEqual(bytes.copyOfRange(0, 32), checksum(payload)))
        return JSONObject(payload.decodeToString())
    }

    internal fun verified(profile: Profile): JSONObject {
        val data = read(AtomicFile(file(profile)))
        val expected = header(profile)
        for (key in expected.keys()) require(data.get(key) == expected.get(key))
        for (name in settings.keys) {
            val prefs = data.getJSONObject(name)
            for (key in prefs.keys()) require(prefs.get(key) is String || prefs.get(key) is Boolean)
        }
        verifyTables(data, tables)
        return data
    }

    private fun verifyTables(data: JSONObject, tables: List<String>) {
        SQLiteDatabase.create(null).use { temporary ->
            temporary.setForeignKeyConstraintsEnabled(true)
            val names = tables.joinToString { "'$it'" }
            sql.query("SELECT sql FROM sqlite_master WHERE sql IS NOT NULL AND type IN ('table','index') " +
                "AND tbl_name IN ($names) ORDER BY type DESC").use { cursor ->
                while (cursor.moveToNext()) temporary.execSQL(cursor.getString(0))
            }
            load(data, tables, temporary::execSQL)
            temporary.rawQuery("PRAGMA integrity_check", null).use {
                check(it.moveToFirst() && it.getString(0) == "ok")
            }
        }
    }

    private fun load(data: JSONObject, tables: List<String>, insert: (String, Array<Any?>) -> Unit) {
        for (table in tables) {
            val rows = data.getJSONArray(table)
            // Recovery files made by Room 10 have the original profile columns.
            val columns = sql.query("SELECT * FROM $table LIMIT 0").use { cursor ->
                val count = if (table == "sync_profile" && rows.length() > 0) rows.getJSONArray(0).length() - 1
                    else cursor.columnCount
                require(count == cursor.columnCount || table == "sync_profile" && count == 11)
                cursor.columnNames.take(count).joinToString()
            }
            for (i in 0 until rows.length()) {
                val row = rows.getJSONArray(i)
                val values = Array<Any?>(row.length()) { index -> row.get(index).takeUnless { it == JSONObject.NULL } }
                val placeholders = values.joinToString { "?" }
                insert("INSERT INTO $table(rowid, $columns) VALUES ($placeholders)", values)
            }
        }
    }

    // Восстановление допускается только в профиле без активной очереди.
    suspend fun restore(profile: Profile) {
        val data = db.withTransaction {
            check(db.syncStore().profile() == null && db.syncStore().queue().isEmpty())
            val snapshot = verified(profile)
            for (table in tables.asReversed()) sql.execSQL("DELETE FROM $table")
            load(snapshot, tables, sql::execSQL)
            snapshot
        }
        for ((name, store) in settings) {
            val prefs = data.getJSONObject(name)
            store.edit { target ->
                target.clear()
                for (key in prefs.keys()) {
                    when (val value = prefs.get(key)) {
                        is String -> target[stringPreferencesKey(key)] = value
                        is Boolean -> target[booleanPreferencesKey(key)] = value
                    }
                }
            }
        }
    }
}

package com.vishnya.listochek.data.sync

import androidx.room.ColumnInfo
import kotlinx.coroutines.flow.Flow
import androidx.room.Dao
import androidx.room.Entity
import androidx.room.Insert
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Update

internal data class Scope(val uid: String, val familyId: String, val membershipId: String)

@Entity(tableName = "sync_profile")
internal data class Profile(
    val uid: String,
    val familyId: String,
    val membershipId: String,
    val importId: String,
    val revision: Long = 0,
    val ready: Boolean = false,
    @ColumnInfo(defaultValue = "0") val sequence: Long = 0,
    @PrimaryKey val slot: Int = 1,
    @ColumnInfo(defaultValue = "-1") val catalogCursor: Long = -1,
    @ColumnInfo(defaultValue = "0") val catalogSequence: Long = 0,
    @ColumnInfo(defaultValue = "0") val catalogTarget: Long = 0,
    @ColumnInfo(defaultValue = "-1") val setCursor: Long = -1,
    @ColumnInfo(defaultValue = "0") val setSequence: Long = 0,
    @ColumnInfo(defaultValue = "0") val setTarget: Long = 0,
    @ColumnInfo(defaultValue = "0") val setsImported: Boolean = false,
    @ColumnInfo(defaultValue = "0") val setNotice: Boolean = false,
) {
    val scope get() = Scope(uid, familyId, membershipId)
    val setsPending get() = setCursor >= 0 && setCursor < setTarget
}

@Entity(tableName = "sync_outbox")
internal data class Pending(
    @PrimaryKey val operationId: String,
    val uid: String,
    val familyId: String,
    val membershipId: String,
    val payload: String,
    val attempts: Int = 0,
    val retryAt: Long = 0,
    val lease: String? = null,
    val leaseUntil: Long = 0,
    val failure: String? = null,
    @ColumnInfo(defaultValue = "1") val slot: Int = 1,
) {
    val scope get() = Scope(uid, familyId, membershipId)
    val fullHash get() = failure?.takeIf {
        it.startsWith("FULL:") || it.startsWith("RECOVER:") || it.startsWith("STOP:")
    }?.substringAfter(':')?.takeIf { it.length == 64 }
    val awaitingAck get() = lease != null || attempts > 0
}

@Entity(tableName = "catalog_redirects", primaryKeys = ["slot", "source"])
internal data class CatalogRedirect(val source: String, val target: String, val slot: Int = 1)

@Entity(tableName = "catalog_private")
internal data class PrivateProduct(@PrimaryKey val id: String)

@Dao
internal interface SyncStore {
    @Query("UPDATE sync_profile SET setNotice = 0 WHERE slot = 1 AND setsImported = 1 AND setNotice = 1")
    suspend fun consumeSetNotice(): Int

    @Query("SELECT id FROM catalog_private")
    suspend fun privateProducts(): List<String>

    @Query("DELETE FROM catalog_private WHERE id = :id")
    suspend fun share(id: String)

    @Query("SELECT target FROM catalog_redirects WHERE slot = 1 AND source = :id")
    suspend fun redirect(id: String): String?

    @androidx.room.Upsert
    suspend fun redirect(value: CatalogRedirect)

    @Query("UPDATE catalog_redirects SET slot = :slot WHERE slot = 1")
    suspend fun archiveRedirects(slot: Int)

    @Query("SELECT * FROM sync_profile WHERE slot = 1")
    suspend fun profile(): Profile?

    @Query("SELECT * FROM sync_profile WHERE slot = 1")
    fun observeProfile(): Flow<Profile?>

    @Query("SELECT * FROM sync_outbox WHERE slot = 1 ORDER BY rowid LIMIT 1")
    fun observeHead(): Flow<Pending?>

    @Query("SELECT COALESCE(MAX(slot), 1) + 1 FROM sync_profile")
    suspend fun nextArchiveSlot(): Int

    @Query("UPDATE sync_profile SET slot = :slot WHERE slot = 1")
    suspend fun archiveProfile(slot: Int): Int

    @Query("UPDATE sync_outbox SET slot = :slot WHERE slot = 1")
    suspend fun archiveQueue(slot: Int): Int

    @Query("SELECT * FROM sync_profile WHERE slot = :slot")
    suspend fun archivedProfile(slot: Int): Profile?

    @Query("SELECT * FROM sync_outbox WHERE slot = :slot ORDER BY rowid")
    suspend fun archivedQueue(slot: Int): List<Pending>

    @Insert
    suspend fun insert(profile: Profile)

    @Update
    suspend fun update(profile: Profile)

    @Insert
    suspend fun insert(operation: Pending)

    @Update
    suspend fun update(operation: Pending)

    @Query("SELECT * FROM sync_outbox WHERE slot = 1 ORDER BY rowid")
    suspend fun queue(): List<Pending>

    @Query("SELECT payload FROM sync_outbox WHERE slot = 1 AND failure IS NULL AND payload LIKE '%\"previousNames\":%' ORDER BY rowid")
    suspend fun pendingRenames(): List<String>

    @Query("SELECT * FROM sync_outbox WHERE slot = 1 ORDER BY rowid LIMIT 1")
    suspend fun head(): Pending?

    @Query("DELETE FROM sync_outbox WHERE slot = 1 AND operationId IN (:ids)")
    suspend fun cancelRejected(ids: List<String>): Int

    @Query("DELETE FROM sync_outbox WHERE slot = 1 AND operationId = :id AND lease IS NULL")
    suspend fun finishCatalog(id: String): Int

    @Query("DELETE FROM sync_outbox WHERE slot = 1 AND operationId = :id AND lease = :lease")
    suspend fun acknowledge(id: String, lease: String): Int
}

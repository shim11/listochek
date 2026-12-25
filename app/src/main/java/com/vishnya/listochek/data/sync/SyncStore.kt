package com.vishnya.listochek.data.sync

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
    @PrimaryKey val slot: Int = 1,
) {
    val scope get() = Scope(uid, familyId, membershipId)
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
) {
    val scope get() = Scope(uid, familyId, membershipId)
}

@Dao
internal interface SyncStore {
    @Query("SELECT * FROM sync_profile WHERE slot = 1")
    suspend fun profile(): Profile?

    @Insert
    suspend fun insert(profile: Profile)

    @Update
    suspend fun update(profile: Profile)

    @Insert
    suspend fun insert(operation: Pending)

    @Update
    suspend fun update(operation: Pending)

    @Query("SELECT * FROM sync_outbox ORDER BY rowid")
    suspend fun queue(): List<Pending>

    @Query("SELECT * FROM sync_outbox ORDER BY rowid LIMIT 1")
    suspend fun head(): Pending?

    @Query("DELETE FROM sync_outbox WHERE operationId = :id AND lease = :lease")
    suspend fun acknowledge(id: String, lease: String): Int
}

package com.vishnya.listochek.data.local

import androidx.room.Dao
import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.Index
import androidx.room.Query
import androidx.room.Upsert
import kotlinx.coroutines.flow.Flow

@Entity(tableName = "voice_corrections", primaryKeys = ["language", "spellingKey"],
    indices = [Index("productId")])
internal data class VoiceCorrection(
    val language: String,
    val spellingKey: String,
    val spelling: String,
    val productId: String,
    val updatedAt: Long,
    val revision: String,
    @ColumnInfo(defaultValue = "0") val isSet: Boolean = false,
)

@Dao
internal interface VoiceCorrectionDao {
    @Query("SELECT * FROM voice_corrections ORDER BY updatedAt DESC, spellingKey")
    fun observeAll(): Flow<List<VoiceCorrection>>

    @Query("SELECT * FROM voice_corrections WHERE language = :language AND spellingKey = :key")
    suspend fun get(language: String, key: String): VoiceCorrection?

    @Query("SELECT EXISTS(SELECT 1 FROM voice_corrections WHERE productId = :id AND isSet = 0)")
    suspend fun hasForProduct(id: String): Boolean

    @Upsert suspend fun save(correction: VoiceCorrection)

    @Query("DELETE FROM voice_corrections WHERE language = :language AND spellingKey = :key AND revision = :revision")
    suspend fun delete(language: String, key: String, revision: String)

    @Query("DELETE FROM voice_corrections WHERE productId = :id AND isSet = 0")
    suspend fun deleteForProduct(id: String)
    @Query("DELETE FROM voice_corrections WHERE productId = :id AND isSet = 1")
    suspend fun deleteForSet(id: String)
}

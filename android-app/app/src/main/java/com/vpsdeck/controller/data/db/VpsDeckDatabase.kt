package com.vpsdeck.controller.data.db

import androidx.room.Dao
import androidx.room.Database
import androidx.room.Delete
import androidx.room.Entity
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.RoomDatabase
import kotlinx.coroutines.flow.Flow

@Entity(tableName = "hosts")
data class HostEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val label: String,
    val deviceId: String,
    val relayAddr: String,
    val relayTls: Boolean = false,
    val directAddr: String = "",
    val preferDirect: Boolean = false,
    val encryptedAccessCode: String = "",
    val encryptedRelaySecret: String = "",
    val lastConnectedMs: Long = 0L,
    val osHint: String = "",
    val createdAtMs: Long = System.currentTimeMillis()
)

@Dao
interface HostDao {
    @Query("SELECT * FROM hosts ORDER BY lastConnectedMs DESC, createdAtMs DESC")
    fun observeAll(): Flow<List<HostEntity>>

    @Query("SELECT * FROM hosts ORDER BY lastConnectedMs DESC, createdAtMs DESC")
    suspend fun getAll(): List<HostEntity>

    @Query("SELECT * FROM hosts WHERE id = :id LIMIT 1")
    suspend fun getById(id: Long): HostEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(host: HostEntity): Long

    @Query("UPDATE hosts SET lastConnectedMs = :ts, osHint = :osHint WHERE id = :id")
    suspend fun markConnected(id: Long, ts: Long, osHint: String)

    @Delete
    suspend fun delete(host: HostEntity)
}

@Database(entities = [HostEntity::class], version = 1, exportSchema = false)
abstract class VpsDeckDatabase : RoomDatabase() {
    abstract fun hostDao(): HostDao
}

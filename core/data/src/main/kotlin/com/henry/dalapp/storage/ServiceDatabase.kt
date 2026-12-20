package com.henry.dalapp.storage

import android.content.Context
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.Transaction
import androidx.room.Upsert
import kotlinx.coroutines.flow.Flow

@Dao
interface ProviderProfileDao {
    @Query("SELECT EXISTS(SELECT 1 FROM provider_profiles) OR EXISTS(SELECT 1 FROM provider_models)")
    fun observeChanges(): Flow<Boolean>

    @Query("SELECT * FROM provider_profiles ORDER BY updatedAt DESC")
    suspend fun getProfiles(): List<ProviderProfileEntity>

    @Query("SELECT * FROM provider_models ORDER BY sortOrder ASC, displayName ASC")
    suspend fun getModels(): List<ProviderModelEntity>

    @Query("SELECT * FROM provider_profiles WHERE id = :id LIMIT 1")
    suspend fun findProfileById(id: String): ProviderProfileEntity?

    @Query("SELECT * FROM provider_models WHERE id = :id LIMIT 1")
    suspend fun findModelById(id: String): ProviderModelEntity?

    @Query("SELECT * FROM provider_models WHERE profileId = :profileId ORDER BY sortOrder ASC, displayName ASC")
    suspend fun getModelsForProfile(profileId: String): List<ProviderModelEntity>

    @Upsert
    suspend fun upsertProfile(entity: ProviderProfileEntity)

    @Insert
    suspend fun insertModels(entities: List<ProviderModelEntity>)

    @Query("DELETE FROM provider_models WHERE profileId = :profileId")
    suspend fun deleteModelsForProfile(profileId: String)

    @Query("DELETE FROM provider_models WHERE id = :id")
    suspend fun deleteModelById(id: String)

    @Query("DELETE FROM provider_profiles WHERE id = :id")
    suspend fun deleteProfileById(id: String)

    @Transaction
    suspend fun saveProfileWithModels(profile: ProviderProfileEntity, models: List<ProviderModelEntity>) {
        require(models.all { it.profileId == profile.id })
        upsertProfile(profile)
        deleteModelsForProfile(profile.id)
        if (models.isNotEmpty()) {
            insertModels(models)
        }
    }
}

@Dao
interface McpServerDao {
    @Query("SELECT EXISTS(SELECT 1 FROM mcp_servers)")
    fun observeChanges(): Flow<Boolean>

    @Query("SELECT * FROM mcp_servers ORDER BY updatedAt DESC")
    suspend fun getAll(): List<McpServerEntity>

    @Query("SELECT * FROM mcp_servers WHERE id = :id LIMIT 1")
    suspend fun findById(id: String): McpServerEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(entity: McpServerEntity)

    @Query("DELETE FROM mcp_servers WHERE id = :id")
    suspend fun deleteById(id: String)
}

@Dao
interface SshEnvironmentDao {
    @Query("SELECT EXISTS(SELECT 1 FROM ssh_environments)")
    fun observeChanges(): Flow<Boolean>

    @Query("SELECT * FROM ssh_environments ORDER BY updatedAt DESC")
    suspend fun getAll(): List<SshEnvironmentEntity>

    @Query("SELECT * FROM ssh_environments WHERE id = :id LIMIT 1")
    suspend fun findById(id: String): SshEnvironmentEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(entity: SshEnvironmentEntity)

    @Query("DELETE FROM ssh_environments WHERE id = :id")
    suspend fun deleteById(id: String)
}

/** Connection definitions live as long as the installation, not a chat schema or assistant. */
@Database(
    entities = [ProviderProfileEntity::class, ProviderModelEntity::class, McpServerEntity::class, SshEnvironmentEntity::class],
    version = 1,
    exportSchema = false,
)
internal abstract class ServiceDatabase : RoomDatabase() {
    abstract fun providerProfileDao(): ProviderProfileDao
    abstract fun mcpServerDao(): McpServerDao
    abstract fun sshEnvironmentDao(): SshEnvironmentDao

    companion object {
        fun build(context: Context): ServiceDatabase = Room.databaseBuilder(
            context.applicationContext, ServiceDatabase::class.java, "dalapp-services.db",
        ).openHelperFactory(PreservingOpenHelper()).build()
    }
}

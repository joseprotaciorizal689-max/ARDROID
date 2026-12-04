package com.example.ardroid.storage

import android.content.Context
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Entity
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Room
import androidx.room.RoomDatabase
import kotlinx.coroutines.flow.Flow

@Entity(tableName = "projects")
data class ProjectEntity(
    @PrimaryKey val id: String,
    val name: String,
    val rootPath: String,
    val platformFamily: String,
    val buildSystem: String,
    val targetBoardId: String,
    val activeFileRelativePath: String,
    val customBuildFlags: String = "",
    val createdAt: Long = System.currentTimeMillis(),
    val updatedAt: Long = System.currentTimeMillis(),
)

@Entity(tableName = "installed_packages")
data class InstalledPackageEntity(
    @PrimaryKey val packageId: String,
    val maintainer: String,
    val name: String,
    val architecture: String,
    val version: String,
    val installPath: String,
    val sizeBytes: Long,
    val sha256: String,
    val installedAt: Long = System.currentTimeMillis(),
)

@Entity(tableName = "installed_libraries")
data class InstalledLibraryEntity(
    @PrimaryKey val libraryId: String,
    val name: String,
    val version: String,
    val author: String,
    val license: String,
    val architectures: String,
    val dependencies: String,
    val installPath: String,
    val isGitHubSource: Boolean,
    val repositoryUrl: String,
    val sizeBytes: Long,
    val installedAt: Long = System.currentTimeMillis(),
)

@Entity(tableName = "installed_toolchains")
data class InstalledToolchainEntity(
    @PrimaryKey val toolchainId: String,
    val name: String,
    val version: String,
    val targetArch: String,
    val installPath: String,
    val sizeBytes: Long,
    val status: String,
    val probeDiagnostic: String,
    val installedAt: Long = System.currentTimeMillis(),
)

@Entity(tableName = "build_history")
data class BuildRecordEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val projectId: String,
    val boardId: String,
    val success: Boolean,
    val durationMs: Long,
    val artifactPath: String?,
    val summary: String,
    val timestamp: Long = System.currentTimeMillis(),
)

@Dao
interface ProjectDao {
    @Query("SELECT * FROM projects ORDER BY updatedAt DESC")
    fun observeAll(): Flow<List<ProjectEntity>>

    @Query("SELECT * FROM projects WHERE id = :id LIMIT 1")
    suspend fun getById(id: String): ProjectEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(project: ProjectEntity)

    @Query("DELETE FROM projects WHERE id = :id")
    suspend fun deleteById(id: String)
}

@Dao
interface InstalledPackageDao {
    @Query("SELECT * FROM installed_packages ORDER BY name ASC")
    fun observeAll(): Flow<List<InstalledPackageEntity>>

    @Query("SELECT * FROM installed_packages")
    suspend fun getAll(): List<InstalledPackageEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(pkg: InstalledPackageEntity)

    @Query("DELETE FROM installed_packages WHERE packageId = :packageId")
    suspend fun deleteById(packageId: String)
}

@Dao
interface InstalledLibraryDao {
    @Query("SELECT * FROM installed_libraries ORDER BY name ASC")
    fun observeAll(): Flow<List<InstalledLibraryEntity>>

    @Query("SELECT * FROM installed_libraries")
    suspend fun getAll(): List<InstalledLibraryEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(lib: InstalledLibraryEntity)

    @Query("DELETE FROM installed_libraries WHERE libraryId = :libraryId")
    suspend fun deleteById(libraryId: String)
}

@Dao
interface InstalledToolchainDao {
    @Query("SELECT * FROM installed_toolchains ORDER BY name ASC")
    fun observeAll(): Flow<List<InstalledToolchainEntity>>

    @Query("SELECT * FROM installed_toolchains")
    suspend fun getAll(): List<InstalledToolchainEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(tc: InstalledToolchainEntity)

    @Query("DELETE FROM installed_toolchains WHERE toolchainId = :toolchainId")
    suspend fun deleteById(toolchainId: String)
}

@Dao
interface BuildRecordDao {
    @Query("SELECT * FROM build_history WHERE projectId = :projectId ORDER BY timestamp DESC LIMIT 20")
    fun observeForProject(projectId: String): Flow<List<BuildRecordEntity>>

    @Insert
    suspend fun insert(record: BuildRecordEntity)
}

@Database(
    entities = [
        ProjectEntity::class,
        InstalledPackageEntity::class,
        InstalledLibraryEntity::class,
        InstalledToolchainEntity::class,
        BuildRecordEntity::class,
    ],
    version = 1,
    exportSchema = false,
)
abstract class ArdroidDatabase : RoomDatabase() {
    abstract fun projectDao(): ProjectDao
    abstract fun installedPackageDao(): InstalledPackageDao
    abstract fun installedLibraryDao(): InstalledLibraryDao
    abstract fun installedToolchainDao(): InstalledToolchainDao
    abstract fun buildRecordDao(): BuildRecordDao

    companion object {
        @Volatile
        private var INSTANCE: ArdroidDatabase? = null

        fun getInstance(context: Context): ArdroidDatabase {
            return INSTANCE ?: synchronized(this) {
                INSTANCE ?: Room.databaseBuilder(
                    context.applicationContext,
                    ArdroidDatabase::class.java,
                    "ardroid_ide.db",
                ).build().also { INSTANCE = it }
            }
        }
    }
}

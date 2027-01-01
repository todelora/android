package com.alondra1.app.data.local

import androidx.room.Dao
import androidx.room.Entity
import androidx.room.Index
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import java.time.Instant
import kotlinx.coroutines.flow.Flow

/**
 * One enabled Todelora Space (BL-091, backend ADR 0010, contract space-configs-v1). Membership is a tag: a task is in the
 * Space when it has a live tag link to [tagId]. [categoriesJson] is the contract `categories` array ({key, tagId}).
 * Deletions are tombstones until synced; [remoteJson] is the last server copy (fields this app does not edit survive).
 */
@Entity(tableName = "space_configs", indices = [Index("deletedUtc"), Index("tagId")])
data class SpaceConfigEntity(
    @PrimaryKey val id: String,
    val template: String,
    val kind: String? = null,
    val name: String? = null,
    val tagId: String,
    val categoriesJson: String = "[]",
    val state: String = "active",
    val pinned: Boolean = false,
    val position: Double = 0.0,
    val showProgress: Boolean = false,
    val onboardingCompletedUtc: Instant? = null,
    val createdUtc: Instant,
    val modifiedUtc: Instant,
    val deletedUtc: Instant? = null,
    val serverVersion: Long? = null,
    val remoteJson: String? = null,
)

/**
 * Typed non-task information of a Space (contract space-items-v1): goal, milestone, routine, metric, measurement or
 * reflection. Items link canonical tasks by id ([taskIdsJson]); they are never copies of tasks.
 */
@Entity(tableName = "space_items", indices = [Index("deletedUtc"), Index("spaceId")])
data class SpaceItemEntity(
    @PrimaryKey val id: String,
    val spaceId: String,
    val itemType: String,
    val title: String = "",
    val body: String? = null,
    val parentId: String? = null,
    val taskIdsJson: String = "[]",
    val categoryKey: String? = null,
    val periodYear: Int? = null,
    val periodQuarter: Int? = null,
    val periodMonth: Int? = null,
    /** Contract `date` (yyyy-MM-dd). */
    val date: String? = null,
    val achievedUtc: Instant? = null,
    val unit: String? = null,
    val target: Double? = null,
    val value: Double? = null,
    val trackConsistency: Boolean = false,
    val carriedFromId: String? = null,
    val sourceKind: String = "manual",
    val sourceRef: String? = null,
    val createdUtc: Instant,
    val modifiedUtc: Instant,
    val deletedUtc: Instant? = null,
    val serverVersion: Long? = null,
    val remoteJson: String? = null,
)

@Dao
interface SpaceDao {
    @Query("SELECT * FROM space_configs WHERE deletedUtc IS NULL ORDER BY position, id")
    fun observeConfigs(): Flow<List<SpaceConfigEntity>>

    @Query("SELECT * FROM space_configs WHERE deletedUtc IS NULL ORDER BY position, id")
    suspend fun configs(): List<SpaceConfigEntity>

    @Query("SELECT * FROM space_configs WHERE id = :id")
    suspend fun config(id: String): SpaceConfigEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun putConfig(config: SpaceConfigEntity)

    @Query("SELECT * FROM space_items WHERE deletedUtc IS NULL")
    fun observeItems(): Flow<List<SpaceItemEntity>>

    @Query("SELECT * FROM space_items WHERE deletedUtc IS NULL")
    suspend fun items(): List<SpaceItemEntity>

    @Query("SELECT * FROM space_items WHERE deletedUtc IS NULL AND spaceId = :spaceId")
    suspend fun itemsOf(spaceId: String): List<SpaceItemEntity>

    @Query("SELECT * FROM space_items WHERE id = :id")
    suspend fun item(id: String): SpaceItemEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun putItem(item: SpaceItemEntity)

    @Query("DELETE FROM space_configs") suspend fun clearConfigs()
    @Query("DELETE FROM space_items") suspend fun clearItems()
}

package com.bestiapop.android.data.db

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import kotlinx.coroutines.flow.Flow

@Dao
interface IdentifyReviewDao {
    @Query("SELECT * FROM identify_review_items ORDER BY position ASC, songId ASC")
    fun observeItems(): Flow<List<IdentifyReviewItemEntity>>

    @Query("SELECT * FROM identify_review_meta WHERE id = 0 LIMIT 1")
    fun observeMeta(): Flow<IdentifyReviewMetaEntity?>

    @Query("SELECT * FROM identify_review_items ORDER BY position ASC, songId ASC")
    suspend fun getItems(): List<IdentifyReviewItemEntity>

    @Query("SELECT songId FROM identify_review_items")
    suspend fun getPendingSongIds(): List<Long>

    @Query("SELECT * FROM identify_review_meta WHERE id = 0 LIMIT 1")
    suspend fun getMeta(): IdentifyReviewMetaEntity?

    @Query("SELECT MAX(position) FROM identify_review_items")
    suspend fun getMaxPosition(): Int?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertItems(items: List<IdentifyReviewItemEntity>)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertMeta(meta: IdentifyReviewMetaEntity)

    @Query("DELETE FROM identify_review_items WHERE songId IN (:songIds)")
    suspend fun deleteBySongIds(songIds: List<Long>)

    @Query("DELETE FROM identify_review_items")
    suspend fun clearItems()

    @Query("DELETE FROM identify_review_meta")
    suspend fun clearMeta()
}

package com.bestiapop.android.data.db

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey
import com.bestiapop.android.data.model.IdentifyApplyFields
import com.bestiapop.android.data.model.IdentifyConfidence
import com.bestiapop.android.data.model.IdentifyProposal
import com.bestiapop.android.data.preferences.IdentifyReviewCodec

/**
 * Room-backed pending item for manual identify review.
 * Storing one row per song avoids rewriting and re-parsing the full queue JSON on every mutation.
 */
@Entity(
    tableName = "identify_review_items",
    indices = [Index(value = ["position"])],
)
data class IdentifyReviewItemEntity(
    @PrimaryKey
    val songId: Long,
    val position: Int,
    val queryArtist: String,
    val queryTitle: String,
    val sourceHints: String?,
    val confidence: String,
    val usedListenBrainz: Boolean,
    val fillGapsOnly: Boolean,
    val candidatesJson: String,
)

/** Singleton metadata row (id = 0) storing the active review phase and field selection. */
@Entity(tableName = "identify_review_meta")
data class IdentifyReviewMetaEntity(
    @PrimaryKey
    val id: Int = 0,
    val phase: String = "Item",
    val applyArtwork: Boolean = true,
    val applyTitle: Boolean = true,
    val applyArtist: Boolean = true,
    val applyAlbum: Boolean = true,
    val applyYear: Boolean = true,
    val applyTrackNumber: Boolean = true,
) {
    fun toApplyFields(): IdentifyApplyFields =
        IdentifyApplyFields(
            artwork = applyArtwork,
            title = applyTitle,
            artist = applyArtist,
            album = applyAlbum,
            year = applyYear,
            trackNumber = applyTrackNumber,
        )
}

fun IdentifyReviewItemEntity.toProposal(): IdentifyProposal {
    val candidates = IdentifyReviewCodec.decodeCandidates(candidatesJson)
    val conf = runCatching { IdentifyConfidence.valueOf(confidence) }.getOrDefault(IdentifyConfidence.NONE)
    return IdentifyProposal(
        songId = songId,
        queryArtist = queryArtist,
        queryTitle = queryTitle,
        sourceHints = sourceHints,
        candidates = candidates,
        confidence = conf,
        suggested = candidates.firstOrNull(),
        usedListenBrainz = usedListenBrainz,
        fillGapsOnly = fillGapsOnly,
    )
}

fun IdentifyProposal.toReviewEntity(position: Int): IdentifyReviewItemEntity =
    IdentifyReviewItemEntity(
        songId = songId,
        position = position,
        queryArtist = queryArtist,
        queryTitle = queryTitle,
        sourceHints = sourceHints,
        confidence = confidence.name,
        usedListenBrainz = usedListenBrainz,
        fillGapsOnly = fillGapsOnly,
        candidatesJson = IdentifyReviewCodec.encodeCandidates(candidates),
    )

fun IdentifyApplyFields.toReviewMetaEntity(phase: String): IdentifyReviewMetaEntity =
    IdentifyReviewMetaEntity(
        id = 0,
        phase = phase.ifBlank { "Item" },
        applyArtwork = artwork,
        applyTitle = title,
        applyArtist = artist,
        applyAlbum = album,
        applyYear = year,
        applyTrackNumber = trackNumber,
    )

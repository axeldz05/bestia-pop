package com.bestiapop.android.data.preferences

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import androidx.room.withTransaction
import com.bestiapop.android.data.db.AppDatabase
import com.bestiapop.android.data.db.IdentifyReviewDao
import com.bestiapop.android.data.db.toProposal
import com.bestiapop.android.data.db.toReviewEntity
import com.bestiapop.android.data.db.toReviewMetaEntity
import com.bestiapop.android.data.model.IdentifyApplyFields
import com.bestiapop.android.data.model.IdentifyCandidate
import com.bestiapop.android.data.model.IdentifyConfidence
import com.bestiapop.android.data.model.IdentifyProposal
import com.bestiapop.android.data.repository.IDENTITY_SONG_ID_CHUNK
import com.bestiapop.android.data.util.CatalogTrackJson
import com.bestiapop.android.data.util.optNullableString
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject

private val Context.identifyReviewDataStore: DataStore<Preferences> by preferencesDataStore(
    name = "identify_review",
)

data class PersistedIdentifyReviewQueue(
    val proposals: List<IdentifyProposal> = emptyList(),
    val phase: String = "Item",
    val applyFields: IdentifyApplyFields = IdentifyApplyFields.ALL,
)

/**
 * JSON codec for identify-review proposals and candidates. Candidates persist without CDN [audioUrl].
 */
object IdentifyReviewCodec {
    fun encode(queue: PersistedIdentifyReviewQueue): String {
        val items = JSONArray()
        for (proposal in queue.proposals) {
            items.put(encodeProposal(proposal))
        }
        val fieldsObj =
            JSONObject().apply {
                put("artwork", queue.applyFields.artwork)
                put("title", queue.applyFields.title)
                put("artist", queue.applyFields.artist)
                put("album", queue.applyFields.album)
                put("year", queue.applyFields.year)
                put("trackNumber", queue.applyFields.trackNumber)
            }
        return JSONObject()
            .apply {
                put("phase", queue.phase)
                put("items", items)
                put("applyFields", fieldsObj)
            }.toString()
    }

    fun decode(json: String): PersistedIdentifyReviewQueue {
        if (json.isBlank()) return PersistedIdentifyReviewQueue()
        return try {
            val obj = JSONObject(json)
            val arr = obj.optJSONArray("items") ?: return PersistedIdentifyReviewQueue()
            val proposals =
                buildList {
                    for (i in 0 until arr.length()) {
                        decodeProposal(arr.getJSONObject(i))?.let { add(it) }
                    }
                }
            val fieldsObj = obj.optJSONObject("applyFields")
            val applyFields =
                if (fieldsObj != null) {
                    IdentifyApplyFields(
                        artwork = fieldsObj.optBoolean("artwork", true),
                        title = fieldsObj.optBoolean("title", true),
                        artist = fieldsObj.optBoolean("artist", true),
                        album = fieldsObj.optBoolean("album", true),
                        year = fieldsObj.optBoolean("year", true),
                        trackNumber = fieldsObj.optBoolean("trackNumber", true),
                    )
                } else {
                    IdentifyApplyFields.ALL
                }
            PersistedIdentifyReviewQueue(
                proposals = proposals,
                phase = obj.optString("phase", "Item").ifBlank { "Item" },
                applyFields = applyFields,
            )
        } catch (_: Exception) {
            PersistedIdentifyReviewQueue()
        }
    }

    fun encodeCandidates(candidates: List<IdentifyCandidate>): String {
        if (candidates.isEmpty()) return "[]"
        val arr = JSONArray()
        for (candidate in candidates) {
            arr.put(encodeCandidate(candidate))
        }
        return arr.toString()
    }

    fun decodeCandidates(json: String): List<IdentifyCandidate> {
        if (json.isBlank() || json == "[]") return emptyList()
        return try {
            val arr = JSONArray(json)
            buildList(arr.length()) {
                for (i in 0 until arr.length()) {
                    decodeCandidate(arr.getJSONObject(i))?.let { add(it) }
                }
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    private fun encodeProposal(proposal: IdentifyProposal): JSONObject =
        JSONObject().apply {
            put("songId", proposal.songId)
            put("queryArtist", proposal.queryArtist)
            put("queryTitle", proposal.queryTitle)
            put("sourceHints", proposal.sourceHints ?: JSONObject.NULL)
            put("confidence", proposal.confidence.name)
            put("usedListenBrainz", proposal.usedListenBrainz)
            put("fillGapsOnly", proposal.fillGapsOnly)
            val candidates = JSONArray()
            for (candidate in proposal.candidates) {
                candidates.put(encodeCandidate(candidate))
            }
            put("candidates", candidates)
        }

    private fun encodeCandidate(candidate: IdentifyCandidate): JSONObject =
        JSONObject().apply {
            put("score", candidate.score.toDouble())
            val reasons = JSONArray()
            for (reason in candidate.reasons) {
                reasons.put(reason)
            }
            put("reasons", reasons)
            put("track", CatalogTrackJson.encode(candidate.track, includeAudioUrl = false))
        }

    private fun decodeProposal(obj: JSONObject): IdentifyProposal? =
        try {
            val songId = obj.getLong("songId")
            val candidatesArr = obj.optJSONArray("candidates") ?: JSONArray()
            val candidates =
                buildList {
                    for (i in 0 until candidatesArr.length()) {
                        decodeCandidate(candidatesArr.getJSONObject(i))?.let { add(it) }
                    }
                }
            val confidence =
                runCatching {
                    IdentifyConfidence.valueOf(obj.optString("confidence", "NONE"))
                }.getOrDefault(IdentifyConfidence.NONE)
            IdentifyProposal(
                songId = songId,
                queryArtist = obj.optString("queryArtist", ""),
                queryTitle = obj.optString("queryTitle", ""),
                sourceHints = obj.optNullableString("sourceHints"),
                candidates = candidates,
                confidence = confidence,
                suggested = candidates.firstOrNull(),
                usedListenBrainz = obj.optBoolean("usedListenBrainz", false),
                fillGapsOnly = obj.optBoolean("fillGapsOnly", false),
            )
        } catch (_: Exception) {
            null
        }

    private fun decodeCandidate(obj: JSONObject): IdentifyCandidate? {
        return try {
            val trackObj = obj.optJSONObject("track") ?: return null
            val track =
                CatalogTrackJson.decode(trackObj).let { decoded ->
                    if (decoded.audioUrl.isEmpty()) {
                        decoded
                    } else {
                        decoded.copy(audioUrl = "")
                    }
                }
            val reasonsArr = obj.optJSONArray("reasons") ?: JSONArray()
            val reasons =
                buildList {
                    for (i in 0 until reasonsArr.length()) {
                        add(reasonsArr.optString(i))
                    }
                }
            IdentifyCandidate(
                track = track,
                score = obj.optDouble("score", 0.0).toFloat(),
                reasons = reasons,
            )
        } catch (_: Exception) {
            null
        }
    }
}

/**
 * Persistence store for the manual identify-review queue.
 * Backed by Room ([AppDatabase]) in production so large queues mutate per-row without
 * rewriting/re-parsing a monolithic JSON blob, with automatic one-shot migration from
 * legacy DataStore (`identify_review`). Keeps a DataStore-only constructor for hermetic tests.
 */
class IdentifyReviewStore private constructor(
    private val database: AppDatabase?,
    private val legacyDataStore: DataStore<Preferences>?,
) {
    constructor(context: Context) : this(
        database = AppDatabase.getDatabase(context),
        legacyDataStore = context.applicationContext.identifyReviewDataStore,
    )

    internal constructor(database: AppDatabase) : this(
        database = database,
        legacyDataStore = null,
    )

    internal constructor(dataStore: DataStore<Preferences>) : this(
        database = null,
        legacyDataStore = dataStore,
    )

    @Volatile
    private var cachedPendingIds: Set<Long>? = null
    private val storeMutex = Mutex()

    @Volatile
    private var legacyMigrated = false
    private val legacyMigrationMutex = Mutex()

    private object Keys {
        val QUEUE_JSON = stringPreferencesKey("queue_json")
    }

    private val dao: IdentifyReviewDao?
        get() = database?.identifyReviewDao()

    val queueFlow: Flow<PersistedIdentifyReviewQueue> =
        if (dao != null) {
            val roomDao = dao!!
            combine(roomDao.observeItems(), roomDao.observeMeta()) { items, meta ->
                PersistedIdentifyReviewQueue(
                    proposals = items.map { it.toProposal() },
                    phase = meta?.phase?.ifBlank { "Item" } ?: "Item",
                    applyFields = meta?.toApplyFields() ?: IdentifyApplyFields.ALL,
                )
            }.distinctUntilChanged()
                .onStart { ensureLegacyMigrated() }
        } else {
            legacyDataStore!!.data.map { prefs ->
                IdentifyReviewCodec.decode(prefs[Keys.QUEUE_JSON].orEmpty())
            }
        }

    suspend fun load(): PersistedIdentifyReviewQueue {
        val roomDb = database
        val roomDao = dao
        if (roomDb != null && roomDao != null) {
            ensureLegacyMigrated()
            val items = roomDao.getItems()
            val meta = roomDao.getMeta()
            return PersistedIdentifyReviewQueue(
                proposals = items.map { it.toProposal() },
                phase = meta?.phase?.ifBlank { "Item" } ?: "Item",
                applyFields = meta?.toApplyFields() ?: IdentifyApplyFields.ALL,
            )
        }
        return queueFlow.first()
    }

    suspend fun pendingSongIds(): Set<Long> =
        storeMutex.withLock {
            cachedPendingIds?.let { return@withLock it }
            val roomDao = dao
            if (roomDao != null) {
                ensureLegacyMigrated()
                val ids = roomDao.getPendingSongIds().toSet()
                cachedPendingIds = ids
                return@withLock ids
            }
            val ids = load().proposals.map { it.songId }.toSet()
            cachedPendingIds = ids
            ids
        }

    suspend fun save(queue: PersistedIdentifyReviewQueue) {
        storeMutex.withLock {
            val roomDb = database
            val roomDao = dao
            if (roomDb != null && roomDao != null) {
                ensureLegacyMigrated()
                val entities = queue.proposals.mapIndexed { idx, proposal -> proposal.toReviewEntity(idx) }
                roomDb.withTransaction {
                    roomDao.clearItems()
                    if (entities.isNotEmpty()) {
                        roomDao.upsertItems(entities)
                        roomDao.upsertMeta(queue.applyFields.toReviewMetaEntity(queue.phase))
                    } else {
                        roomDao.clearMeta()
                    }
                }
                cachedPendingIds = queue.proposals.map { it.songId }.toSet()
                return@withLock
            }
            val json = if (queue.proposals.isEmpty()) "" else IdentifyReviewCodec.encode(queue)
            legacyDataStore!!.edit { prefs ->
                prefs[Keys.QUEUE_JSON] = json
            }
            cachedPendingIds = queue.proposals.map { it.songId }.toSet()
        }
    }

    /** Append proposals whose songIds are not already queued. */
    suspend fun appendProposals(
        proposals: List<IdentifyProposal>,
        applyFields: IdentifyApplyFields? = null,
    ) {
        if (proposals.isEmpty() && applyFields == null) return
        storeMutex.withLock {
            val roomDb = database
            val roomDao = dao
            if (roomDb != null && roomDao != null) {
                ensureLegacyMigrated()
                val newIds =
                    roomDb.withTransaction {
                        val existingIds = roomDao.getPendingSongIds().toSet()
                        val incoming = proposals.filter { it.songId !in existingIds }
                        if (incoming.isEmpty() && applyFields == null) return@withTransaction existingIds
                        if (existingIds.isEmpty() && applyFields != null) {
                            val currentPhase = roomDao.getMeta()?.phase ?: "Item"
                            roomDao.upsertMeta(applyFields.toReviewMetaEntity(currentPhase))
                        }
                        if (incoming.isNotEmpty()) {
                            val basePos = (roomDao.getMaxPosition() ?: -1) + 1
                            val entities =
                                incoming.mapIndexed { offset, proposal ->
                                    proposal.toReviewEntity(basePos + offset)
                                }
                            roomDao.upsertItems(entities)
                        }
                        existingIds + incoming.map { it.songId }
                    }
                cachedPendingIds = newIds
                return@withLock
            }
            legacyDataStore!!.edit { prefs ->
                val current = IdentifyReviewCodec.decode(prefs[Keys.QUEUE_JSON].orEmpty())
                val existingIds = current.proposals.map { it.songId }.toSet()
                val incoming = proposals.filter { it.songId !in existingIds }
                if (incoming.isEmpty() && applyFields == null) return@edit
                val targetFields =
                    if (current.proposals.isEmpty() && applyFields != null) {
                        applyFields
                    } else {
                        current.applyFields
                    }
                val merged =
                    current.copy(
                        proposals = current.proposals + incoming,
                        applyFields = targetFields,
                    )
                writeQueue(prefs, merged)
            }
            cachedPendingIds = null
        }
    }

    suspend fun removeSongIds(ids: Set<Long>) {
        if (ids.isEmpty()) return
        storeMutex.withLock {
            val roomDb = database
            val roomDao = dao
            if (roomDb != null && roomDao != null) {
                ensureLegacyMigrated()
                val remainingIds =
                    roomDb.withTransaction {
                        for (chunk in ids.chunked(IDENTITY_SONG_ID_CHUNK)) {
                            roomDao.deleteBySongIds(chunk)
                        }
                        val left = roomDao.getPendingSongIds().toSet()
                        if (left.isEmpty()) {
                            roomDao.clearMeta()
                        }
                        left
                    }
                cachedPendingIds = remainingIds
                return@withLock
            }
            legacyDataStore!!.edit { prefs ->
                val current = IdentifyReviewCodec.decode(prefs[Keys.QUEUE_JSON].orEmpty())
                val merged =
                    current.copy(
                        proposals = current.proposals.filter { it.songId !in ids },
                    )
                writeQueue(prefs, merged)
            }
            cachedPendingIds = null
        }
    }

    /**
     * UI remaining is authoritative for [knownSongIds]; store proposals not in that set
     * and not in [droppedIds] are kept (runtime appends during a debounce window).
     */
    suspend fun mergeUiRemaining(
        remaining: List<IdentifyProposal>,
        knownSongIds: Set<Long>,
        droppedIds: Set<Long>,
        phase: String,
        applyFields: IdentifyApplyFields,
    ) {
        storeMutex.withLock {
            val roomDb = database
            val roomDao = dao
            if (roomDb != null && roomDao != null) {
                ensureLegacyMigrated()
                val updatedIds =
                    roomDb.withTransaction {
                        val existingEntities = roomDao.getItems()
                        val existingById = existingEntities.associateBy { it.songId }
                        val remainingIds = remaining.map { it.songId }.toSet()
                        val extras =
                            existingEntities.filter { entity ->
                                entity.songId !in remainingIds &&
                                    entity.songId !in knownSongIds &&
                                    entity.songId !in droppedIds
                            }
                        val mergedOrdered =
                            remaining.mapIndexed { idx, proposal -> proposal.toReviewEntity(idx) } +
                                extras.mapIndexed { offset, entity -> entity.copy(position = remaining.size + offset) }
                        val finalIds = mergedOrdered.map { it.songId }.toSet()
                        val toDelete = existingById.keys - finalIds
                        if (toDelete.isNotEmpty()) {
                            for (chunk in toDelete.chunked(IDENTITY_SONG_ID_CHUNK)) {
                                roomDao.deleteBySongIds(chunk)
                            }
                        }
                        val toUpsert =
                            mergedOrdered.filter { entity ->
                                existingById[entity.songId] != entity
                            }
                        if (toUpsert.isNotEmpty()) {
                            roomDao.upsertItems(toUpsert)
                        }
                        if (mergedOrdered.isEmpty()) {
                            if (roomDao.getMeta() != null) {
                                roomDao.clearMeta()
                            }
                        } else {
                            val nextMeta = applyFields.toReviewMetaEntity(phase)
                            if (roomDao.getMeta() != nextMeta) {
                                roomDao.upsertMeta(nextMeta)
                            }
                        }
                        finalIds
                    }
                cachedPendingIds = updatedIds
                return@withLock
            }
            legacyDataStore!!.edit { prefs ->
                val current = IdentifyReviewCodec.decode(prefs[Keys.QUEUE_JSON].orEmpty())
                val remainingIds = remaining.map { it.songId }.toSet()
                val extras =
                    current.proposals.filter { proposal ->
                        proposal.songId !in remainingIds &&
                            proposal.songId !in knownSongIds &&
                            proposal.songId !in droppedIds
                    }
                val merged =
                    PersistedIdentifyReviewQueue(
                        proposals = remaining + extras,
                        phase = phase,
                        applyFields = applyFields,
                    )
                writeQueue(prefs, merged)
            }
        }
    }

    private suspend fun ensureLegacyMigrated() {
        if (legacyMigrated) return
        val store =
            legacyDataStore ?: run {
                legacyMigrated = true
                return
            }
        val roomDb =
            database ?: run {
                legacyMigrated = true
                return
            }
        val roomDao =
            dao ?: run {
                legacyMigrated = true
                return
            }
        legacyMigrationMutex.withLock {
            if (legacyMigrated) return@withLock
            val prefs = store.data.first()
            val raw = prefs[Keys.QUEUE_JSON].orEmpty()
            if (raw.isNotBlank()) {
                val decoded = IdentifyReviewCodec.decode(raw)
                if (decoded.proposals.isNotEmpty()) {
                    roomDb.withTransaction {
                        val existingIds = roomDao.getPendingSongIds().toSet()
                        val incoming = decoded.proposals.filter { it.songId !in existingIds }
                        if (incoming.isNotEmpty()) {
                            val basePos = (roomDao.getMaxPosition() ?: -1) + 1
                            roomDao.upsertItems(
                                incoming.mapIndexed { offset, proposal ->
                                    proposal.toReviewEntity(basePos + offset)
                                },
                            )
                        }
                        if (roomDao.getMeta() == null) {
                            roomDao.upsertMeta(decoded.applyFields.toReviewMetaEntity(decoded.phase))
                        }
                    }
                }
                store.edit { mutable -> mutable[Keys.QUEUE_JSON] = "" }
            }
            legacyMigrated = true
        }
    }

    private fun writeQueue(
        prefs: MutablePreferences,
        queue: PersistedIdentifyReviewQueue,
    ) {
        val json = if (queue.proposals.isEmpty()) "" else IdentifyReviewCodec.encode(queue)
        if (prefs[Keys.QUEUE_JSON].orEmpty() == json) return
        prefs[Keys.QUEUE_JSON] = json
        cachedPendingIds = queue.proposals.map { it.songId }.toSet()
    }
}

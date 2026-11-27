package com.bestiapop.android.ui.components

import com.bestiapop.android.data.model.ActiveDownload
import com.bestiapop.android.data.model.ActiveDownloadSource
import com.bestiapop.android.data.model.CandidateDownloadState
import com.bestiapop.android.data.model.OnlineCatalogTrack
import com.bestiapop.android.data.model.TrackIdentity
import com.bestiapop.android.data.model.TrackMeta
import com.bestiapop.android.domain.util.TrackMatchKeys
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class ActiveDownloadsUiIndexTest {
    private fun createTrack(
        id: String = "yt-123",
        artist: String = "Queen",
        title: String = "Bohemian Rhapsody",
        album: String = "A Night at the Opera",
    ) = OnlineCatalogTrack(
        id = id,
        artist = artist,
        title = title,
        album = album,
        artworkUri = null,
        durationMs = 354_000L,
        audioUrl = "https://youtube.com/watch?v=$id",
    )

    private fun createDownload(
        id: String = TrackMatchKeys.downloadIdFor("Queen", "Bohemian Rhapsody"),
        track: OnlineCatalogTrack = createTrack(),
        titleOverride: String? = null,
        lookupIdentity: TrackIdentity? = null,
    ) = ActiveDownload(
        id = id,
        source = ActiveDownloadSource.CATALOG,
        candidates = listOf(track),
        currentCandidateIndex = 0,
        state = CandidateDownloadState.DOWNLOADING,
        progressPercent = 45,
        titleOverride = titleOverride,
        lookupIdentity = lookupIdentity,
    )

    @Test
    fun emptyList_returnsEmptyIndex_andNullLookups() {
        val index = emptyList<ActiveDownload>().buildUiIndex()
        assertTrue("Index should report isEmpty", index.isEmpty)
        assertSame("Index of empty list should be EMPTY singleton", ActiveDownloadsUiIndex.EMPTY, index)

        val track = createTrack()
        assertNull("Lookup on empty index must return null without allocating", index[track])
        assertNull("Primitive lookup on empty index must return null", index[track.artist, track.title])
    }

    @Test
    fun exactMatch_byTrackMeta_returnsMatchingDownload() {
        val download = createDownload()
        val index = listOf(download).buildUiIndex()

        val track = createTrack()
        val found = index[track]

        assertNotNull("Should find download by TrackMeta", found)
        assertEquals(download.id, found?.id)
        assertEquals(45, found?.progressPercent)
    }

    @Test
    fun exactMatch_byArtistAndTitlePrimitives_returnsMatchingDownload() {
        val download = createDownload()
        val index = listOf(download).buildUiIndex()

        val found = index["Queen", "Bohemian Rhapsody"]

        assertNotNull("Should find download by artist and title primitives", found)
        assertEquals(download.id, found?.id)
    }

    @Test
    fun matchByDownloadId_returnsMatchingDownload() {
        val customId = "batch:custom-job-id"
        val download = createDownload(id = customId)
        val index = listOf(download).buildUiIndex()

        // Lookup with meta that has identical id or keys
        val found = index[createTrack()]
        assertNotNull("Should find download even when id has batch prefix", found)
    }

    @Test
    fun matchByTitleOverride_returnsMatchingDownload() {
        val download = createDownload(titleOverride = "Bohemian Rhapsody (Live at Wembley)")
        val index = listOf(download).buildUiIndex()

        // Search with the override title
        val liveTrack = createTrack(title = "Bohemian Rhapsody (Live at Wembley)")
        val found = index[liveTrack]

        assertNotNull("Should find download by overridden display title", found)
        assertEquals(download.id, found?.id)
    }

    @Test
    fun matchByLookupIdentity_returnsMatchingDownload() {
        val originalIdentity = TrackIdentity(artist = "Freddie Mercury", title = "Bohemian Solo")
        val download = createDownload(lookupIdentity = originalIdentity)
        val index = listOf(download).buildUiIndex()

        val queryMeta =
            object : TrackMeta {
                override val title: String = "Bohemian Solo"
                override val artist: String = "Freddie Mercury"
                override val album: String = ""
                override val artworkUri: String? = null
                override val durationMs: Long = 0L
                override val trackNumber: Int = 0
            }

        val found = index[queryMeta]
        assertNotNull("Should find download by lookupIdentity match", found)
    }

    @Test
    fun unrelatedTrack_returnsNull() {
        val download = createDownload()
        val index = listOf(download).buildUiIndex()

        val unrelated = createTrack(artist = "David Bowie", title = "Heroes")
        assertNull("Unrelated track must return null", index[unrelated])
    }

    @Test
    fun findUiDownloadByTrack_delegatesToUiIndex() {
        val download = createDownload()
        val list = listOf(download)

        val foundMeta = list.findUiDownloadByTrack(createTrack())
        assertNotNull("findUiDownloadByTrack(meta) must resolve via index", foundMeta)

        val foundPrimitives = list.findUiDownloadByTrack("Queen", "Bohemian Rhapsody")
        assertNotNull("findUiDownloadByTrack(artist, title) must resolve via index", foundPrimitives)

        val notFound = list.findUiDownloadByTrack("David Bowie", "Heroes")
        assertNull("Unmatched track must return null", notFound)
    }

    @Test
    fun isAlbumDownloading_andFindAlbumProgress_usePrecomputedBuckets() {
        val track1 = createTrack(id = "t1", artist = "Daft Punk", title = "One More Time", album = "Discovery")
        val track2 = createTrack(id = "t2", artist = "Daft Punk", title = "Aerodynamic", album = "Discovery")
        val d1 = createDownload(id = "d1", track = track1)
        val d2 =
            createDownload(id = "d2", track = track2).copy(
                state = CandidateDownloadState.SUCCESS,
                progressPercent = 100,
            )
        val index = listOf(d1, d2).buildUiIndex()

        assertTrue(index.isAlbumDownloading("Discovery", "Daft Punk"))
        val progress = index.findAlbumProgress("Discovery", "Daft Punk")
        assertTrue(progress.isDownloading)
        assertEquals(1, progress.activeCount)
        assertEquals(1, progress.completedCount)
        assertEquals(2, progress.totalCount)
    }
}

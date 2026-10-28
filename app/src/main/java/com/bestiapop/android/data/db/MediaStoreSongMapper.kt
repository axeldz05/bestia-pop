package com.bestiapop.android.data.db

import android.content.ContentUris
import android.database.Cursor
import android.provider.MediaStore
import androidx.core.net.toUri
import com.bestiapop.android.data.model.Song
import java.io.File

class SongColumnIndices(
    val id: Int,
    val title: Int,
    val artist: Int,
    val album: Int,
    val duration: Int,
    val year: Int,
    val track: Int,
    val data: Int,
    val albumId: Int,
    val dateAdded: Int,
    val dateModified: Int,
) {
    companion object {
        fun from(cursor: Cursor): SongColumnIndices =
            SongColumnIndices(
                id = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media._ID),
                title = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.TITLE),
                artist = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.ARTIST),
                album = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.ALBUM),
                duration = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.DURATION),
                year = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.YEAR),
                track = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.TRACK),
                data = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.DATA),
                albumId = cursor.getColumnIndex(MediaStore.Audio.Media.ALBUM_ID),
                dateAdded = cursor.getColumnIndex(MediaStore.Audio.Media.DATE_ADDED),
                dateModified = cursor.getColumnIndex(MediaStore.Audio.Media.DATE_MODIFIED),
            )
    }
}

fun Cursor.toSong(indices: SongColumnIndices = SongColumnIndices.from(this)): Song {
    val id = getLong(indices.id)
    val title = getString(indices.title) ?: "Track $id"
    val rawArtist = getString(indices.artist)
    val artist =
        if (rawArtist == MediaStore.UNKNOWN_STRING || rawArtist.isNullOrEmpty()) {
            "Unknown Artist"
        } else {
            rawArtist
        }
    val rawAlbum = getString(indices.album)
    val album =
        if (rawAlbum == MediaStore.UNKNOWN_STRING || rawAlbum.isNullOrEmpty()) {
            "Unknown Album"
        } else {
            rawAlbum
        }
    val duration = getLong(indices.duration)
    val year = getInt(indices.year)
    val track = getInt(indices.track)
    val filePath = getString(indices.data) ?: ""
    val uri = ContentUris.withAppendedId(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, id).toString()
    val albumId = if (indices.albumId != -1) getLong(indices.albumId) else -1L
    val artworkUri =
        if (albumId > 0) {
            ContentUris
                .withAppendedId(
                    "content://media/external/audio/albumart".toUri(),
                    albumId,
                ).toString()
        } else {
            null
        }

    val dateAddedSec = if (indices.dateAdded != -1) getLong(indices.dateAdded) else 0L
    val dateModifiedSec = if (indices.dateModified != -1) getLong(indices.dateModified) else 0L

    val dateAddedMs =
        when {
            dateAddedSec > 0L -> {
                dateAddedSec * 1000L
            }

            dateModifiedSec > 0L -> {
                dateModifiedSec * 1000L
            }

            filePath.isNotBlank() && File(filePath).exists() && File(filePath).lastModified() > 0L -> {
                File(filePath).lastModified()
            }

            else -> {
                System.currentTimeMillis()
            }
        }

    return Song(
        uriString = uri,
        title = title,
        artist = artist,
        album = album,
        genre = "Music",
        durationMs = duration,
        year = year,
        trackNumber = track,
        artworkUri = artworkUri,
        lyrics = null,
        folderPath = filePath,
        dateAdded = dateAddedMs,
    )
}

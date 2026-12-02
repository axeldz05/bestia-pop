package com.bestiapop.android.data.util

import android.net.Uri
import android.provider.DocumentsContract
import java.io.File
import java.net.URLDecoder
import java.nio.charset.StandardCharsets

/**
 * Normalizes song URI / path strings so downloads, WiFi uploads, and MediaStore DATA
 * can be compared and stored consistently (absolute filesystem paths when possible).
 */
object SongPathNormalizer {
    private const val EXTERNAL_STORAGE_AUTHORITY = "com.android.externalstorage.documents"

    fun toAbsolutePath(uriOrPath: String): String? {
        val raw = uriOrPath.trim()
        if (raw.isEmpty()) return null
        return when {
            raw.startsWith("content://com.android.externalstorage.documents", ignoreCase = true) -> {
                safUriToAbsolutePath(raw)
            }

            raw.startsWith("content://", ignoreCase = true) -> {
                null
            }

            raw.startsWith("file://", ignoreCase = true) -> {
                // file:///storage/... or file://localhost/storage/...
                var path = raw.removePrefix("file://")
                if (path.startsWith("localhost", ignoreCase = true)) {
                    path = path.removePrefix("localhost").removePrefix("LOCALHOST")
                }
                path.trimStart('/').let { "/$it" }.takeIf { it.length > 1 }
            }

            raw.startsWith("file:", ignoreCase = true) -> {
                // file:/storage/... (Java URI single-slash form)
                val path = raw.removePrefix("file:")
                if (path.startsWith("/")) path else "/$path"
            }

            raw.startsWith("/") -> {
                raw
            }

            else -> {
                null
            }
        }
    }

    /**
     * Extracts `(volumeId, relativePath)` from an ExternalStorage SAF tree/document URI.
     * `relativePath` may be empty when [uri] points to a volume root such as `ABCD-1234:`.
     */
    internal fun safVolumeAndRelativePath(uri: String): Pair<String, String>? {
        if (!uri.startsWith("content://$EXTERNAL_STORAGE_AUTHORITY", ignoreCase = true)) {
            return null
        }
        val encoded =
            safEncodedId(uri, "/document/")
                ?: safEncodedId(uri, "/tree/")
                ?: return null
        val docId = percentDecode(encoded)
        val colon = docId.indexOf(':')
        if (colon <= 0) return null
        val volume = docId.substring(0, colon)
        val rel = docId.substring(colon + 1).trimStart('/')
        return volume to rel
    }

    /** Returns the SAF storage volume id (e.g. `"primary"` or `"ABCD-1234"`), if any. */
    fun safVolumeId(uri: String): String? = safVolumeAndRelativePath(uri)?.first

    /**
     * SAF tree/document URIs lose persistable grants after reinstall; the document id
     * still encodes a filesystem path (`primary:Music/BestiaPop/track.mp3`).
     * Prefers `/document/` (file) over `/tree/` (folder root).
     */
    internal fun safUriToAbsolutePath(uri: String): String? {
        val (volume, rel) = safVolumeAndRelativePath(uri) ?: return null
        if (rel.isEmpty()) return null
        return "${volumeRootPath(volume)}/$rel"
    }

    fun volumeRootPath(volume: String): String =
        if (volume.equals("primary", ignoreCase = true)) {
            "/storage/emulated/0"
        } else {
            "/storage/$volume"
        }

    /**
     * Builds the canonical SAF document URI for [absFilePath] under [treeUri] when both belong to
     * `com.android.externalstorage.documents` and [absFilePath] falls inside the granted tree.
     */
    fun buildSafDocumentUri(
        treeUri: Uri,
        absFilePath: String,
    ): String? {
        val treeStr = treeUri.toString()
        val (treeVolume, treeRel) = safVolumeAndRelativePath(treeStr) ?: return null
        val volumeRoot = volumeRootPath(treeVolume)
        val normalizedFile = absFilePath.trim().replace('\\', '/')
        val prefix = "$volumeRoot/"
        if (!normalizedFile.startsWith(prefix, ignoreCase = true)) return null
        val fileRel = normalizedFile.substring(prefix.length).trimStart('/')
        if (fileRel.isEmpty()) return null
        if (treeRel.isNotEmpty()) {
            val cleanTreeRel = treeRel.trimEnd('/')
            val matchesTree =
                fileRel.equals(cleanTreeRel, ignoreCase = true) ||
                    fileRel.startsWith("$cleanTreeRel/", ignoreCase = true)
            if (!matchesTree) return null
        }
        val docId = "$treeVolume:$fileRel"
        return runCatching {
            DocumentsContract.buildDocumentUriUsingTree(treeUri, docId)?.toString()
        }.getOrNull()
    }

    /**
     * Returns the storage mount root for shared Android external storage paths (e.g. `/storage/emulated/0`,
     * `/storage/ABCD-1234`, `/mnt/media_rw/ABCD-1234`), or null for internal/test paths.
     */
    fun storageVolumeRoot(absPath: String): String? {
        val clean = absPath.trim().replace('\\', '/').trimEnd('/')
        if (!clean.startsWith("/")) return null
        return when {
            clean.startsWith("/storage/emulated/") -> {
                val rest = clean.removePrefix("/storage/emulated/")
                val userSeg = rest.substringBefore('/')
                if (userSeg.isEmpty()) null else "/storage/emulated/$userSeg"
            }

            clean.startsWith("/storage/") -> {
                val rest = clean.removePrefix("/storage/")
                val volSeg = rest.substringBefore('/')
                if (volSeg.isEmpty() || volSeg.equals("emulated", ignoreCase = true) || volSeg.equals("self", ignoreCase = true)) {
                    null
                } else {
                    "/storage/$volSeg"
                }
            }

            clean.startsWith("/mnt/media_rw/") -> {
                val rest = clean.removePrefix("/mnt/media_rw/")
                val volSeg = rest.substringBefore('/')
                if (volSeg.isEmpty()) null else "/mnt/media_rw/$volSeg"
            }

            else -> {
                val primaryRoot =
                    runCatching {
                        android.os.Environment
                            .getExternalStorageDirectory()
                            ?.absolutePath
                            ?.replace('\\', '/')
                            ?.trimEnd('/')
                    }.getOrNull()
                if (!primaryRoot.isNullOrEmpty() &&
                    (clean == primaryRoot || clean.startsWith("$primaryRoot/"))
                ) {
                    primaryRoot
                } else {
                    null
                }
            }
        }
    }

    /** True when [absPath] points to Android shared external storage (not app-private Android/data or test /tmp). */
    fun isExternalSharedStoragePath(absPath: String): Boolean {
        val root = storageVolumeRoot(absPath) ?: return false
        val lower = absPath.replace('\\', '/').lowercase()
        val isAppPrivate = lower.contains("/android/data/") || lower.contains("/android/obb/")
        return !isAppPrivate && !root.isEmpty()
    }

    private fun safEncodedId(
        uri: String,
        marker: String,
    ): String? {
        val idx = uri.indexOf(marker, ignoreCase = true)
        if (idx < 0) return null
        val encoded =
            uri
                .substring(idx + marker.length)
                .substringBefore("/document/")
                .substringBefore('?')
                .substringBefore('#')
        return encoded.takeIf { it.isNotBlank() }
    }

    private fun percentDecode(value: String): String =
        try {
            URLDecoder.decode(value.replace("+", "%2B"), StandardCharsets.UTF_8.name())
        } catch (_: Exception) {
            value
        }

    /** Resolves a playable path: URI absolute path, else MediaStore DATA in [folderPath]. */
    fun resolveFilePath(
        uriString: String,
        folderPath: String = "",
    ): String? {
        toAbsolutePath(uriString)?.let { return it }
        val data = folderPath.trim()
        if (data.startsWith("/") && !data.contains("://")) return data
        return toAbsolutePath(data)
    }

    fun fileName(
        uriString: String,
        folderPath: String = "",
    ): String {
        val path = resolveFilePath(uriString, folderPath) ?: uriString
        return path.substringAfterLast('/').substringAfterLast('\\')
    }

    fun isUnderBestiaPop(pathOrUri: String): Boolean {
        val lower = pathOrUri.lowercase().replace('\\', '/').trimEnd('/')
        return lower.contains("/music/bestiapop/") ||
            lower.endsWith("/music/bestiapop") ||
            lower == "music/bestiapop" ||
            lower.startsWith("music/bestiapop/")
    }

    fun isSafeToDeleteAppManagedFile(path: String): Boolean {
        val lower = path.lowercase().replace('\\', '/')
        return isUnderBestiaPop(lower) ||
            lower.contains("/downloadedmusic/") ||
            lower.endsWith("/downloadedmusic") ||
            lower.contains("/uploadedmusic/") ||
            lower.endsWith("/uploadedmusic")
    }

    fun pathsReferToSameFile(
        a: String,
        b: String,
    ): Boolean {
        val pa = toAbsolutePath(a) ?: a.takeIf { it.startsWith("/") }
        val pb = toAbsolutePath(b) ?: b.takeIf { it.startsWith("/") }
        if (pa.isNullOrBlank() || pb.isNullOrBlank()) return false
        return try {
            File(pa).canonicalPath == File(pb).canonicalPath
        } catch (_: Exception) {
            pa == pb
        }
    }

    fun isAppOwnedUri(
        uriString: String,
        folderPath: String = "",
    ): Boolean {
        if (uriString.startsWith("content://", ignoreCase = true)) {
            val resolved = toAbsolutePath(uriString)
            return resolved != null && isUnderBestiaPop(resolved)
        }
        return isUnderBestiaPop(uriString) || isUnderBestiaPop(folderPath)
    }

    /** File/http artwork is usable; null/empty and MediaStore content:// albumart stubs are not. */
    fun hasUsableArtwork(artworkUri: String?): Boolean = !artworkUri.isNullOrEmpty() && !artworkUri.startsWith("content://")
}

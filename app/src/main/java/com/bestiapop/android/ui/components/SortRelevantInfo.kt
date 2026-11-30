package com.bestiapop.android.ui.components

import com.bestiapop.android.data.model.Song
import com.bestiapop.android.ui.SortOption
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * Extra subtitle fragment for album/artist aggregate rows when the sort field is not already shown.
 * Song rows use [sortEmphasisFor] instead.
 */
fun formatSortRelevantInfo(
    sortOption: SortOption,
    genre: String?,
    dateAdded: Long?,
): String? =
    when (sortOption) {
        SortOption.TITLE, SortOption.ARTIST, SortOption.ALBUM -> {
            null
        }

        SortOption.GENRE -> {
            genre?.takeIf {
                it.isNotBlank() && !it.equals(Song.UNKNOWN_GENRE, ignoreCase = true)
            }
        }

        SortOption.DATE_ADDED -> {
            dateAdded?.let { formatDateAdded(it) }
        }
    }

private object DateAddedFormatters {
    private var lastLocale: Locale? = null
    private var lastYear: Int = 0
    private var lastYearCheck: Long = 0L
    private var sameYearFormatter: DateTimeFormatter? = null
    private var differentYearFormatter: DateTimeFormatter? = null
    private var defaultZone: ZoneId = ZoneId.systemDefault()

    @Synchronized
    fun format(epochMs: Long): String {
        val now = System.currentTimeMillis()
        val currentLocale = Locale.getDefault()
        var sameFmt = sameYearFormatter
        var diffFmt = differentYearFormatter
        if (currentLocale != lastLocale || sameFmt == null || diffFmt == null) {
            lastLocale = currentLocale
            defaultZone = ZoneId.systemDefault()
            sameFmt = DateTimeFormatter.ofPattern("dd MMM", currentLocale)
            diffFmt = DateTimeFormatter.ofPattern("dd MMM yyyy", currentLocale)
            sameYearFormatter = sameFmt
            differentYearFormatter = diffFmt
        }
        if (now - lastYearCheck > 60_000L) {
            lastYear = LocalDate.now(defaultZone).year
            lastYearCheck = now
        }
        val date = Instant.ofEpochMilli(epochMs).atZone(defaultZone)
        val formatter = if (date.year == lastYear) sameFmt else diffFmt
        return formatter.format(date)
    }
}

fun formatDateAdded(epochMs: Long): String = DateAddedFormatters.format(epochMs)

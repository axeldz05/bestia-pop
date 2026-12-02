package com.bestiapop.android.data.preferences

import android.content.Context
import androidx.core.content.edit

/**
 * SharedPreferences-backed TTL store for confirmed negative lookup misses (artist photos,
 * unchanged genre translations) so empty server responses are not re-queried every launch.
 */
class TtlNegativeCacheStore(
    context: Context,
    prefsName: String,
    private val defaultTtlMs: Long = SEVEN_DAYS_MS,
) {
    private val prefs = context.applicationContext.getSharedPreferences(prefsName, Context.MODE_PRIVATE)

    fun isMiss(
        key: String,
        nowMs: Long = System.currentTimeMillis(),
    ): Boolean {
        if (key.isBlank()) return false
        val expiresAt = prefs.getLong(key, 0L)
        if (expiresAt <= 0L) return false
        if (nowMs >= expiresAt) {
            prefs.edit { remove(key) }
            return false
        }
        return true
    }

    fun loadActiveKeys(nowMs: Long = System.currentTimeMillis()): Set<String> {
        val all = prefs.all
        if (all.isEmpty()) return emptySet()
        val active = HashSet<String>(all.size)
        val expired = ArrayList<String>()
        for ((key, raw) in all) {
            val expiresAt = raw as? Long ?: 0L
            if (expiresAt > nowMs) {
                active.add(key)
            } else {
                expired.add(key)
            }
        }
        if (expired.isNotEmpty()) {
            prefs.edit { expired.forEach { remove(it) } }
        }
        return active
    }

    fun markMisses(
        keys: Collection<String>,
        ttlMs: Long = defaultTtlMs,
        nowMs: Long = System.currentTimeMillis(),
    ) {
        if (keys.isEmpty()) return
        val expiresAt = nowMs + ttlMs
        prefs.edit {
            for (key in keys) {
                if (key.isNotBlank()) putLong(key, expiresAt)
            }
        }
    }

    fun clear() {
        prefs.edit { clear() }
    }

    companion object {
        const val SEVEN_DAYS_MS = 7L * 24L * 60L * 60L * 1000L
    }
}

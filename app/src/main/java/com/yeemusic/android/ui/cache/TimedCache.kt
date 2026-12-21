package com.yeemusic.android.ui.cache

/**
 * A tiny process-wide, time-to-live cache for a single value.
 *
 * Bottom-nav tabs are recreated on every switch, so a screen's `remember`
 * state (and its `LaunchedEffect(Unit)` fetch) resets each time — causing a
 * fresh network request and a spinner on every visit. Holding the loaded
 * value here, outside the composable lifecycle, lets a tab render instantly
 * from the previous visit and only refetch once the entry is stale.
 *
 * [get] returns the value only while it is fresh (within [ttlMillis]);
 * [peek] returns whatever is held regardless of age, so the UI can keep
 * showing the last-known content while a background refresh runs.
 */
class TimedCache<T>(
    private val ttlMillis: Long = 30 * 60 * 1000L,
) {
    @Volatile private var value: T? = null
    @Volatile private var loadedAt: Long = 0L

    /** The value if it is still fresh (within the TTL), otherwise null. */
    fun get(): T? =
        if (value != null && System.currentTimeMillis() - loadedAt < ttlMillis) value else null

    /** The value regardless of age, or null if nothing was ever cached. */
    fun peek(): T? = value

    fun put(v: T) {
        value = v
        loadedAt = System.currentTimeMillis()
    }

    fun clear() {
        value = null
        loadedAt = 0L
    }
}

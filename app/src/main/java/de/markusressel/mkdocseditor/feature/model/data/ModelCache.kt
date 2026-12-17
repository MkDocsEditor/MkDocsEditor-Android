package de.markusressel.mkdocseditor.feature.model.data

import de.markusressel.mkdocsrestclient.CachedDownload
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Stills and models the server rendered, kept for the whole app session. An OpenSCAD file can include other files, so
 * its modification time does not tell whether its render changed: the entry keeps the ETag to ask the server.
 */
@Singleton
internal class ModelCache @Inject constructor() {
    val stills = BoundedCache<String, CachedDownload>(maxEntries = 50)

    /** models can be megabytes; the page shows one at a time */
    val models = BoundedCache<String, CachedDownload>(maxEntries = 2)
}

/** the [maxEntries] entries used last */
internal class BoundedCache<K : Any, V : Any>(private val maxEntries: Int) {
    private val entries = object : LinkedHashMap<K, V>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<K, V>?) = size > maxEntries
    }

    @Synchronized
    operator fun get(key: K): V? = entries[key]

    @Synchronized
    operator fun set(key: K, value: V) {
        entries[key] = value
    }

    @Synchronized
    fun remove(key: K) {
        entries.remove(key)
    }
}

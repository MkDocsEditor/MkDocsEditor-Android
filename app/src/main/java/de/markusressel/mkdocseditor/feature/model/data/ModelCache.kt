package de.markusressel.mkdocseditor.feature.model.data

import de.markusressel.mkdocsrestclient.CachedDownload
import javax.inject.Inject
import javax.inject.Singleton

/** how many bytes of stills stay in memory; a still is usually some kilobytes */
private const val STILL_BUDGET_BYTES = 16L * 1024 * 1024

/**
 * The stills the server rendered, kept for the whole app session. An OpenSCAD file can include other files, so its
 * modification time does not tell whether its still changed: the entry keeps the ETag to ask the server. The models
 * themselves are in [ModelFiles].
 */
@Singleton
internal class ModelCache @Inject constructor() {
    val stills = BoundedCache<String, CachedDownload>(maxBytes = STILL_BUDGET_BYTES) { it.bytes.size.toLong() }
}

/** entries up to [maxBytes] together, the oldest used goes first; an entry larger than that is not kept */
internal class BoundedCache<K : Any, V : Any>(private val maxBytes: Long, private val sizeOf: (V) -> Long) {
    private val entries = LinkedHashMap<K, V>(16, 0.75f, true)
    private var bytes = 0L

    @Synchronized
    operator fun get(key: K): V? = entries[key]

    @Synchronized
    operator fun set(key: K, value: V) {
        remove(key)
        val size = sizeOf(value)
        if (size > maxBytes) return
        entries[key] = value
        bytes += size
        val oldest = entries.entries.iterator()
        while (bytes > maxBytes) {
            bytes -= sizeOf(oldest.next().value)
            oldest.remove()
        }
    }

    @Synchronized
    fun remove(key: K) {
        entries.remove(key)?.let { bytes -= sizeOf(it) }
    }
}

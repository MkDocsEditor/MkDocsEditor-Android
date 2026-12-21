package de.markusressel.mkdocseditor.storage

import de.markusressel.mkdocseditor.feature.backendconfig.common.data.WikiScope
import de.markusressel.mkdocseditor.feature.preferences.data.KutePreferencesHolder
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Provider
import javax.inject.Singleton

/**
 * What the setting "Space for files" allows
 *
 * @param bytes how much the kept files may take, null for no limit
 * @param prefetch whether the files of pages are downloaded in advance
 */
data class ResourceBudget(val bytes: Long?, val prefetch: Boolean) {
    companion object {
        private const val MB = 1000L * 1000

        /** without prefetch, the files the user opened are kept up to this */
        const val OFF_BYTES = 250 * MB

        val DEFAULT = ResourceBudget(1000 * MB, prefetch = true)

        /** @param value of the setting, see `offline_files_budget_*_value` */
        fun of(value: String): ResourceBudget = when (value) {
            "unlimited" -> ResourceBudget(null, prefetch = true)
            "off" -> ResourceBudget(OFF_BYTES, prefetch = false)
            else -> value.toLongOrNull()?.takeIf { it > 0 }?.let { ResourceBudget(it * MB, prefetch = true) } ?: DEFAULT
        }
    }
}

/** The files of the server kept for the selected server and account, see [ResourceFiles] */
@Singleton
class ResourceStore @Inject constructor(
    private val wikiScope: WikiScope,
    // the settings hold an action that clears this store
    private val preferences: Provider<KutePreferencesHolder>,
) {
    private val byRoot = ConcurrentHashMap<File, ResourceFiles>()

    /** the files of the selected server and account; ask again for each use, the selection can change */
    fun current(): ResourceFiles = filesIn(wikiScope.resourceDirectory())

    /** one instance per directory, so that writes and evictions there take turns */
    internal fun filesIn(root: File): ResourceFiles = byRoot.getOrPut(root) { ResourceFiles(root, { budget().bytes }) }

    fun budget(): ResourceBudget = ResourceBudget.of(preferences.get().offlineFilesBudget.persistedValue.value)
}

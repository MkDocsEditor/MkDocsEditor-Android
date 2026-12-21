package de.markusressel.mkdocseditor.feature.editor.data

import android.content.Context
import dagger.hilt.android.qualifiers.ApplicationContext
import de.markusressel.mkdocseditor.auth.token.KeyValueStore
import de.markusressel.mkdocseditor.auth.token.SharedPreferencesKeyValueStore
import de.markusressel.mkdocseditor.feature.editor.ui.compose.picker.ResourcePickerTab
import javax.inject.Inject
import javax.inject.Singleton

private const val KEY = "tab"

/**
 * The tab of the image and file picker the user chose last, on this device, so someone who mostly uploads does not
 * switch to the upload tab every time
 */
@Singleton
internal class ResourcePickerTabStore(private val store: KeyValueStore) {

    @Inject
    constructor(@ApplicationContext context: Context) : this(
        SharedPreferencesKeyValueStore(context.getSharedPreferences("resource_picker", Context.MODE_PRIVATE))
    )

    /** @return the last tab, the wiki tab at first */
    fun load(): ResourcePickerTab =
        ResourcePickerTab.entries.firstOrNull { it.name == store.get(KEY) } ?: ResourcePickerTab.WIKI

    fun save(tab: ResourcePickerTab) = store.put(KEY, tab.name)
}

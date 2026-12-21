package de.markusressel.mkdocseditor.feature.editor

import de.markusressel.mkdocseditor.feature.editor.data.ResourcePickerTabStore
import de.markusressel.mkdocseditor.feature.editor.ui.compose.picker.ResourcePickerTab
import de.markusressel.mkdocseditor.feature.search.InMemoryKeyValues
import kotlin.test.Test
import kotlin.test.assertEquals

class ResourcePickerTabStoreTest {

    @Test
    fun `the device remembers the last tab of the picker, the wiki at first`() {
        val values = InMemoryKeyValues()
        assertEquals(ResourcePickerTab.WIKI, ResourcePickerTabStore(values).load())

        ResourcePickerTabStore(values).save(ResourcePickerTab.UPLOAD)
        assertEquals(ResourcePickerTab.UPLOAD, ResourcePickerTabStore(values).load())

        values.put("tab", "nonsense")
        assertEquals(ResourcePickerTab.WIKI, ResourcePickerTabStore(values).load())
    }
}

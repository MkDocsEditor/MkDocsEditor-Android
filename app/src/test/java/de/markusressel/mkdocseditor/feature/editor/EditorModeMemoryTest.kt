package de.markusressel.mkdocseditor.feature.editor

import de.markusressel.mkdocseditor.auth.token.MemoryKeyValueStore
import de.markusressel.mkdocseditor.feature.editor.data.EditorModeMemory
import de.markusressel.mkdocseditor.feature.editor.data.EditorModeMemory.Companion.MAX_ENTRIES
import de.markusressel.mkdocseditor.feature.editor.data.EditorModeMemory.Companion.TTL_MS
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class EditorModeMemoryTest {

    private var now = 1_000_000_000L
    private val store = MemoryKeyValueStore()
    private val memory = EditorModeMemory(store) { now }

    @Test
    fun `a page left in the edit mode opens in it again within the hour`() {
        memory.remember("d1", editing = true)
        now += TTL_MS - 1
        assertTrue(memory.opensInEditMode("d1", alwaysEdit = false))
    }

    @Test
    fun `after an hour the page opens as the setting says`() {
        memory.remember("d1", editing = true)
        now += TTL_MS
        assertFalse(memory.opensInEditMode("d1", alwaysEdit = false))
        assertTrue(memory.opensInEditMode("d1", alwaysEdit = true))
    }

    @Test
    fun `the setting to always edit wins over a page left rendered`() {
        memory.remember("d1", editing = false)
        assertTrue(memory.opensInEditMode("d1", alwaysEdit = true))
        assertFalse(memory.opensInEditMode("d1", alwaysEdit = false))
    }

    @Test
    fun `a page the user stopped editing opens rendered, and each leave starts the hour again`() {
        memory.remember("d1", editing = true)
        now += 10_000
        // the user ends the edit mode, then leaves
        memory.remember("d1", editing = false)
        assertFalse(memory.opensInEditMode("d1", alwaysEdit = false))

        memory.remember("d1", editing = true)
        now += TTL_MS - 1
        memory.remember("d1", editing = true)
        now += TTL_MS - 1
        assertTrue(memory.opensInEditMode("d1", alwaysEdit = false))
    }

    @Test
    fun `an unknown page opens as the setting says`() {
        memory.remember("d1", editing = true)
        assertFalse(memory.opensInEditMode("d2", alwaysEdit = false))
        assertTrue(memory.opensInEditMode("d2", alwaysEdit = true))
    }

    @Test
    fun `the memory survives the process, forgets old entries and keeps only the newest pages`() {
        memory.remember("old", editing = true)
        now += TTL_MS
        repeat(MAX_ENTRIES + 1) { memory.remember("d$it", editing = true) }

        val lines = store.get("entries")!!.lines()
        assertTrue(lines.size == MAX_ENTRIES, "${lines.size} entries")
        assertTrue(lines.none { it.endsWith("\told") })

        // a new process reads what the last one wrote
        val again = EditorModeMemory(store) { now }
        assertTrue(again.opensInEditMode("d$MAX_ENTRIES", alwaysEdit = false))
        assertFalse(again.opensInEditMode("d0", alwaysEdit = false))
    }

    @Test
    fun `a clock set back does not keep a page in the edit mode`() {
        memory.remember("d1", editing = true)
        now -= 1
        assertFalse(memory.opensInEditMode("d1", alwaysEdit = false))
    }
}

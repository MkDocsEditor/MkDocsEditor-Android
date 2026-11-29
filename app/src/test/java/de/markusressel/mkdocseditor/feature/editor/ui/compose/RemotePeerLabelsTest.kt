package de.markusressel.mkdocseditor.feature.editor.ui.compose

import androidx.compose.ui.graphics.Color
import de.markusressel.kodeeditor.library.compose.cursor.KodeEditorLabelTiming
import de.markusressel.mkdocseditor.feature.avatar.data.Avatar
import de.markusressel.mkdocsrestclient.sync.automerge.RemoteAgent
import de.markusressel.mkdocsrestclient.sync.automerge.RemotePeer
import de.markusressel.mkdocsrestclient.sync.automerge.RemoteSelection
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class RemotePeerLabelsTest {

    private val background = Color(0xFF1A1C18)
    private val foreground = Color(0xFFE2E3DC)

    private fun peer(head: Int = 3) = RemotePeer(
        clientId = "connection-1",
        username = "markus",
        displayName = "Markus Ressel",
        color = "#3d8fe0",
        selections = listOf(RemoteSelection(head, head)),
        accountId = "a1",
        instanceId = "tablet",
        deviceName = "Tablet",
        avatar = "v2",
    )

    private fun cursorOf(peer: RemotePeer) = remoteCursorsOf(listOf(peer), emptyList(), background, foreground).cursors.single()

    @Test
    fun `the label of the own account on another device names the device, and its initials are those of the person`() {
        val cursor = cursorOf(peer())
        val label = cursor.payload as RemotePeerLabel

        assertEquals("Markus Ressel · Tablet", cursor.name)
        assertEquals("MR", label.initials)
        assertEquals(Avatar("a1", "v2"), label.avatar)
        assertFalse(label.agent)
    }

    @Test
    fun `an agent gets its own name and the robot, not the initials of its person`() {
        val cursor = cursorOf(peer().copy(agent = RemoteAgent(tokenId = "t1", name = "Claude Code")))

        assertEquals("Claude Code · Markus Ressel", cursor.name)
        assertTrue((cursor.payload as RemotePeerLabel).agent)
    }

    @Test
    fun `the label does not change when the cursor moves, so it is not composed again`() {
        assertEquals(cursorOf(peer(3)).payload, cursorOf(peer(9)).payload)
    }

    @Test
    fun `the label shrinks 3 seconds after it was shown in full, also while its user writes on`() {
        val rule = RemotePeerLabels.settleRule
        val writing = KodeEditorLabelTiming(sinceMoveMs = 0, sinceShownMs = 3_000, hovered = false)
        val shownAgain = KodeEditorLabelTiming(sinceMoveMs = 0, sinceShownMs = 0, hovered = false)

        assertTrue(rule.settlesInMs(writing)!! <= 0)
        assertEquals(3_000, rule.settlesInMs(shownAgain))
    }
}

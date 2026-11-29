package de.markusressel.mkdocseditor.feature.editor.ui.compose

import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.SmartToy
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import de.markusressel.kodeeditor.library.compose.cursor.KodeEditorLabels
import de.markusressel.kodeeditor.library.compose.cursor.KodeEditorRemoteCursor
import de.markusressel.kodeeditor.library.compose.cursor.KodeEditorRemoteLabel
import de.markusressel.kodeeditor.library.compose.cursor.KodeEditorSettleRule
import de.markusressel.mkdocseditor.feature.avatar.data.Avatar
import de.markusressel.mkdocseditor.feature.avatar.ui.compose.UserAvatar
import de.markusressel.mkdocsrestclient.sync.automerge.RemotePeer

/**
 * The cursors of other users for the editor, which draws them and lets them glide. One cursor per client instance: a
 * user who leaves stays as a faint ghost for a while, and keeps the cursor, so it only turns faint.
 *
 * @param cursors what the editor draws
 * @param peers who each cursor belongs to, by its id, for the label
 */
internal class RemoteCursors(
    val cursors: List<KodeEditorRemoteCursor>,
    private val peers: Map<String, Pair<RemotePeer, PeerCursorColors>>,
) {
    fun peerOf(cursor: KodeEditorRemoteCursor) = peers[cursor.id]
}

/**
 * @param remotePeers the other users in this document, resolved against the text of the editor
 * @param ghosts users who just left, drawn faint
 * @param background the editor background; carets are adjusted to stay visible on it
 * @param foreground the editor text color, for the outline of a name flag that is too close to [background]
 */
internal fun remoteCursorsOf(
    remotePeers: List<RemotePeer>,
    ghosts: List<RemotePeer>,
    background: Color,
    foreground: Color,
): RemoteCursors {
    val peers = LinkedHashMap<String, Pair<RemotePeer, PeerCursorColors>>()
    remotePeers.forEach { peers.putIfAbsent(it.instanceId, it to peerCursorColors(it.composeColor, background, foreground)) }
    // a live connection of the same instance wins over its ghost
    ghosts.forEach { peers.putIfAbsent(it.instanceId, it to peerCursorColors(it.composeColor, background, foreground, GHOST_ALPHA)) }
    val cursors = peers.mapNotNull { (id, entry) ->
        val (peer, colors) = entry
        if (peer.selections.isEmpty()) return@mapNotNull null
        KodeEditorRemoteCursor(
            id = id,
            // the end of a range is where the cursor is
            selections = peer.selections.map { TextRange(it.anchor, it.head) },
            caretColor = colors.caret,
            // as in the web client, and a ghost is faint here too
            selectionColor = colors.flag.copy(alpha = SELECTION_ALPHA * colors.flag.alpha),
            name = peer.label,
            payload = peer.labelOf(colors),
        )
    }
    return RemoteCursors(cursors, peers)
}

/**
 * What the label of a user shows, as the [payload][KodeEditorRemoteCursor.payload] of their cursor. It only changes
 * with the user, so the label is not composed again when the cursor moves.
 *
 * @param initials of the person, without the device, for the circle of a user without a picture
 * @param agent an AI agent, which gets the robot in its circle, as in the list of online users
 */
internal data class RemotePeerLabel(
    val avatar: Avatar?,
    val initials: String,
    val agent: Boolean,
    val colors: PeerCursorColors,
)

internal fun RemotePeer.labelOf(colors: PeerCursorColors) = RemotePeerLabel(
    avatar = avatarModel,
    initials = KodeEditorLabels.initialsOf(name),
    agent = agent != null,
    colors = colors,
)

/**
 * The label above the cursor of another user (or below it, on the first line): the name, with the profile picture in
 * front of it, and only the picture, the initials or the robot of an agent 3 seconds after the name was last shown in
 * full, also while they write on, like in the web client. A jump or a new view shows the name again.
 */
internal val RemotePeerLabels = KodeEditorRemoteLabel(KodeEditorSettleRule.afterShown(KodeEditorLabels.SETTLE_MS)) { state ->
    val label = state.payload as? RemotePeerLabel ?: return@KodeEditorRemoteLabel
    val colors = label.colors
    val style = MaterialTheme.typography.labelSmall
    // as high as the text, so the label keeps its height when it shrinks
    val height = with(LocalDensity.current) { style.lineHeight.toDp() }
    KodeEditorLabels.Calm(
        state = state,
        color = colors.flag,
        cornerRadius = FLAG_CORNER,
        full = {
            RemotePeerName(name = state.name, label = label, style = style, height = height)
        },
        compact = {
            KodeEditorLabels.CircleContent(
                modifier = colors.flagOutline?.let { Modifier.border(1.dp, it, CircleShape) } ?: Modifier,
                size = height,
            ) {
                RemotePeerPicture(label = label, name = state.name, style = style)
            }
        },
    )
}

/** the name of a user with their picture in front of it, without the background of the flag */
@Composable
private fun RemotePeerName(name: String, label: RemotePeerLabel, style: TextStyle, height: Dp) {
    val colors = label.colors
    Row(
        modifier = Modifier
            .then(colors.flagOutline?.let { Modifier.border(1.dp, it, FLAG_SHAPE) } ?: Modifier)
            .padding(horizontal = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (label.avatar != null) {
            UserAvatar(
                modifier = Modifier
                    .padding(vertical = 1.dp)
                    .size(height - 2.dp)
                    // faint like the rest of the label, for ghosts
                    .alpha(colors.flag.alpha),
                name = name,
                color = colors.flag.copy(alpha = 1f),
                avatar = label.avatar,
                textStyle = style,
            )
            Spacer(Modifier.width(2.dp))
        }
        Text(
            text = name,
            color = colors.flagText,
            style = style,
            maxLines = 1,
        )
    }
}

/** what the circle of a resting user shows */
@Composable
private fun RemotePeerPicture(label: RemotePeerLabel, name: String, style: TextStyle) {
    val colors = label.colors
    when {
        label.agent -> Icon(
            imageVector = Icons.Outlined.SmartToy,
            contentDescription = null,
            tint = colors.flagText,
            modifier = Modifier.fillMaxSize(0.75f),
        )

        label.avatar != null -> UserAvatar(
            modifier = Modifier
                .fillMaxSize()
                .alpha(colors.flag.alpha),
            name = name,
            color = colors.flag.copy(alpha = 1f),
            avatar = label.avatar,
            textStyle = style,
        )

        else -> Text(
            text = label.initials,
            color = colors.flagText,
            // two letters fit in the circle
            style = style.copy(fontSize = style.fontSize * INITIALS_SCALE),
            maxLines = 1,
        )
    }
}

private val FLAG_CORNER = 2.dp
private val FLAG_SHAPE = RoundedCornerShape(FLAG_CORNER)

/** how big the initials are in the circle, against the name */
private const val INITIALS_SCALE = 0.8f


/** how much the selection of another user shows */
private const val SELECTION_ALPHA = 0.25f

/** how much a ghost of a user who left shows */
private const val GHOST_ALPHA = 0.4f

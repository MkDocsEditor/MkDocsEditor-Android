package de.markusressel.mkdocseditor.feature.common.ui.compose.topbar

import androidx.compose.foundation.layout.size
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.mikepenz.iconics.compose.Image
import com.mikepenz.iconics.typeface.library.materialdesigniconic.MaterialDesignIconic
import de.markusressel.mkdocseditor.R
import de.markusressel.mkdocseditor.feature.avatar.data.ProfileBadge
import de.markusressel.mkdocseditor.feature.avatar.ui.compose.UserAvatar
import de.markusressel.mkdocseditor.feature.editor.ui.compose.fallbackPeerColor
import de.markusressel.mkdocseditor.feature.editor.ui.compose.parsePeerColor
import de.markusressel.mkdocseditor.feature.theme.MkDocsEditorTheme
import de.markusressel.mkdocseditor.util.compose.CombinedPreview

/**
 * Opens the profile. Shows the picture of the own account, or its initial, once it is known, else an icon.
 */
@Composable
internal fun ProfileAction(
    modifier: Modifier = Modifier,
    badge: ProfileBadge? = null,
    onClick: () -> Unit
) {
    val description = stringResource(R.string.auth_account_title)
    IconButton(
        modifier = modifier.semantics { contentDescription = description },
        onClick = onClick
    ) {
        if (badge != null) {
            UserAvatar(
                modifier = Modifier.size(32.dp),
                name = badge.name,
                color = parsePeerColor(badge.color) ?: fallbackPeerColor(badge.username),
                avatar = badge.avatar,
            )
        } else {
            Image(
                asset = MaterialDesignIconic.Icon.gmi_account,
                colorFilter = ColorFilter.tint(MaterialTheme.colorScheme.onSurface)
            )
        }
    }
}

@CombinedPreview
@Composable
private fun ProfileActionPreview() {
    MkDocsEditorTheme {
        ProfileAction(
            badge = ProfileBadge(name = "Markus", username = "markus", color = "#1971C2", avatar = null),
            onClick = {}
        )
    }
}

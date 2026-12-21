package de.markusressel.mkdocseditor.feature.common.ui.compose.topbar

import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import com.mikepenz.iconics.compose.Image
import com.mikepenz.iconics.typeface.library.materialdesigniconic.MaterialDesignIconic
import de.markusressel.mkdocseditor.R
import de.markusressel.mkdocseditor.feature.theme.MkDocsEditorTheme
import de.markusressel.mkdocseditor.feature.uploads.domain.UploadsBadge
import de.markusressel.mkdocseditor.util.compose.CombinedPreview

/** opens the uploads screen; the badge counts the own files on their way, red while one of them needs the user */
@Composable
internal fun UploadsAction(
    modifier: Modifier = Modifier,
    badge: UploadsBadge,
    onClick: () -> Unit,
) {
    IconButton(modifier = modifier.testTag("uploads-action"), onClick = onClick) {
        UploadsBadgeBox(badge) {
            Image(
                asset = MaterialDesignIconic.Icon.gmi_cloud_upload,
                contentDescription = stringResource(R.string.uploads_action),
                colorFilter = ColorFilter.tint(MaterialTheme.colorScheme.onSurface)
            )
        }
    }
}

/** [content] with the count of [badge] on it, nothing without one */
@Composable
internal fun UploadsBadgeBox(badge: UploadsBadge?, content: @Composable () -> Unit) {
    // files of other accounts alone show the button, but no number: they are not this account's
    if (badge == null || badge.count == 0) {
        content()
        return
    }
    BadgedBox(
        badge = {
            if (badge.failed > 0) {
                Badge { Text(badge.failed.toString()) }
            } else {
                Badge(containerColor = MaterialTheme.colorScheme.primary) { Text(badge.count.toString()) }
            }
        },
    ) { content() }
}

@CombinedPreview
@Composable
private fun UploadsActionPreview() {
    MkDocsEditorTheme {
        UploadsAction(badge = UploadsBadge(count = 3, failed = 1), onClick = {})
    }
}

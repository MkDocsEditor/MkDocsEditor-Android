package de.markusressel.mkdocseditor.feature.filebrowser.ui.compose.listentry

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.mikepenz.iconics.compose.Image
import com.mikepenz.iconics.typeface.library.materialdesigniconic.MaterialDesignIconic
import de.markusressel.mkdocseditor.R
import de.markusressel.mkdocseditor.feature.uploads.domain.LocalPageState

/** the line of an entry for a page or folder only this device has */
@Composable
internal fun LocalItemMark(state: LocalPageState) {
    val color = if (state == LocalPageState.Waiting) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error
    Row(
        modifier = Modifier.padding(start = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Image(
            modifier = Modifier.size(12.dp),
            asset = if (state == LocalPageState.Waiting) MaterialDesignIconic.Icon.gmi_cloud_off else MaterialDesignIconic.Icon.gmi_alert_circle,
            colorFilter = ColorFilter.tint(color),
        )
        Text(
            text = stringResource(
                when (state) {
                    LocalPageState.Waiting -> R.string.local_page_not_on_server
                    LocalPageState.Refused -> R.string.local_page_refused_in_list
                    LocalPageState.Deleted -> R.string.local_page_deleted_in_list
                }
            ),
            style = MaterialTheme.typography.bodySmall,
            color = color,
        )
    }
}

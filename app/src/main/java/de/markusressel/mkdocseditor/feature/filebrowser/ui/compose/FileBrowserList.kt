package de.markusressel.mkdocseditor.feature.filebrowser.ui.compose

import de.markusressel.mkdocseditor.feature.filebrowser.ui.compose.listentry.PendingListEntry
import de.markusressel.mkdocseditor.feature.uploads.domain.PendingFile
import de.markusressel.mkdocseditor.feature.dashboard.domain.FeedAudience
import de.markusressel.mkdocsrestclient.dashboard.FeedAuthorModel
import androidx.annotation.StringRes
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import de.markusressel.mkdocseditor.feature.filebrowser.ui.LocalItem
import de.markusressel.mkdocseditor.feature.uploads.domain.isMissingFolder
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.mikepenz.iconics.compose.Image
import com.mikepenz.iconics.typeface.library.materialdesigniconic.MaterialDesignIconic
import de.markusressel.mkdocseditor.R
import de.markusressel.mkdocseditor.feature.filebrowser.data.DocumentData
import de.markusressel.mkdocseditor.feature.filebrowser.data.FolderContent
import de.markusressel.mkdocseditor.feature.filebrowser.data.ResourceData
import de.markusressel.mkdocseditor.feature.filebrowser.data.SectionData
import de.markusressel.mkdocseditor.feature.filebrowser.ui.compose.listentry.DocumentListEntry
import de.markusressel.mkdocseditor.feature.filebrowser.ui.compose.listentry.ResourceListEntry
import de.markusressel.mkdocseditor.feature.filebrowser.ui.compose.listentry.SectionListEntry
import de.markusressel.mkdocseditor.feature.theme.MkDocsEditorTheme
import de.markusressel.mkdocseditor.util.compose.CombinedPreview
import java.util.Date

/**
 * @param content what is in the folder, null while that is unknown
 * @param isLoading whether the folder is loading: an unknown folder is not an empty one
 * @param ownFeedAudience the setting of a subfolder for "What's going on", null when it has none of its own
 * @param ownPageFeedAudience the same for a page
 * @param folderFeedAudience the setting of the open folder itself, null when it has none: inherited ones are not marked
 * @param onFolderFeedAudienceClicked opens the audience sheet of the open folder, read-only for a reader
 * @param pending the files on their way into the folder, own and others'
 */
@Composable
internal fun FileBrowserList(
    content: FolderContent?,
    onDocumentClicked: (DocumentData) -> Unit,
    onDocumentLongClicked: (DocumentData) -> Unit,
    onResourceClicked: (ResourceData) -> Unit,
    onResourceLongClicked: (ResourceData) -> Unit,
    onSectionClicked: (SectionData) -> Unit,
    onSectionLongClicked: (SectionData) -> Unit,
    modifier: Modifier = Modifier,
    isLoading: Boolean = false,
    unsyncedDocumentIds: Set<String> = emptySet(),
    keptTextDocumentIds: Set<String> = emptySet(),
    localItems: Map<String, LocalItem> = emptyMap(),
    ownFeedAudience: (SectionData) -> FeedAudience? = { null },
    ownPageFeedAudience: (DocumentData) -> FeedAudience? = { null },
    feedAccounts: List<FeedAuthorModel> = emptyList(),
    folderFeedAudience: FeedAudience? = null,
    onFolderFeedAudienceClicked: () -> Unit = {},
    pending: List<PendingFile> = emptyList(),
    onPendingClicked: (PendingFile) -> Unit = {},
    state: LazyListState = rememberLazyListState(),
) {
    LazyColumn(
        modifier = modifier,
        state = state,
        verticalArrangement = Arrangement.spacedBy(8.dp),
        // the last entry can be scrolled out from under the button
        contentPadding = PaddingValues(start = 16.dp, top = 16.dp, end = 16.dp, bottom = 128.dp),
    ) {
        if (folderFeedAudience != null) {
            item(key = "feed-audience") {
                FolderFeedAudienceMark(folderFeedAudience, feedAccounts, onFolderFeedAudienceClicked)
            }
        }

        if (pending.isNotEmpty()) {
            item(key = "pending") { ListHeadline(R.string.file_browser_pending_headline, Modifier.animateItem()) }
            items(pending, key = { "pending-${it.reservationId}" }) { file ->
                Box(Modifier.animateItem()) {
                    PendingListEntry(file = file, onClick = onPendingClicked)
                }
            }
        }

        if (content == null || content.isEmpty) {
            if (pending.isEmpty() && (content != null || !isLoading)) {
                item(key = "empty") {
                    EmptyPathView(
                        modifier = Modifier
                            .defaultMinSize(minHeight = 128.dp)
                            .fillMaxWidth()
                    )
                }
            }
            return@LazyColumn
        }

        if (content.sections.isNotEmpty()) {
            item(key = "sections") { ListHeadline(R.string.file_browser_sections_headline, Modifier.animateItem()) }
            items(content.sections, key = { "section-${it.id}" }) { section ->
                Box(Modifier.animateItem()) {
                    SectionListEntry(
                        item = section,
                        onClick = onSectionClicked,
                        onLongClick = onSectionLongClicked,
                        localState = localItems[section.id]?.state,
                        isMissing = isMissingFolder(section.id),
                        feedAudience = ownFeedAudience(section)?.let { audience ->
                            { FeedAudienceIndicator(audience, feedAccounts, size = 20.dp) }
                        },
                    )
                }
            }
        }

        if (content.documents.isNotEmpty()) {
            item(key = "documents") { ListHeadline(R.string.file_browser_documents_headline, Modifier.animateItem()) }
            items(content.documents, key = { "document-${it.id}" }) { document ->
                Box(Modifier.animateItem()) {
                    DocumentListEntry(
                        item = document,
                        onClick = onDocumentClicked,
                        onLongClick = onDocumentLongClicked,
                        // a page the server does not have is all unsynced
                        hasUnsyncedChanges = document.id in unsyncedDocumentIds && document.id !in localItems,
                        localState = localItems[document.id]?.state,
                        hasKeptText = document.id in keptTextDocumentIds,
                        feedAudience = ownPageFeedAudience(document)?.let { audience ->
                            { FeedAudienceIndicator(audience, feedAccounts, size = 20.dp) }
                        },
                    )
                }
            }
        }

        if (content.resources.isNotEmpty()) {
            item(key = "resources") { ListHeadline(R.string.file_browser_resources_headline, Modifier.animateItem()) }
            items(content.resources, key = { "resource-${it.id}" }) { resource ->
                Box(Modifier.animateItem()) {
                    ResourceListEntry(item = resource, onClick = onResourceClicked, onLongClick = onResourceLongClicked)
                }
            }
        }
    }
}

@Composable
private fun ListHeadline(@StringRes text: Int, modifier: Modifier = Modifier) {
    Text(
        modifier = modifier.padding(start = 8.dp, top = 8.dp),
        text = stringResource(id = text),
        style = MaterialTheme.typography.headlineSmall.copy(
            color = MaterialTheme.colorScheme.onSurface
        ),
    )
}

@Composable
private fun EmptyPathView(
    modifier: Modifier = Modifier
) {
    Column(
        modifier = modifier,
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Image(
            modifier = Modifier
                .size(32.dp),
            asset = MaterialDesignIconic.Icon.gmi_folder,
            colorFilter = ColorFilter.tint(MaterialTheme.colorScheme.onSurfaceVariant),
        )

        Text(
            modifier = Modifier.padding(16.dp),
            text = stringResource(id = R.string.file_browser_empty),
            style = MaterialTheme.typography.bodyMedium.copy(
                color = MaterialTheme.colorScheme.onSurface
            ),
        )
    }
}

@CombinedPreview
@Composable
private fun FileBrowserListEmptyPreview() {
    MkDocsEditorTheme {
        FileBrowserList(
            content = FolderContent(),
            onDocumentClicked = {},
            onDocumentLongClicked = {},
            onResourceClicked = {},
            onResourceLongClicked = {},
            onSectionClicked = {},
            onSectionLongClicked = {},
        )
    }
}

@CombinedPreview
@Composable
private fun FileBrowserListPreview() {
    MkDocsEditorTheme {
        FileBrowserList(
            content = FolderContent(
                sections = listOf(SectionData(
                    entityId = 1,
                    id = "1",
                    name = "Subsection",
                    subsections = listOf(),
                    documents = listOf(),
                    resources = listOf()
                )),
                documents = listOf(DocumentData(
                    entityId = 1,
                    id = "1",
                    name = "Sample Document",
                    filesize = 1234,
                    modtime = Date(),
                    content = null,
                    isOfflineAvailable = true
                )),
                resources = listOf(ResourceData(
                    entityId = 1,
                    id = "1",
                    name = "Sample Ressource.png",
                    filesize = 1234,
                    modtime = Date(),
                    isOfflineAvailable = true
                )),
            ),
            onDocumentClicked = {},
            onDocumentLongClicked = {},
            onResourceClicked = {},
            onResourceLongClicked = {},
            onSectionClicked = {},
            onSectionLongClicked = {},
        )
    }
}


/** "Activity shown to" the accounts of the setting of the open folder, which opens its sheet */
@Composable
private fun FolderFeedAudienceMark(audience: FeedAudience, accounts: List<FeedAuthorModel>, onClick: () -> Unit) {
    Row(
        modifier = Modifier
            .testTag("folder-feed-audience")
            .clip(RoundedCornerShape(50))
            .background(MaterialTheme.colorScheme.surfaceContainerHigh)
            .clickable(onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = stringResource(R.string.feed_audience_title),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        FeedAudienceIndicator(audience, accounts, modifier = Modifier.padding(start = 8.dp))
        Text(
            modifier = Modifier.padding(start = 8.dp),
            text = if (audience == FeedAudience.Only(emptyList())) {
                stringResource(R.string.feed_audience_nobody_label)
            } else {
                feedAudienceText(audience, accounts)
            },
            style = MaterialTheme.typography.bodyMedium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

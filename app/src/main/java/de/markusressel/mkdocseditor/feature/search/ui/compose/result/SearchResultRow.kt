package de.markusressel.mkdocseditor.feature.search.ui.compose.result

import android.text.format.DateUtils
import android.text.format.Formatter
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.mikepenz.iconics.compose.Image
import com.mikepenz.iconics.typeface.IIcon
import com.mikepenz.iconics.typeface.library.materialdesigniconic.MaterialDesignIconic
import de.markusressel.mkdocseditor.R
import de.markusressel.mkdocseditor.feature.editor.ui.compose.highlight.EditorColorScheme
import de.markusressel.mkdocseditor.feature.editor.ui.compose.rememberEditorPalette
import de.markusressel.mkdocseditor.feature.search.domain.SearchResultItem
import de.markusressel.mkdocseditor.feature.search.domain.SearchQuery
import de.markusressel.mkdocseditor.feature.theme.MkDocsEditorTheme
import de.markusressel.mkdocseditor.feature.theme.documentBackgroundColor
import de.markusressel.mkdocseditor.feature.theme.resourceBackgroundColor
import de.markusressel.mkdocseditor.feature.theme.sectionBackgroundColor
import de.markusressel.mkdocseditor.util.compose.CombinedPreview
import java.util.Date

private const val EXCERPT_LIMIT = 2

/**
 * A search result: what it is and its name, where it is, and for pages the lines that match
 */
@Composable
internal fun SearchResultRow(
    modifier: Modifier = Modifier,
    searchTerm: String,
    item: SearchResultItem,
    onItemClicked: (SearchResultItem) -> Unit,
    onItemLongClicked: (SearchResultItem) -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val icon: IIcon
    val details: String?
    var matchCount = 0
    var excerpts = emptyList<SearchResultItem.Document.ExcerptData>()
    val iconColor = when (item) {
        is SearchResultItem.Document -> {
            icon = MaterialDesignIconic.Icon.gmi_file
            details = item.modtime?.relativeToNow()
            matchCount = item.matchCount
            excerpts = item.excerpts
            colors.documentBackgroundColor
        }

        is SearchResultItem.Section -> {
            icon = MaterialDesignIconic.Icon.gmi_folder
            details = item.summary()
            colors.sectionBackgroundColor
        }

        is SearchResultItem.Resource -> {
            icon = MaterialDesignIconic.Icon.gmi_attachment
            details = item.summary()
            colors.resourceBackgroundColor
        }
    }

    Row(
        modifier = modifier
            .fillMaxWidth()
            .combinedClickable(
                onClick = { onItemClicked(item) },
                onLongClick = { onItemLongClicked(item) },
            )
            .padding(horizontal = 16.dp, vertical = 10.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Image(
            modifier = Modifier
                .padding(top = 2.dp)
                .size(18.dp),
            asset = icon,
            colorFilter = ColorFilter.tint(iconColor),
        )

        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    modifier = Modifier.weight(1f),
                    text = highlighted(item.name, SearchQuery(searchTerm).matchesIn(item.name)),
                    style = MaterialTheme.typography.titleSmall,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (matchCount > 0) {
                    Text(
                        text = pluralStringResource(R.plurals.search_match_count, matchCount, matchCount),
                        style = MaterialTheme.typography.labelSmall,
                        color = colors.primary,
                    )
                }
            }

            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                // the start is what gets cut: the folder right above the result tells the most
                Text(
                    modifier = Modifier.weight(1f),
                    text = item.path.joinToString(" › ").ifEmpty { stringResource(R.string.search_location_root) },
                    style = MaterialTheme.typography.labelSmall,
                    color = colors.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.StartEllipsis,
                )
                details?.let {
                    Text(
                        text = it,
                        style = MaterialTheme.typography.labelSmall,
                        color = colors.onSurfaceVariant,
                        maxLines = 1,
                    )
                }
            }

            if (item is SearchResultItem.Document) PageMetaMatches(item, SearchQuery(searchTerm))

            excerpts.take(EXCERPT_LIMIT).forEach { excerpt -> Excerpt(excerpt) }
        }
    }
}

/**
 * The description and the tags of the front matter, when the search found something in them: a page found by a tag
 * alone would otherwise show no reason
 */
@Composable
private fun PageMetaMatches(item: SearchResultItem.Document, query: SearchQuery) {
    val colors = MaterialTheme.colorScheme
    item.description?.let { description ->
        val matches = query.matchesIn(description)
        if (matches.isNotEmpty()) {
            Text(
                text = highlighted(description, matches),
                style = MaterialTheme.typography.bodySmall,
                color = colors.onSurfaceVariant,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
    val tags = item.tags.joinToString("  ") { "#$it" }
    val tagMatches = query.matchesIn(tags)
    if (tagMatches.isNotEmpty()) {
        Text(
            text = highlighted(tags, tagMatches),
            style = MaterialTheme.typography.labelSmall,
            color = colors.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/**
 * The heading as a label, and below it the line of the page, styled like code in the editor
 * so it reads as a quote from the page
 */
@Composable
private fun Excerpt(excerpt: SearchResultItem.Document.ExcerptData) {
    val palette = rememberEditorPalette()
    val colorScheme = remember(palette) { EditorColorScheme(palette) }
    val highlightedText = highlighted(excerpt.text, excerpt.matches) {
        // the editor's colors first, so the search term stays marked on top of them
        excerpt.tokens.forEach { token ->
            colorScheme.getStyles(token.rule).forEach { style -> addStyle(style(), token.range.first, token.range.last + 1) }
        }
    }
    Column(
        modifier = Modifier.padding(top = 4.dp),
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        excerpt.heading?.let { heading ->
            Text(
                text = heading,
                style = MaterialTheme.typography.labelSmall,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Text(
            modifier = Modifier
                .fillMaxWidth()
                .background(palette.codeBackground, RoundedCornerShape(4.dp))
                .padding(horizontal = 6.dp, vertical = 4.dp),
            text = buildAnnotatedString {
                if (excerpt.truncatedStart) append("…")
                append(highlightedText)
                if (excerpt.truncatedEnd) append("…")
            },
            style = MaterialTheme.typography.bodySmall,
            fontFamily = FontFamily.Monospace,
            color = palette.text,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun highlighted(
    text: String,
    matches: List<IntRange>,
    below: AnnotatedString.Builder.() -> Unit = {},
): AnnotatedString {
    val style = SpanStyle(
        background = MaterialTheme.colorScheme.primaryContainer,
        color = MaterialTheme.colorScheme.onPrimaryContainer,
        fontWeight = FontWeight.SemiBold,
    )
    return buildAnnotatedString {
        append(text)
        below()
        matches.forEach { addStyle(style, it.first, it.last + 1) }
    }
}

@Composable
private fun SearchResultItem.Section.summary(): String? = listOfNotNull(
    documentCount.takeIf { it > 0 }?.let { pluralStringResource(R.plurals.search_section_documents, it, it) },
    sectionCount.takeIf { it > 0 }?.let { pluralStringResource(R.plurals.search_section_sections, it, it) },
).joinToString(" · ").ifEmpty { null }

@Composable
private fun SearchResultItem.Resource.summary(): String? {
    val context = LocalContext.current
    return listOfNotNull(
        filesize.takeIf { it >= 0 }?.let { Formatter.formatShortFileSize(context, it) },
        modtime?.relativeToNow(),
    ).joinToString(" · ").ifEmpty { null }
}

private fun Date.relativeToNow(): String = DateUtils.getRelativeTimeSpanString(
    time,
    System.currentTimeMillis(),
    DateUtils.MINUTE_IN_MILLIS,
    DateUtils.FORMAT_ABBREV_RELATIVE,
).toString()

@CombinedPreview
@Composable
private fun SearchResultRowPreview() {
    MkDocsEditorTheme {
        SearchResultRow(
            searchTerm = "haft",
            item = SearchResultItem.Document(
                documentId = "1",
                documentName = "Versicherungen",
                excerpts = listOf(
                    SearchResultItem.Document.ExcerptData(
                        text = "Die Haftpflicht kostet 50 € im Jahr und läuft noch bis",
                        matches = listOf(4..7),
                        heading = "Beiträge",
                        truncatedEnd = true,
                    ),
                ),
                path = listOf("Allgemeinwissen", "Haushalt"),
                modtime = Date(),
                matchCount = 4,
            ),
            onItemClicked = {},
            onItemLongClicked = {},
        )
    }
}

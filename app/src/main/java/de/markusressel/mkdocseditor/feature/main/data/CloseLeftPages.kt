package de.markusressel.mkdocseditor.feature.main.data

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import cafe.adriel.voyager.core.screen.Screen
import cafe.adriel.voyager.navigator.Navigator
import de.markusressel.mkdocseditor.feature.activity.ui.compose.ActivityScreen
import de.markusressel.mkdocseditor.feature.search.ui.compose.SearchScreen
import de.markusressel.mkdocseditor.feature.uploads.ui.compose.UploadsScreen

/**
 * Takes the pages of the wiki the user left off a tab, wherever they are in its stack, so that Back never leads into
 * them. What is on top of them for another reason stays, like a sign-in. A tab that is not shown does it once it is.
 *
 * @param content the screens of [navigator]; none of them shows while it is about to be closed, not even for a frame:
 * a page restored after Android killed the app would open in the selected wiki
 */
@Composable
internal fun CloseLeftPages(navigator: Navigator, pages: WikiPages = rememberWikiPages(), content: @Composable () -> Unit) {
    val selected by pages.selected.collectAsState()
    val kept by pages.kept.collectAsState()
    val assigned by pages.assigned.collectAsState()
    // the wiki of the screens without an own one: search results, activity and uploads are of the selected wiki
    var shownScope by rememberSaveable { mutableStateOf(selected.scope) }

    val leaving = navigator.items.leftPages(pages, otherWiki = shownScope != selected.scope)
    LaunchedEffect(selected, kept, assigned, leaving.map { it.key }) {
        pages.leaveOthers()
        // some may stay now
        val left = navigator.items.leftPages(pages, otherWiki = shownScope != selected.scope)
        shownScope = selected.scope
        if (left.isNotEmpty()) navigator.replaceAll(navigator.items.filter { screen -> left.none { it === screen } })
    }
    val shown = navigator.lastItem
    if (leaving.none { it === shown }) content()
}

/**
 * Compare the result by identity: wikis share the ids of pages, and a page can be open twice.
 *
 * @param otherWiki whether the screens were opened in another wiki than the selected one
 */
private fun List<Screen>.leftPages(pages: WikiPages, otherWiki: Boolean): List<Screen> {
    var aboveLeftPage = false
    return filter { screen ->
        when (screen) {
            is WikiPage -> pages.closes(screen.key, screen.wiki).also { if (it) aboveLeftPage = true }
            SearchScreen, ActivityScreen, UploadsScreen -> otherWiki || aboveLeftPage
            else -> false
        }
    }
}

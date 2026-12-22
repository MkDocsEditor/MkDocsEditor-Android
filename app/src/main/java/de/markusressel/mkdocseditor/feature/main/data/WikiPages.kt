package de.markusressel.mkdocseditor.feature.main.data

import android.content.Context
import android.widget.Toast
import cafe.adriel.voyager.core.screen.ScreenKey
import com.github.ajalt.timberkt.Timber
import dagger.hilt.android.qualifiers.ApplicationContext
import de.markusressel.mkdocseditor.R
import de.markusressel.mkdocseditor.feature.backendconfig.common.data.WikiScope
import de.markusressel.mkdocseditor.feature.backendconfig.common.data.WikiSelection
import de.markusressel.mkdocseditor.feature.uploads.domain.WikiRef
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged

/** A screen with something of one wiki: it closes when the user selects another one, see [CloseLeftPages] */
internal interface WikiPage {
    /** null until the screen was shown; kept across process death, so it never opens in another wiki afterwards */
    var wiki: WikiRef?
}

/**
 * The pages of the wiki the user left, by selecting another server or account. What the server does not have yet is
 * written to the device first; a page that can't do that stays open, with its text.
 *
 * All calls must come from the main thread.
 */
@Singleton
internal class WikiPages(
    val selected: StateFlow<WikiSelection>,
    /** a page stays open: tells the user, with its title */
    private val onKept: (title: String) -> Unit,
) {
    @Inject
    constructor(wikiScope: WikiScope, @ApplicationContext context: Context) : this(
        selected = wikiScope.selection,
        onKept = { Toast.makeText(context, context.getString(R.string.wiki_page_not_stored, it), Toast.LENGTH_LONG).show() },
    )

    /** A page with a text of its own */
    interface Unsaved {
        val title: String

        /**
         * Writes what the server does not have to the device, and ends the connection. The page only closes after that.
         *
         * @return false when it could not be written: nothing changed then
         */
        fun leave(): Boolean
    }

    private class Open(val wiki: WikiRef, val page: Unsaved)

    private val open = LinkedHashMap<ScreenKey, Open>()

    private val _kept = MutableStateFlow<Set<ScreenKey>>(emptySet())

    /** the pages that stay open because their text could not be written */
    val kept: StateFlow<Set<ScreenKey>> = _kept.asStateFlow()

    private val _assigned = MutableStateFlow(0)

    /** counts the screens that got to know their wiki, some only after the user selected another one */
    val assigned: StateFlow<Int> = _assigned.asStateFlow()

    /** [screen] shows something of [wiki] */
    fun assign(screen: WikiPage, wiki: WikiRef) {
        screen.wiki = wiki
        _assigned.value++
    }

    /** [page] shows a page of [wiki] on the screen [key], until [closed] */
    fun opened(key: ScreenKey, wiki: WikiRef, page: Unsaved) {
        open[key] = Open(wiki, page)
    }

    fun closed(page: Unsaved) {
        val keys = open.filterValues { it.page === page }.keys.toSet()
        open -= keys
        _kept.value -= keys
    }

    /** also pages in tabs that are not shown: their screens only go once their tab is shown again, see [CloseLeftPages] */
    fun start(scope: CoroutineScope) {
        scope.launch { selected.collect { leaveOthers() } }
    }

    /** ends the pages of the wikis that are not selected any more; does nothing for those that ended already */
    fun leaveOthers() {
        for ((key, entry) in open.toMap()) {
            // a page that stayed open goes on when the user comes back to its wiki
            if (!isLeft(entry.wiki) || (key in kept.value && entry.wiki.scope == selected.value.scope)) continue
            if (entry.page.leave()) {
                open -= key
                _kept.value -= key
            } else if (key !in kept.value) {
                Timber.e { "The page $key of the wiki before could not be written, it stays open" }
                _kept.value += key
                onKept(entry.page.title)
            }
        }
    }

    /** whether the screen [key] with a page of [wiki] has to go; null for a page that was not shown yet */
    fun closes(key: ScreenKey, wiki: WikiRef?): Boolean = wiki != null && key !in kept.value && isLeft(wiki)

    /**
     * Whether something of the selected wiki can go to the screen [key] with a page of [wiki]. Not to a page that is about
     * to close, and not to one that only stays open because its text could not be written. A screen that does not know its
     * wiki yet was not shown yet, and opens in the selected one.
     */
    fun belongsToSelected(key: ScreenKey, wiki: WikiRef?): Boolean =
        wiki == null || (wiki.scope == selected.value.scope && !closes(key, wiki))

    /** whether the screen [key] with a page of [wiki] stays open while another wiki is selected, see [kept] */
    fun keptOfOther(key: ScreenKey, wiki: WikiRef): Flow<Boolean> =
        combine(kept, selected) { kept, selected -> key in kept && wiki.scope != selected.scope }.distinctUntilChanged()

    private fun isLeft(wiki: WikiRef): Boolean = wiki.isLeft(selected.value)
}

/** whether another wiki was selected since, also when the user came back to this one: its pages were closed meanwhile */
internal fun WikiRef.isLeft(selected: WikiSelection): Boolean =
    scope != selected.scope || (switches != WikiRef.NOT_KNOWN && switches != selected.switches)

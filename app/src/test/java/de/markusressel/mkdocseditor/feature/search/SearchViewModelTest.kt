package de.markusressel.mkdocseditor.feature.search

import androidx.lifecycle.SavedStateHandle
import de.markusressel.mkdocseditor.feature.main.data.MainNavigationRequests
import de.markusressel.mkdocseditor.feature.search.data.RecentSearchStore
import de.markusressel.mkdocseditor.feature.search.domain.SearchResultItem
import de.markusressel.mkdocseditor.feature.search.ui.SearchViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class SearchViewModelTest {

    private val navigation = MainNavigationRequests()
    private val keyValues = InMemoryKeyValues()
    private val viewModel by lazy {
        SearchViewModel({ emptyList() }, navigation, searchHistoryOnDevice(RecentSearchStore(keyValues)), SavedStateHandle())
    }

    @BeforeEach
    fun setUp() = Dispatchers.setMain(UnconfinedTestDispatcher())

    @AfterEach
    fun tearDown() = Dispatchers.resetMain()

    @Test
    fun `tapping a page opens it in place of the search, without moving the file browser`() = runTest {
        viewModel.onUiEvent(SearchViewModel.UiEvent.SearchResultClicked(SearchResultItem.Document("d", "page", emptyList())))

        assertEquals(SearchViewModel.UiAction.OpenDocument("d"), viewModel.events.first())
        assertNull(navigation.sectionToShow.value)
    }

    @Test
    fun `typing alone remembers nothing, tapping a result does`() = runTest {
        viewModel.onUiEvent(SearchViewModel.UiEvent.SearchInputChanged("haft"))
        assertEquals(emptyList(), viewModel.uiState.value.recentSearches)

        viewModel.onUiEvent(SearchViewModel.UiEvent.SearchResultClicked(SearchResultItem.Section("s", "folder")))
        assertEquals(listOf("haft"), viewModel.uiState.value.recentSearches)
    }

    @Test
    fun `submitting remembers the term, but not one that is too short`() = runTest {
        viewModel.onUiEvent(SearchViewModel.UiEvent.SearchRequested("a"))
        assertEquals(emptyList(), viewModel.uiState.value.recentSearches)

        viewModel.onUiEvent(SearchViewModel.UiEvent.SearchRequested("haft"))
        assertEquals(listOf("haft"), viewModel.uiState.value.recentSearches)
    }

    @Test
    fun `words of one letter are too short, however many there are`() = runTest {
        viewModel.onUiEvent(SearchViewModel.UiEvent.SearchInputChanged("a b"))
        assertTrue(viewModel.uiState.value.isInputTooShort)

        viewModel.onUiEvent(SearchViewModel.UiEvent.SearchInputChanged("a bc"))
        assertFalse(viewModel.uiState.value.isInputTooShort)
    }

    @Test
    fun `recent searches are only offered while the input is empty`() = runTest {
        RecentSearchStore(keyValues).remember("haft")
        assertTrue(viewModel.uiState.value.showRecentSearches)

        viewModel.onUiEvent(SearchViewModel.UiEvent.SearchInputChanged("h"))
        assertFalse(viewModel.uiState.value.showRecentSearches)

        viewModel.onUiEvent(SearchViewModel.UiEvent.SearchInputChanged(""))
        assertTrue(viewModel.uiState.value.showRecentSearches)
    }

    @Test
    fun `tapping a recent search searches for it and makes it the latest`() = runTest {
        RecentSearchStore(keyValues).apply {
            remember("first")
            remember("second")
        }
        viewModel.onUiEvent(SearchViewModel.UiEvent.RecentSearchClicked("first"))
        assertEquals("first", viewModel.uiState.value.currentSearchFilter)
        assertEquals(listOf("first", "second"), viewModel.uiState.value.recentSearches)
        assertFalse(viewModel.uiState.value.showRecentSearches)
    }

    /** Regression: a folder found on the dashboard went to a file browser that was not shown, or not there at all */
    @Test
    fun `tapping a section closes the search and shows the section in the file browser`() = runTest {
        viewModel.onUiEvent(SearchViewModel.UiEvent.SearchResultClicked(SearchResultItem.Section("s", "folder")))

        assertEquals(SearchViewModel.UiAction.NavigateBack, viewModel.events.first())
        assertEquals("s", navigation.sectionToShow.value)
        assertNotNull(navigation.fileBrowserToRoot.value)
    }

    @Test
    fun `tapping a resource opens it in place of the search`() = runTest {
        viewModel.onUiEvent(SearchViewModel.UiEvent.SearchResultClicked(SearchResultItem.Resource("r", "image")))

        assertEquals(SearchViewModel.UiAction.OpenResource("r"), viewModel.events.first())
        assertNull(navigation.sectionToShow.value)
    }

    @Test
    fun `clearing the input offers the recent searches again`() = runTest {
        RecentSearchStore(keyValues).remember("haft")
        viewModel.onUiEvent(SearchViewModel.UiEvent.SearchInputChanged("haft und"))
        assertFalse(viewModel.uiState.value.showRecentSearches)

        viewModel.onUiEvent(SearchViewModel.UiEvent.SearchInputChanged(""))

        assertEquals("", viewModel.uiState.value.currentSearchFilter)
        assertTrue(viewModel.uiState.value.showRecentSearches)
    }
}

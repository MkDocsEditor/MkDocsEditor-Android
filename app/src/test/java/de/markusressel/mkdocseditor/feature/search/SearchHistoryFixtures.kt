package de.markusressel.mkdocseditor.feature.search

import de.markusressel.mkdocseditor.feature.search.data.RecentSearchStore
import de.markusressel.mkdocseditor.feature.search.data.SearchHistoryRepository
import de.markusressel.mkdocseditor.feature.search.data.SearchHistoryStore

/** the history of a device that is not signed in: it stays on the device */
internal fun searchHistoryOnDevice(deviceHistory: RecentSearchStore) = SearchHistoryRepository(
    store = SearchHistoryStore(InMemoryKeyValues()),
    deviceHistory = deviceHistory,
    account = { null },
    serverHasHistory = { false },
    server = { _, _ -> error("no server") },
    requestSync = {},
)

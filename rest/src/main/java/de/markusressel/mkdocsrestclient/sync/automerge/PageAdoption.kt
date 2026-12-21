package de.markusressel.mkdocsrestclient.sync.automerge

/**
 * What the server answered to the registration of a page created on this device (`done`, docs/offline-resources.md
 * section 7 in the backend)
 *
 * @param localId the id the page had on this device, see [LocalIds]
 * @param finalId the id of the page on the server
 * @param epoch the lineage the server started for it
 * @param heads the heads the server adopted: those of the bytes of the first registration
 * @param uuid the uuid of its document state, the reservation id
 */
data class PageAdoption(
    val localId: String,
    val finalId: String,
    val epoch: String,
    val heads: List<String>,
    val uuid: String,
)

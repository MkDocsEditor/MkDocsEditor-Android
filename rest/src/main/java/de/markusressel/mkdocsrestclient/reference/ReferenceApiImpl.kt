package de.markusressel.mkdocsrestclient.reference

import com.github.kittinunf.fuel.core.FuelError
import com.github.kittinunf.fuel.core.Method
import com.github.kittinunf.result.Result
import de.markusressel.mkdocsrestclient.RequestKind
import de.markusressel.mkdocsrestclient.RequestManager

class ReferenceApiImpl(
    private val requestManager: RequestManager,
) : ReferenceApi {

    override suspend fun getDocumentReferences(documentId: String): Result<DocumentReferencesModel, FuelError> =
        requestManager.doRequest(url = "/document/$documentId/references/", method = Method.GET)

    override suspend fun getAuthorship(documentId: String): Result<AuthorshipModel, FuelError> =
        requestManager.doRequest(url = "/document/$documentId/authorship/", method = Method.GET)

    override suspend fun getBacklinks(type: String, id: String): Result<BacklinksModel, FuelError> =
        requestManager.doRequest(url = "/$type/$id/backlinks/", method = Method.GET)

    override suspend fun getLink(fromDocumentId: String, toId: String, anchor: String?): Result<LinkResultModel, FuelError> =
        requestManager.doRequest(
            url = "/link/",
            urlParameters = listOfNotNull("from" to fromDocumentId, "to" to toId, anchor?.let { "anchor" to it }),
            method = Method.GET,
        )

    override suspend fun move(request: MoveRequestModel): Result<MoveResultModel, FuelError> =
        requestManager.doJsonRequest(
            url = "/move/",
            method = Method.POST,
            jsonData = request,
            // a move rewrites every document that links to the item, also its dry run reads them all
            kind = RequestKind.LongAction,
        )

    override suspend fun getMoved(oldIds: List<String>): Result<MovedListModel, FuelError> =
        requestManager.doRequest(
            url = "/moved/",
            urlParameters = oldIds.map { "id" to it },
            method = Method.GET,
            // opening a document waits for this answer, and a coroutine timeout can not end a blocking request
            kind = RequestKind.Blocking,
        )

    override suspend fun getLinkedResources(): Result<LinkedResourcesModel, FuelError> =
        // the server reads the reference index of the whole wiki
        requestManager.doRequest(url = "/references/resources/", method = Method.GET, kind = RequestKind.LongAction)
}

@file:Suppress("UNCHECKED_CAST")

package de.markusressel.mkdocsrestclient

import de.markusressel.mkdocsrestclient.dashboard.FeedAudiencesModel
import de.markusressel.mkdocsrestclient.dashboard.FeedFilter
import de.markusressel.mkdocsrestclient.dashboard.FeedPageModel
import de.markusressel.mkdocsrestclient.history.BlameModel
import de.markusressel.mkdocsrestclient.history.DocumentChangesModel
import de.markusressel.mkdocsrestclient.history.HistoryDiffModel
import de.markusressel.mkdocsrestclient.history.SeenModel
import de.markusressel.mkdocsrestclient.history.HistoryEntryModel
import de.markusressel.mkdocsrestclient.history.RevertCheckModel
import de.markusressel.mkdocsrestclient.dashboard.PinScope
import de.markusressel.mkdocsrestclient.dashboard.PinsModel
import de.markusressel.mkdocsrestclient.reference.AuthorshipModel
import com.github.kittinunf.fuel.core.FuelError
import com.github.kittinunf.result.Result
import com.github.kittinunf.result.map
import de.markusressel.mkdocsrestclient.document.DocumentModel
import de.markusressel.mkdocsrestclient.mkdocs.MkDocsConfigModel
import de.markusressel.mkdocsrestclient.qr.QrCodeModel
import de.markusressel.mkdocsrestclient.mkdocs.MkDocsConfigThemeModel
import de.markusressel.mkdocsrestclient.mkdocs.MkDocsConfigThemePalette
import de.markusressel.mkdocsrestclient.reference.BacklinksModel
import de.markusressel.mkdocsrestclient.reference.DocumentReferencesModel
import de.markusressel.mkdocsrestclient.reference.LinkResultModel
import de.markusressel.mkdocsrestclient.reference.LinkedResourcesModel
import de.markusressel.mkdocsrestclient.resource.ConditionalDeleteAnswer
import de.markusressel.mkdocsrestclient.reference.MoveRequestModel
import de.markusressel.mkdocsrestclient.reference.MoveResultModel
import de.markusressel.mkdocsrestclient.reference.MovedListModel
import de.markusressel.mkdocsrestclient.reservation.ReservationContentAnswer
import de.markusressel.mkdocsrestclient.reservation.ReservationModel
import de.markusressel.mkdocsrestclient.reservation.ReservationRequestModel
import de.markusressel.mkdocsrestclient.reservation.ReservationResponseModel
import de.markusressel.mkdocsrestclient.resource.ResourceModel
import de.markusressel.mkdocsrestclient.searchhistory.SearchHistoryModel
import de.markusressel.mkdocsrestclient.searchhistory.SearchHistorySyncModel
import de.markusressel.mkdocsrestclient.section.SectionModel
import java.util.Date
import kotlin.reflect.KClass

object DemoData {

    val Document11 = DocumentModel(
        id = "document11",
        name = "Document 11",
        type = "Document",
        filesize = 1024,
        modtime = Date(),
    )
    val Document12 = DocumentModel(
        id = "document12",
        name = "Document 12",
        type = "Document",
        filesize = 1024,
        modtime = Date(),
    )
    val Resource11 = ResourceModel(
        id = "resource11",
        name = "Resource 11",
        type = "Resource",
        filesize = 1024,
        modtime = Date()
    )
    val Section1 = SectionModel(
        id = "Section1",
        name = "Folder 1",
        subsections = emptyList(),
        documents = listOf(
            Document11,
            Document12,
        ),
        resources = listOf(
            Resource11
        ),
    )


    val Document1 = DocumentModel(
        id = "document1",
        name = "Document 1",
        type = "Document",
        filesize = 1024,
        modtime = Date(),
    )
    val Resource1 = ResourceModel(
        id = "resource1",
        name = "Resource 1",
        type = "Resource",
        filesize = 1024,
        modtime = Date()
    )
    val RootSection = SectionModel(
        id = "root",
        name = "ROOT",
        subsections = listOf(Section1),
        documents = listOf(
            Document1
        ),
        resources = listOf(
            Resource1
        )
    )
}

class DummyMkDocsRestClient : IMkDocsRestClient {

    // the demo has no server that could take files
    override suspend fun registerReservations(request: ReservationRequestModel): Result<ReservationResponseModel, FuelError> =
        Result.error(FuelError.wrap(Exception("The demo can not upload files")))

    override suspend fun listReservations(): Result<List<ReservationModel>, FuelError> = Result.success(emptyList())

    override suspend fun sendReservationContent(
        reservationId: String,
        file: java.io.File,
        offset: Long,
        length: Long,
        totalSize: Long,
        onProgress: (doneBytes: Long, totalBytes: Long) -> Unit,
    ): Result<ReservationContentAnswer, FuelError> = Result.error(FuelError.wrap(Exception("The demo can not upload files")))

    override suspend fun cancelReservation(reservationId: String, sha256: String?): Result<Unit, FuelError> = Result.success(Unit)

    override suspend fun isHostAlive(): Result<String, FuelError> {
        return Result.success("")
    }

    override suspend fun getItemTree(): Result<SectionModel, FuelError> {
        return Result.success(DemoData.RootSection)
    }

    override suspend fun getSectionTree(): Result<SectionModel, FuelError> {
        return Result.success(DemoData.RootSection)
    }

    override suspend fun getSection(id: String): Result<SectionModel, FuelError> {
        return Result.success(
            DemoData.RootSection.findRecursive<SectionModel> {
                it.id == id
            } ?: return Result.error(FuelError.wrap(Exception("Section not found")))
        )
    }

    override suspend fun createSection(
        parentId: String,
        name: String
    ): Result<SectionModel, FuelError> {
        return Result.success(
            SectionModel(
                id = "newSection",
                name = name,
                subsections = emptyList(),
                documents = emptyList(),
                resources = emptyList(),
            )
        )
    }

    override suspend fun renameSection(id: String, name: String): Result<SectionModel, FuelError> {
        return Result.success(
            SectionModel(
                id = id,
                name = name,
                subsections = emptyList(),
                documents = emptyList(),
                resources = emptyList(),
            )
        )
    }

    override suspend fun deleteSection(id: String, force: Boolean): Result<String, FuelError> {
        return Result.success("")
    }

    override suspend fun getDocument(id: String): Result<DocumentModel, FuelError> {
        return DemoData.RootSection.findRecursive<DocumentModel> {
            it.id == id
        }?.let {
            Result.success(it)
        } ?: Result.error(FuelError.wrap(Exception("Document not found")))
    }

    override suspend fun getDocumentContent(id: String, kind: RequestKind): Result<String, FuelError> {
        return DemoData.RootSection.findRecursive<DocumentModel> {
            it.id == id
        }?.let {
            Result.success("This is the content of document ${it.name}")
        } ?: Result.error(FuelError.wrap(Exception("Document not found")))
    }

    override suspend fun createDocument(
        parentId: String,
        name: String
    ): Result<DocumentModel, FuelError> {
        return Result.success(
            DocumentModel(
                id = "newDocument",
                name = name,
                type = "Document",
                filesize = 1024,
                modtime = Date(),
            )
        )
    }

    override suspend fun renameDocument(
        id: String,
        name: String
    ): Result<DocumentModel, FuelError> {
        return Result.success(
            DocumentModel(
                id = id,
                name = name,
                type = "Document",
                filesize = 1024,
                modtime = Date(),
            )
        )
    }

    override suspend fun deleteDocument(id: String, force: Boolean): Result<String, FuelError> {
        return Result.success("")
    }

    override suspend fun getResource(id: String): Result<ResourceModel, FuelError> {
        return Result.success(
            DemoData.RootSection.findRecursive<ResourceModel> {
                it.id == id
            } ?: return Result.error(FuelError.wrap(Exception("Resource not found")))
        )
    }

    override suspend fun getResourceThumbnail(id: String, size: Int, cached: CachedDownload?, maxBytes: Long): Result<CachedDownload, FuelError> =
        Result.error(FuelError.wrap(Exception("The demo has no model previews")))

    override suspend fun getResourceModel(id: String, maxBytes: Long, cached: CachedDownload?): Result<CachedDownload, FuelError> =
        Result.error(FuelError.wrap(Exception("The demo has no model previews")))

    override suspend fun downloadResource(
        id: String,
        onProgress: (doneBytes: Long, totalBytes: Long) -> Unit,
    ): Result<ByteArray, FuelError> {
        return DemoData.RootSection.findRecursive<ResourceModel> {
            it.id == id
        }?.let {
            Result.success("This is the content of resource ${it.name}".encodeToByteArray())
        } ?: Result.error(FuelError.wrap(Exception("Resource not found")))
    }

    override suspend fun downloadResourceTo(
        id: String,
        target: java.io.File,
        onProgress: (doneBytes: Long, totalBytes: Long) -> Unit,
    ): Result<java.io.File, FuelError> =
        downloadResource(id, onProgress).map { bytes -> target.also { it.writeBytes(bytes) } }

    override suspend fun renameResource(
        id: String,
        name: String
    ): Result<ResourceModel, FuelError> {
        return Result.success(
            ResourceModel(
                id = id,
                name = name,
                type = "Resource",
                filesize = 1024,
                modtime = Date()
            )
        )
    }

    override suspend fun deleteResource(id: String): Result<String, FuelError> {
        return Result.success("")
    }

    override suspend fun deleteResourceIf(id: String, sha256: String): Result<ConditionalDeleteAnswer, FuelError> =
        Result.success(ConditionalDeleteAnswer.Deleted)

    override fun enableLogging() {}
    override fun disableLogging() {}

    override suspend fun getDocumentReferences(documentId: String): Result<DocumentReferencesModel, FuelError> =
        Result.error(FuelError.wrap(UnsupportedOperationException("not in the demo")))

    override suspend fun getAuthorship(documentId: String): Result<AuthorshipModel, FuelError> =
        Result.error(FuelError.wrap(UnsupportedOperationException("not in the demo")))

    override suspend fun getBacklinks(type: String, id: String): Result<BacklinksModel, FuelError> =
        Result.error(FuelError.wrap(UnsupportedOperationException("not in the demo")))

    override suspend fun getLink(fromDocumentId: String, toId: String, anchor: String?): Result<LinkResultModel, FuelError> =
        Result.error(FuelError.wrap(UnsupportedOperationException("not in the demo")))

    override suspend fun move(request: MoveRequestModel): Result<MoveResultModel, FuelError> =
        Result.error(FuelError.wrap(UnsupportedOperationException("not in the demo")))

    override suspend fun getMoved(oldIds: List<String>): Result<MovedListModel, FuelError> =
        Result.error(FuelError.wrap(UnsupportedOperationException("not in the demo")))

    override suspend fun getLinkedResources(): Result<LinkedResourcesModel, FuelError> = Result.success(LinkedResourcesModel())

    override suspend fun getPins(): Result<PinsModel, FuelError> = Result.success(PinsModel())

    override suspend fun pin(scope: PinScope, documentId: String): Result<PinsModel, FuelError> =
        Result.error(FuelError.wrap(UnsupportedOperationException("not in the demo")))

    override suspend fun unpin(scope: PinScope, documentId: String): Result<PinsModel, FuelError> =
        Result.error(FuelError.wrap(UnsupportedOperationException("not in the demo")))

    override suspend fun getFeed(before: String?, limit: Int, filter: FeedFilter?): Result<FeedPageModel, FuelError> =
        Result.success(FeedPageModel())

    override suspend fun getFeedAudiences(): Result<FeedAudiencesModel, FuelError> = Result.success(FeedAudiencesModel())

    override suspend fun setFeedAudience(sectionId: String, accountIds: List<String>?): Result<FeedAudiencesModel, FuelError> =
        Result.error(FuelError.wrap(UnsupportedOperationException("not in the demo")))

    override suspend fun removeFeedAudience(sectionId: String): Result<FeedAudiencesModel, FuelError> =
        Result.error(FuelError.wrap(UnsupportedOperationException("not in the demo")))

    override suspend fun setDocumentFeedAudience(documentId: String, accountIds: List<String>?): Result<FeedAudiencesModel, FuelError> =
        Result.error(FuelError.wrap(UnsupportedOperationException("not in the demo")))

    override suspend fun removeDocumentFeedAudience(documentId: String): Result<FeedAudiencesModel, FuelError> =
        Result.error(FuelError.wrap(UnsupportedOperationException("not in the demo")))

    override suspend fun getSearchHistory(): Result<SearchHistoryModel, FuelError> = Result.success(SearchHistoryModel())

    override suspend fun syncSearchHistory(changes: SearchHistorySyncModel): Result<SearchHistoryModel, FuelError> =
        Result.success(SearchHistoryModel())

    override suspend fun getDocumentHistory(documentId: String, limit: Int): Result<List<HistoryEntryModel>, FuelError> =
        Result.success(emptyList())

    override suspend fun getDocumentRevisionContent(documentId: String, revision: String): Result<String, FuelError> =
        Result.success("")

    override suspend fun getDocumentRevisionDiff(documentId: String, from: String, to: String): Result<String, FuelError> =
        Result.success("")

    override suspend fun getDocumentRevisionDiffHunks(documentId: String, from: String, to: String): Result<HistoryDiffModel, FuelError> =
        Result.success(HistoryDiffModel(from, to))

    override suspend fun getDocumentChanges(documentId: String, since: String?): Result<DocumentChangesModel, FuelError> =
        Result.success(DocumentChangesModel(seenToken = ""))

    override suspend fun putDocumentSeen(documentId: String, seenToken: String): Result<SeenModel, FuelError> =
        Result.success(SeenModel(Date(), seenToken))

    override suspend fun revertDocumentRevision(documentId: String, revision: String): Result<HistoryEntryModel, FuelError> =
        Result.error(FuelError.wrap(UnsupportedOperationException()))

    override suspend fun restoreDocumentRevision(documentId: String, revision: String): Result<String, FuelError> =
        Result.success("")

    override suspend fun checkDocumentRevert(documentId: String, revision: String): Result<RevertCheckModel, FuelError> =
        Result.success(RevertCheckModel(possible = false))

    override suspend fun restoreDocumentSection(
        documentId: String,
        revision: String,
        heading: String,
        headingOccurrence: Int,
    ): Result<String, FuelError> = Result.success("")

    override suspend fun getDocumentBlame(documentId: String): Result<BlameModel, FuelError> =
        Result.success(BlameModel(revision = "", lines = 0))

    override suspend fun getQrCode(key: String, scan: Boolean): Result<QrCodeModel, FuelError> =
        Result.error(FuelError.wrap(UnsupportedOperationException("not in the demo")))

    override suspend fun getMkDocsConfig(): Result<MkDocsConfigModel, FuelError> {
        return Result.success(
            MkDocsConfigModel(
                copyright = "© 2021",

                editUri = "",

                extra = emptyMap(),
                extraCss = emptyList(),
                markdownExtensions = emptyList(),

                repoName = "mkdocs",
                repoUrl = "https://repo.domain.com",

                siteAuthor = "John Doe",
                siteDescription = "Project documentation with Markdown",
                siteName = "MkDocs",

                theme = MkDocsConfigThemeModel(
                    name = "mkdocs",
                    palette = MkDocsConfigThemePalette(
                        Primary = "#000000",
                        Accent = "#FFFFFF"
                    ),
                    customDir = ""
                ),
            )
        )
    }
}

inline fun <reified T : Any> SectionModel.findRecursive(noinline filter: (T) -> Boolean): T? {
    return findRecursive(filter, T::class)
}

fun <T : Any> SectionModel.findRecursive(
    filter: (T) -> Boolean,
    kClass: KClass<T>
): T? {
    if (this::class == kClass && filter(this as T)) {
        return this
    }
    for (document in documents) {
        if (document::class == kClass && filter(document as T)) {
            return document
        }
    }
    for (resource in resources) {
        if (resource::class == kClass && filter(resource as T)) {
            return resource
        }
    }
    for (section in subsections) {
        val result = section.findRecursive<T>(filter, kClass)
        if (result != null) {
            return result
        }
    }
    return null
}
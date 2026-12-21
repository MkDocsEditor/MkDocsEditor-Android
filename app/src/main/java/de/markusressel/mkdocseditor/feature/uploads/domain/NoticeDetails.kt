package de.markusressel.mkdocseditor.feature.uploads.domain

import com.github.ajalt.timberkt.Timber
import com.github.kittinunf.fuel.core.FuelError
import com.github.kittinunf.result.Result
import com.github.kittinunf.result.map
import de.markusressel.mkdocseditor.auth.domain.AuthRepository
import de.markusressel.mkdocseditor.feature.uploads.data.LinkingSource
import de.markusressel.mkdocseditor.feature.uploads.data.ReplaceNotice
import de.markusressel.mkdocseditor.feature.uploads.data.ServerVersion
import de.markusressel.mkdocseditor.feature.uploads.data.UploadOwner
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import javax.inject.Inject

/**
 * What the server knows about one of the versions of a [ReplaceNotice]
 *
 * @param pages the pages that link to it, null while not known
 * @param picture a [File] or the bytes of an image, null without one
 */
internal data class VersionDetails(val pages: List<LinkingSource>? = null, val picture: Any? = null)

/** @param device the name of this device, the user's version comes from it */
internal data class NoticeDetails(
    val mine: VersionDetails = VersionDetails(),
    val other: VersionDetails = VersionDetails(),
    val device: String? = null,
) {
    /** nothing to ask the server for again */
    fun isComplete(notice: ReplaceNotice) = mine.pages != null && (notice.other == null || other.pages != null)
}

/** Loads what a notice shows besides the stored facts; without a connection the notice still works */
internal class LoadNoticeDetails(
    /** the server and account of a notice, null when it is not the selected one */
    private val sourceOf: suspend (UploadOwner) -> Source?,
    private val device: () -> String?,
) {
    /** what one server and this device know about versions; a seam for the tests */
    internal interface Source {
        suspend fun backlinks(resourceId: String): Result<List<LinkingSource>, FuelError>
        suspend fun thumbnail(resourceId: String): Result<ByteArray, FuelError>

        /** @return the user's version while it is kept on the device, null when it is not or shows no picture */
        fun keptPicture(mine: ServerVersion): File?
    }

    @Inject
    constructor(wikis: BoundWikis, authRepository: AuthRepository) : this(
        sourceOf = { owner -> wikis.of(owner)?.let(::WikiSource) },
        device = { authRepository.deviceName },
    )

    suspend operator fun invoke(notice: ReplaceNotice): NoticeDetails {
        val source = sourceOf(notice.owner) ?: return NoticeDetails(device = device())
        return NoticeDetails(
            mine = VersionDetails(
                pages = source.pagesOf(notice.mine),
                picture = withContext(Dispatchers.IO) { source.keptPicture(notice.mine) } ?: source.pictureOf(notice.mine),
            ),
            other = notice.other?.let { VersionDetails(source.pagesOf(it), source.pictureOf(it)) } ?: VersionDetails(),
            device = device(),
        )
    }

    private suspend fun Source.pagesOf(version: ServerVersion): List<LinkingSource>? = attempt("the pages that link to", version) { backlinks(version.id) }

    private suspend fun Source.pictureOf(version: ServerVersion): ByteArray? = attempt("a thumbnail of", version) { thumbnail(version.id) }

    private suspend fun <T : Any> attempt(what: String, version: ServerVersion, load: suspend () -> Result<T, FuelError>): T? = try {
        load().fold(success = { it }, failure = { throw it })
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Timber.w(e) { "Could not load $what ${version.path}" }
        null
    }

    private class WikiSource(private val wiki: BoundWiki) : Source {
        override suspend fun backlinks(resourceId: String) = wiki.deletes.api.backlinks(resourceId).map { it.linkingPages() }

        override suspend fun thumbnail(resourceId: String) = wiki.client.getResourceThumbnail(resourceId, PICTURE_PX).map { it.bytes }

        override fun keptPicture(mine: ServerVersion): File? =
            mine.sha256?.takeIf { StageFilesUseCase.mimeTypeOf(mine.name, null).startsWith("image/") }?.let(wiki.uploads.store::keptBytes)
    }

    private companion object {
        const val PICTURE_PX = 512
    }
}

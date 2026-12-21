package de.markusressel.mkdocseditor.feature.uploads.domain

import com.github.ajalt.timberkt.Timber
import de.markusressel.mkdocseditor.auth.domain.AuthRepository
import de.markusressel.mkdocseditor.feature.backendconfig.common.data.RegisteredFile
import de.markusressel.mkdocseditor.feature.backendconfig.common.data.WikiScope
import de.markusressel.mkdocseditor.feature.backendconfig.common.domain.GetCurrentBackendConfigFlowUseCase
import de.markusressel.mkdocseditor.feature.backendconfig.common.domain.GetCurrentBackendConfigUseCase
import de.markusressel.mkdocsrestclient.IMkDocsRestClient
import de.markusressel.mkdocsrestclient.reservation.ReservationApi
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.withContext
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Files another account staged on this device for a server
 *
 * @param backendId the server they belong to
 * @param origin the same server as the staged files name it
 * @param account the username of that account
 * @param count all of them
 * @param waiting those that go to the server at that account's next sign-in, not those the server refused for good
 */
data class OtherAccountFiles(val backendId: Long, val origin: String, val account: String, val count: Int, val waiting: Int)

/**
 * The files other accounts staged on the selected server. This account sees only how many there are, never registers
 * or sends them, and can discard them only behind a warning (section 16 of docs/offline-resources.md in the backend).
 * Discarding also cancels those the server had registered, with the hash of their bytes.
 */
@Singleton
internal class OtherAccountsFiles @Inject constructor(
    private val backend: GetCurrentBackendConfigUseCase,
    selectedBackend: GetCurrentBackendConfigFlowUseCase,
    authRepository: AuthRepository,
    private val owners: UploadOwners,
    private val wikiScope: WikiScope,
    private val restClient: IMkDocsRestClient,
) {
    private val discarded = MutableSharedFlow<Unit>(extraBufferCapacity = 1)

    /** read again when the server or the account changes, and after a discard */
    val waiting: Flow<List<OtherAccountFiles>> =
        merge(flow { emitAll(selectedBackend()) }.map { }, authRepository.sessionChanges.map { }, discarded)
            .onStart { emit(Unit) }
            .map { read() }

    private suspend fun read(): List<OtherAccountFiles> = try {
        withContext(Dispatchers.IO) {
            val config = backend() ?: return@withContext emptyList()
            val owner = owners.of(config.id, config.serverConfig ?: return@withContext emptyList()).owner
            wikiScope.otherAccountsFiles(config.id, owner.origin, owner.account)
                .map { (account, count) -> OtherAccountFiles(config.id, owner.origin, account, count.all, count.waiting) }
                .sortedBy { it.account }
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Timber.e(e) { "Could not count the files of other accounts" }
        emptyList()
    }

    /**
     * The files are lost for their account: they never reach the server. They are the ones the user was warned about,
     * on the server they were shown for, even if another one is selected meanwhile.
     */
    suspend fun discard(files: OtherAccountFiles) {
        val registered = withContext(Dispatchers.IO) {
            wikiScope.discardOtherAccountFiles(files.backendId, files.origin, files.account)
        }
        discarded.tryEmit(Unit)
        if (registered.isEmpty()) return
        // the client talks to the selected server: the registrations of another one stay until they expire
        if (backend()?.id != files.backendId) {
            Timber.w { "Not cancelling ${registered.size} registrations of ${files.account}: their server is no longer selected" }
            return
        }
        cancelRegistrations(restClient, registered)
    }
}

/**
 * Cancels registrations of another account whose files this device discarded, so their paths are free again. Best
 * effort: offline, or as a reader, they stay registered on the server until they expire (section 16 of
 * docs/offline-resources.md in the backend).
 *
 * @return how many the server cancelled
 */
internal suspend fun cancelRegistrations(api: ReservationApi, files: List<RegisteredFile>): Int =
    files.count { file ->
        api.cancelReservation(file.reservationId, file.sha256).fold(
            success = { true },
            failure = { error ->
                Timber.w(error) { "Could not cancel the registration ${file.reservationId} of another account on the server" }
                false
            },
        )
    }

package de.markusressel.mkdocseditor.feature.auth.common.domain

import de.markusressel.mkdocseditor.feature.auth.common.data.OwnAccounts
import de.markusressel.mkdocseditor.feature.avatar.data.ProfileBadge
import de.markusressel.mkdocseditor.feature.backendconfig.common.domain.GetCurrentBackendConfigFlowUseCase
import de.markusressel.mkdocseditor.feature.main.data.MainNavigationRequests
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import javax.inject.Inject

/**
 * The own account on the selected backend for the profile button, null while it is not known: signed out, offline, or
 * no backend. It is loaded again after each sign-in, which may be with another account.
 */
internal class ObserveProfileBadgeUseCase @Inject constructor(
    private val getCurrentBackendConfigFlowUseCase: GetCurrentBackendConfigFlowUseCase,
    private val ownAccounts: OwnAccounts,
    private val mainNavigationRequests: MainNavigationRequests,
) {
    @OptIn(ExperimentalCoroutinesApi::class)
    operator fun invoke(): Flow<ProfileBadge?> = combine(
        flow { emitAll(getCurrentBackendConfigFlowUseCase()) }.map { it?.id }.distinctUntilChanged(),
        mainNavigationRequests.authFlowsFinished,
    ) { backendId, _ -> backendId }
        .flatMapLatest<Long?, ProfileBadge?> { backendId ->
            if (backendId == null) {
                flowOf(null)
            } else {
                flow<ProfileBadge?> {
                    ownAccounts.load(backendId)
                    emitAll(ownAccounts.of(backendId).map { account -> account?.let { ProfileBadge.of(it, backendId) } })
                }
            }
        }
        .distinctUntilChanged()
}

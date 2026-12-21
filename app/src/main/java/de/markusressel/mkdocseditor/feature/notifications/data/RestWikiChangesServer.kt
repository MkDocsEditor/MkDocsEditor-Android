package de.markusressel.mkdocseditor.feature.notifications.data

import com.github.kittinunf.fuel.core.FuelError
import com.github.kittinunf.result.Result
import de.markusressel.mkdocseditor.auth.domain.AuthRepository
import de.markusressel.mkdocseditor.feature.backendconfig.common.data.toBackendRef
import de.markusressel.mkdocseditor.feature.notifications.domain.SignedInAccount
import de.markusressel.mkdocseditor.feature.notifications.domain.WikiChangesServer
import de.markusressel.mkdocseditor.feature.uploads.domain.BoundWikis
import de.markusressel.mkdocsrestclient.IMkDocsRestClient
import de.markusressel.mkdocsrestclient.dashboard.FeedPageModel
import de.markusressel.mkdocsrestclient.dashboard.PinsModel
import de.markusressel.mkdocsrestclient.reference.isUnsupportedEndpoint
import javax.inject.Inject

internal class RestWikiChangesServer @Inject constructor(
    private val wikis: BoundWikis,
    private val authRepository: AuthRepository,
) : WikiChangesServer {

    override suspend fun signedInAccount(): SignedInAccount? {
        val wiki = wikis.current() ?: return null
        val backend = wiki.backend.toBackendRef() ?: return null
        val username = authRepository.session(backend.id)?.username ?: return null
        // the session only knows the username, but the feed compares accounts by id
        val accountId = authRepository.authenticated(backend) { account(it).id }
        // another account signed in between
        if (username != wiki.owner.account || authRepository.session(backend.id)?.username != username) return null
        return RestAccount(wiki.client, backend.id, accountId)
    }

    private class RestAccount(
        private val client: IMkDocsRestClient,
        override val backendId: Long,
        override val accountId: String,
    ) : SignedInAccount {
        override suspend fun pins(): PinsModel? = client.getPins().orNullIfUnsupported()

        override suspend fun feed(before: String?, limit: Int): FeedPageModel? =
            client.getFeed(before = before, limit = limit).orNullIfUnsupported()
    }
}

private fun <T : Any> Result<T, FuelError>.orNullIfUnsupported(): T? = when (this) {
    is Result.Success -> value
    is Result.Failure -> if (error.isUnsupportedEndpoint()) null else throw error
}

package de.markusressel.mkdocseditor.feature.dashboard.domain

import com.github.kittinunf.result.Result
import de.markusressel.mkdocseditor.auth.api.ServerFeature
import de.markusressel.mkdocseditor.feature.common.data.ServerFeatures
import de.markusressel.mkdocseditor.auth.domain.AuthRepository
import de.markusressel.mkdocseditor.feature.notifications.domain.WikiChangesServer
import de.markusressel.mkdocseditor.feature.auth.common.data.AuthBackends
import de.markusressel.mkdocsrestclient.IMkDocsRestClient
import de.markusressel.mkdocsrestclient.dashboard.FeedAudienceModel
import de.markusressel.mkdocsrestclient.dashboard.FeedAudiencesModel
import timber.log.Timber
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/** who sees the changes of a folder in "What's going on" */
internal sealed interface FeedAudience {
    data object Everyone : FeedAudience

    /** @param accountIds empty: nobody sees the changes */
    data class Only(val accountIds: List<String>) : FeedAudience
}

/**
 * The audience of one folder
 *
 * @param own the setting of the folder itself, null when it has none
 * @param inherited what it has without its own setting
 * @param inheritedFrom the path of the folder [inherited] comes from, empty for the root, null when no folder above has a setting
 */
internal data class FolderAudience(
    val own: FeedAudience?,
    val inherited: FeedAudience,
    val inheritedFrom: String?,
) {
    val effective: FeedAudience get() = own ?: inherited

    val narrowed: Boolean get() = effective is FeedAudience.Only
}

/** @param active the ids of the active accounts, null when they are not known (a reader gets none) */
internal fun FeedAudienceModel.audience(active: Set<String>? = null): FeedAudience = when {
    everyone -> FeedAudience.Everyone
    // the server counts an audience of only deleted accounts as everyone, but an empty one as nobody
    accountIds.isNotEmpty() && active != null && accountIds.none { it in active } -> FeedAudience.Everyone
    else -> FeedAudience.Only(accountIds)
}

/** see [audienceOf], with the accounts of the answer as the active ones */
internal fun FeedAudiencesModel.audienceOf(path: String): FolderAudience =
    audiences.audienceOf(path, accounts.mapNotNull { it.accountId }.toSet().takeIf { it.isNotEmpty() })

/**
 * The nearest setting at or above a folder wins, as on the server
 *
 * @param path of the folder below the root, like `a/b`, empty for the root
 * @param active the ids of the active accounts, null when they are not known
 */
internal fun List<FeedAudienceModel>.audienceOf(path: String, active: Set<String>? = null): FolderAudience {
    val clean = path.trim('/')
    val byPath = associateBy { it.path.trim('/') }
    val own = byPath[clean]?.audience(active)
    val above = clean.split('/').filter { it.isNotEmpty() }.let { parts ->
        // the folders above, the nearest first, the root last
        (parts.size - 1 downTo 0).map { parts.take(it).joinToString("/") }
    }.takeIf { clean.isNotEmpty() }.orEmpty()
    val parent = above.firstNotNullOfOrNull { byPath[it] }
    return FolderAudience(
        own = own,
        inherited = parent?.audience(active) ?: FeedAudience.Everyone,
        inheritedFrom = parent?.path?.trim('/'),
    )
}

/**
 * The audience of an item: a folder by [audienceOf], a page by its own setting, else the one its folder has
 *
 * @param path of the folder like `a/b`, or of the page like `a/b/page.md`
 * @param page whether [path] is a page
 */
internal fun FeedAudiencesModel.audienceOfItem(path: String, page: Boolean): FolderAudience {
    if (!page) return audienceOf(path)
    val active = accounts.mapNotNull { it.accountId }.toSet().takeIf { it.isNotEmpty() }
    val clean = path.trim('/')
    val own = documents.firstOrNull { it.path.trim('/') == clean }
        ?.let { FeedAudienceModel(it.documentId, it.path, it.everyone, it.accountIds).audience(active) }
    val folderPath = clean.substringBeforeLast('/', "")
    val folder = audiences.audienceOf(folderPath, active)
    return FolderAudience(
        own = own,
        inherited = folder.effective,
        // the folder the page follows, or the one above it that the folder follows
        inheritedFrom = if (folder.own != null) folderPath else folder.inheritedFrom,
    )
}

/**
 * What the bar of an open page shows: the audience when the page has a setting of its own or is restricted, and while
 * its sheet is open, so the sheet does not lose the mark it was opened from. Nothing on a server without page settings.
 */
internal fun pageBarAudience(audience: FolderAudience?, pagesSupported: Boolean, sheetOpen: Boolean): FeedAudience? =
    audience?.takeIf { pagesSupported && (it.own != null || it.narrowed || sheetOpen) }?.effective

internal sealed interface AudienceOutcome {
    data class Changed(val audiences: FeedAudiencesModel) : AudienceOutcome

    /** only editors and admins change the audience */
    data object Forbidden : AudienceOutcome
}

/**
 * What the audience dialog of a folder and the marks of narrowed folders need. Only editors and admins get accounts to
 * choose from, so that is how the dialog tells who may change it.
 *
 * @param permission editors and admins change the audience, like the pins for everyone
 */
internal class FeedAudienceActions @Inject constructor(
    private val restClient: IMkDocsRestClient,
    private val features: ServerFeatures,
    val permission: FamilyPinPermission,
    private val server: WikiChangesServer,
    private val backends: AuthBackends,
    private val authRepository: AuthRepository,
) {
    private val _latest = MutableStateFlow<FeedAudiencesModel?>(null)

    /** the last settings the server answered with, null before the first answer */
    val latest = _latest.asStateFlow()

    suspend fun supported(): Boolean = features.has(ServerFeature.FEED_AUDIENCE)

    /** pages have a setting of their own as well */
    suspend fun pagesSupported(): Boolean = supported() && features.has(ServerFeature.FEED_AUDIENCE_DOCUMENTS)

    /** @return the settings, null on a server without them or when they could not be loaded */
    suspend fun current(): FeedAudiencesModel? {
        if (!supported()) {
            // another server may have been selected
            _latest.value = null
            return null
        }
        return restClient.getFeedAudiences().fold(
            success = { model -> model.also { _latest.value = it } },
            failure = {
                Timber.w(it, "Could not load the feed audiences")
                null
            },
        )
    }

    /** the own account, once it is known, and the session it belongs to: signing in as someone else changes it */
    private var ownAccount: Pair<OwnAccountKey, String>? = null

    private data class OwnAccountKey(val backendId: Long, val username: String)

    /**
     * @return the id of the signed-in account, null when it is not known (offline, or no session); "People" starts with
     * it. Asked for once per session.
     */
    suspend fun ownAccountId(): String? {
        val selected = backends.selected()?.id ?: return null
        val key = OwnAccountKey(selected, authRepository.session(selected)?.username ?: return null)
        ownAccount?.takeIf { it.first == key }?.let { return it.second }
        return try {
            server.signedInAccount()?.takeIf { it.backendId == selected }?.accountId?.also { ownAccount = key to it }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Timber.w(e, "Could not load the own account")
            null
        }
    }

    /**
     * @param id of the folder, or of the page with [page]
     * @param audience null removes the setting of the item, so it inherits again
     * @throws com.github.kittinunf.fuel.core.FuelError for every failure but a refusal
     */
    suspend fun set(id: String, audience: FeedAudience?, page: Boolean = false): AudienceOutcome {
        val result = when {
            page -> when (audience) {
                null -> restClient.removeDocumentFeedAudience(id)
                FeedAudience.Everyone -> restClient.setDocumentFeedAudience(id, null)
                is FeedAudience.Only -> restClient.setDocumentFeedAudience(id, audience.accountIds)
            }

            else -> when (audience) {
                null -> restClient.removeFeedAudience(id)
                FeedAudience.Everyone -> restClient.setFeedAudience(id, null)
                is FeedAudience.Only -> restClient.setFeedAudience(id, audience.accountIds)
            }
        }
        return when (result) {
            is Result.Success -> {
                _latest.value = result.value
                AudienceOutcome.Changed(result.value)
            }

            is Result.Failure -> if (result.error.response.statusCode == HTTP_FORBIDDEN) AudienceOutcome.Forbidden else throw result.error
        }
    }

    private companion object {
        const val HTTP_FORBIDDEN = 403
    }
}

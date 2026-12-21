package de.markusressel.mkdocseditor.feature.main.domain

import de.markusressel.mkdocseditor.feature.auth.common.data.AuthBackends
import de.markusressel.mkdocseditor.feature.common.data.WebClientLinks
import de.markusressel.mkdocseditor.feature.main.data.MainNavigationRequests
import timber.log.Timber
import javax.inject.Inject

/**
 * Opens a link to a page, folder or file of the web client in the app, like the header link of a printed page. The
 * server is the one whose web client the link points into, else the selected one.
 */
internal class OpenWebClientLinkUseCase @Inject constructor(
    private val backends: AuthBackends,
    private val navigation: MainNavigationRequests,
) {
    /** @return false when there is no server to open it on */
    suspend operator fun invoke(target: WebClientLinks.Target): Boolean {
        val selected = backends.selected()
        val owner = backends.all().firstOrNull { config ->
            config.webClientUrl?.let { WebClientLinks.isWebClientOf(it, target) } == true
        }
        if (owner != null && owner.id != selected?.id) {
            backends.select(owner)
        } else if (owner == null && selected == null) {
            Timber.w("No server to open ${target.kind} ${target.id} of ${target.webClient} on")
            return false
        }
        when (target.kind) {
            WebClientLinks.Kind.DOCUMENT -> navigation.openDocument(target.id)
            WebClientLinks.Kind.SECTION -> navigation.showSection(target.id)
            WebClientLinks.Kind.RESOURCE -> navigation.openResource(target.id)
        }
        // an id the server does not have opens like any other, and shows the screen's "not found"
        return true
    }
}

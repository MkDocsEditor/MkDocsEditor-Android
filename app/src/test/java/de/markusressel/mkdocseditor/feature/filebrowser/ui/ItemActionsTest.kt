package de.markusressel.mkdocseditor.feature.filebrowser.ui

import de.markusressel.mkdocseditor.R
import de.markusressel.mkdocsrestclient.reference.ItemRefModel
import com.github.kittinunf.fuel.core.FuelError
import com.github.kittinunf.fuel.core.HttpException
import com.github.kittinunf.fuel.core.Response
import com.github.kittinunf.fuel.core.requests.DefaultBody
import com.github.kittinunf.result.Result as FuelResult
import de.markusressel.mkdocseditor.auth.FakeAuthApi
import de.markusressel.mkdocseditor.auth.InMemoryTokenStore
import de.markusressel.mkdocseditor.auth.api.AccountInfo
import de.markusressel.mkdocseditor.auth.domain.AuthRepository
import de.markusressel.mkdocseditor.auth.okResponse
import de.markusressel.mkdocseditor.auth.token.AuthSession
import de.markusressel.mkdocseditor.feature.auth.FakeAuthBackends
import de.markusressel.mkdocseditor.feature.auth.backendConfig
import de.markusressel.mkdocseditor.feature.backendconfig.common.data.toBackendRef
import de.markusressel.mkdocseditor.feature.dashboard.domain.FamilyPinPermission
import de.markusressel.mkdocseditor.feature.dashboard.domain.FeedAudienceActions
import de.markusressel.mkdocseditor.feature.common.data.ServerFeatures
import de.markusressel.mkdocseditor.auth.api.ServerFeature
import de.markusressel.mkdocseditor.auth.api.ServerInfo
import de.markusressel.mkdocsrestclient.dashboard.FeedAudienceModel
import de.markusressel.mkdocsrestclient.dashboard.FeedAudiencesModel
import de.markusressel.mkdocsrestclient.dashboard.FeedDocumentAudienceModel
import de.markusressel.mkdocseditor.feature.dashboard.domain.PinActions
import de.markusressel.mkdocseditor.feature.dashboard.domain.SetPinUseCase
import de.markusressel.mkdocseditor.feature.filebrowser.data.DocumentData
import de.markusressel.mkdocsrestclient.dashboard.FeedAuthorModel
import de.markusressel.mkdocsrestclient.dashboard.PinModel
import de.markusressel.mkdocsrestclient.dashboard.PinScope
import de.markusressel.mkdocsrestclient.dashboard.PinsModel
import java.util.Date
import de.markusressel.mkdocseditor.feature.filebrowser.data.WikiItem
import de.markusressel.mkdocseditor.feature.filebrowser.data.WikiTree
import de.markusressel.mkdocseditor.feature.filebrowser.data.WikiTreeTest.Companion.doc
import de.markusressel.mkdocseditor.feature.filebrowser.data.WikiTreeTest.Companion.section
import de.markusressel.mkdocseditor.feature.filebrowser.domain.usecase.DeleteOutcome
import de.markusressel.mkdocseditor.feature.filebrowser.domain.usecase.LoadWikiTreeUseCase
import de.markusressel.mkdocseditor.feature.filebrowser.domain.usecase.MoveItemUseCase
import de.markusressel.mkdocsrestclient.DummyMkDocsRestClient
import de.markusressel.mkdocsrestclient.IMkDocsRestClient
import de.markusressel.mkdocsrestclient.reference.BacklinkModel
import de.markusressel.mkdocsrestclient.reference.ItemType
import de.markusressel.mkdocsrestclient.reference.MoveRequestModel
import de.markusressel.mkdocsrestclient.reference.MoveResultModel
import de.markusressel.mkdocsrestclient.sync.automerge.KeptText
import de.markusressel.mkdocsrestclient.sync.automerge.LocalDocumentStore
import de.markusressel.mkdocsrestclient.sync.automerge.StoredDocument
import de.markusressel.mkdocseditor.feature.dashboard.domain.FeedAudience
import de.markusressel.mkdocseditor.feature.notifications.domain.SignedInAccount
import de.markusressel.mkdocseditor.feature.notifications.domain.WikiChangesServer
import de.markusressel.mkdocsrestclient.dashboard.FeedPageModel
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import java.io.ByteArrayInputStream
import java.io.IOException
import java.net.URL
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ItemActionsTest {

    internal object NoStore : LocalDocumentStore {
        override fun load(documentId: String): StoredDocument? = null
        override fun save(documentId: String, document: StoredDocument) = Unit
        override fun ids(): List<String> = emptyList()
        override fun keepAside(documentId: String) = Unit
        override fun keepText(text: KeptText) = Unit
        override fun keptTexts(documentId: String) = emptyList<KeptText>()
        override fun discardKeptTexts(documentId: String) = Unit
        override fun move(fromDocumentId: String, toDocumentId: String) = Unit
    }

    private fun fuelError(status: Int, body: String) = FuelError.wrap(
        HttpException(status, "error"),
        Response(
            url = URL("http://localhost/move/"),
            statusCode = status,
            body = DefaultBody.from({ ByteArrayInputStream(body.toByteArray()) }, { body.length.toLong() }),
        ),
    )

    private val moveResult = MoveResultModel(
        dryRun = false,
        type = ItemType.SECTION,
        oldId = "s",
        newId = "s2",
        oldPath = "a",
        newPath = "b/a",
        moved = emptyList(),
        documents = emptyList(),
        config = emptyList(),
    )

    private val item = WikiItem.Section(section("s", "a"))
    private val state = MutableStateFlow(UiState())
    private val messages = mutableListOf<BrowserMessage>()
    private var reloads = 0
    private val deletes = mutableListOf<Pair<String, Boolean>>()
    private val deleted = mutableListOf<WikiItem>()
    private val seenOnDelete = mutableListOf<List<BacklinkModel>?>()

    private fun backlink(source: String, internal: Boolean = false) = BacklinkModel(
        source = ItemRefModel("document", source, "$source.md", source), kind = "link", line = 1, column = 1, destination = "a",
        anchor = "", target = ItemRefModel("section", "s", "a", "a"), internal = internal,
    )

    private fun actions(
        move: suspend (MoveRequestModel) -> FuelResult<MoveResultModel, FuelError> = { FuelResult.success(moveResult) },
        backlinks: suspend (WikiItem) -> Result<List<BacklinkModel>> = { Result.success(emptyList()) },
        tree: suspend () -> WikiTree? = { WikiTree(section("root", "root")) },
        delete: (force: Boolean) -> DeleteOutcome = { DeleteOutcome.Deleted },
        ownConnection: Boolean = false,
        pinClient: IMkDocsRestClient? = null,
        audienceClient: IMkDocsRestClient? = null,
        print: (suspend (WikiItem.Document) -> Unit)? = null,
    ): ItemActions {
        val client = object : IMkDocsRestClient by DummyMkDocsRestClient() {
            override suspend fun move(request: MoveRequestModel) = move(request)
        }
        return ItemActions(
            state = DialogSlot({ state.value.currentDialogState }) { change ->
                state.update { it.copy(currentDialogState = change(it.currentDialogState)) }
            },
            moveItem = MoveItemUseCase(wiki = { MoveItemUseCase.Wiki(client, NoStore) }),
            getBacklinks = backlinks,
            loadTree = tree,
            showMessage = { messages += it },
            reload = { reloads++ },
            deleteItem = { item, force, seen -> deletes += item.id to force; seenOnDelete += seen; delete(force) },
            ownConnection = ownConnection,
            onDeleted = { deleted += it },
            pins = pinClient?.let { PinActions(it, SetPinUseCase(it), FamilyPinPermission(authRepository, backends)) },
            audiences = audienceClient?.let {
                FeedAudienceActions(it, ServerFeatures(backends, authRepository), FamilyPinPermission(authRepository, backends), ownAccount, backends, authRepository)
            },
            print = print,
        )
    }

    private val authApi = FakeAuthApi()
    private val tokens = InMemoryTokenStore()
    private val authRepository = AuthRepository(tokens, { authApi }, deviceName = "Pixel 8")
    private val backend = backendConfig(7)
    private val backends = FakeAuthBackends(backend).apply { selectedId = backend.id }

    /** what the server answers to GET /account/, null when it can not be reached */
    private var serverRole: String? = null

    /** @param role the role the login answered with, null for a session from before roles were stored */
    private suspend fun signIn(role: String?) {
        if (role == null) {
            tokens.put(backend.id, AuthSession(token = "mds_token", expiresAt = null, username = "anna"))
        } else {
            authApi.onLogin = { _, _ -> okResponse(username = "anna", role = role) }
            authRepository.login(requireNotNull(backend.toBackendRef()), "anna", "pw")
        }
        authApi.onAccount = {
            AccountInfo(id = "a1", username = "anna", displayName = "Anna", role = serverRole ?: throw IOException("offline"))
        }
        authApi.calls.clear()
    }

    private val accountRequests get() = authApi.calls.count { it.startsWith("account:") }

    /** pins of a server where this account may only pin for itself */
    private inner class PinServer(private val mayPinForEveryone: Boolean) : IMkDocsRestClient by DummyMkDocsRestClient() {
        var pins = PinsModel()

        private fun pinOf(documentId: String) = PinModel(
            documentId = documentId,
            path = "$documentId.md",
            name = documentId,
            pinnedBy = FeedAuthorModel(accountId = "a1", displayName = "Anna", color = "#1971c2"),
            pinnedAt = Date(0),
        )

        override suspend fun getPins(): FuelResult<PinsModel, FuelError> = FuelResult.success(pins)

        override suspend fun pin(scope: PinScope, documentId: String) = change(scope) { it.filter { pin -> pin.documentId != documentId } + pinOf(documentId) }

        override suspend fun unpin(scope: PinScope, documentId: String) = change(scope) { it.filter { pin -> pin.documentId != documentId } }

        private fun change(scope: PinScope, update: (List<PinModel>) -> List<PinModel>): FuelResult<PinsModel, FuelError> {
            if (scope == PinScope.Family && !mayPinForEveryone) return FuelResult.error(fuelError(403, """{"code":"forbidden"}"""))
            pins = if (scope == PinScope.Family) pins.copy(family = update(pins.family)) else pins.copy(personal = update(pins.personal))
            return FuelResult.success(pins)
        }
    }

    private val page = WikiItem.Document(
        DocumentData(0, "d1", "shopping", 0, Date(0), content = null, isOfflineAvailable = false)
    )
    private val pinDialog get() = assertIs<DialogState.Pin>(state.value.currentDialogState)

    @Test
    fun `the pin dialog shows and changes whether a page is pinned`() = runTest {
        val server = PinServer(mayPinForEveryone = true)
        val actions = actions(pinClient = server)
        actions.onActionClicked(page, ItemAction.Pin)
        assertEquals(false, pinDialog.isPinned(PinScope.Personal))
        assertEquals(false, pinDialog.isPinned(PinScope.Family))

        actions.setPinned(PinScope.Personal, pinned = true)
        assertEquals(true, pinDialog.isPinned(PinScope.Personal))
        assertEquals(false, pinDialog.isPinned(PinScope.Family))

        actions.setPinned(PinScope.Family, pinned = true)
        actions.setPinned(PinScope.Personal, pinned = false)
        assertEquals(false, pinDialog.isPinned(PinScope.Personal))
        assertEquals(true, pinDialog.isPinned(PinScope.Family))
        assertEquals(listOf("d1"), server.pins.family.map { it.documentId })
    }

    @Test
    fun `a reader who pins for everyone is told that only editors can`() = runTest {
        val actions = actions(pinClient = PinServer(mayPinForEveryone = false))
        actions.onActionClicked(page, ItemAction.Pin)

        actions.setPinned(PinScope.Family, pinned = true)

        assertTrue(pinDialog.forbidden)
        assertEquals(false, pinDialog.working)
        assertEquals(false, pinDialog.isPinned(PinScope.Family))

        actions.setPinned(PinScope.Personal, pinned = true)
        assertEquals(false, pinDialog.forbidden)
        assertEquals(true, pinDialog.isPinned(PinScope.Personal))
    }

    @Test
    fun `a reader sees the switch for everyone disabled, without asking the server`() = runTest {
        signIn(role = "reader")
        val actions = actions(pinClient = PinServer(mayPinForEveryone = false))

        actions.onActionClicked(page, ItemAction.Pin)

        assertFalse(pinDialog.mayPinForEveryone)
        assertEquals(false, pinDialog.isPinned(PinScope.Family))
        assertEquals(0, accountRequests)
    }

    @Test
    fun `an editor may pin for everyone`() = runTest {
        signIn(role = "editor")
        val actions = actions(pinClient = PinServer(mayPinForEveryone = true))

        actions.onActionClicked(page, ItemAction.Pin)

        assertTrue(pinDialog.mayPinForEveryone)
        assertEquals(0, accountRequests)
    }

    @Test
    fun `an unknown role is asked for once and then remembered`() = runTest {
        signIn(role = null)
        serverRole = "reader"
        val actions = actions(pinClient = PinServer(mayPinForEveryone = false))

        actions.onActionClicked(page, ItemAction.Pin)
        assertFalse(pinDialog.mayPinForEveryone)

        actions.dismiss()
        serverRole = null
        actions.onActionClicked(page, ItemAction.Pin)
        assertFalse(pinDialog.mayPinForEveryone)
        assertEquals(1, accountRequests)
    }

    @Test
    fun `with an unknown role and no answer the switch stays, and the server decides`() = runTest {
        signIn(role = null)
        val actions = actions(pinClient = PinServer(mayPinForEveryone = false))

        actions.onActionClicked(page, ItemAction.Pin)
        assertTrue(pinDialog.mayPinForEveryone)

        actions.setPinned(PinScope.Family, pinned = true)
        assertTrue(pinDialog.forbidden)
        assertTrue(pinDialog.mayPinForEveryone)
    }

    @Test
    fun `a refused pin for everyone learns the new role`() = runTest {
        signIn(role = "editor")
        serverRole = "reader"
        val actions = actions(pinClient = PinServer(mayPinForEveryone = false))
        actions.onActionClicked(page, ItemAction.Pin)
        assertTrue(pinDialog.mayPinForEveryone)

        actions.setPinned(PinScope.Family, pinned = true)

        assertTrue(pinDialog.forbidden)
        assertFalse(pinDialog.mayPinForEveryone)
        assertEquals("reader", authRepository.role(backend.id))
    }

    @Test
    fun `pins that can not be loaded say so instead of showing switches`() = runTest {
        val offline = object : IMkDocsRestClient by DummyMkDocsRestClient() {
            override suspend fun getPins(): FuelResult<PinsModel, FuelError> = FuelResult.error(fuelError(500, ""))
        }
        val actions = actions(pinClient = offline)
        actions.onActionClicked(page, ItemAction.Pin)

        assertTrue(pinDialog.unavailable)
        assertNull(pinDialog.isPinned(PinScope.Personal))
    }

    private val moveDialog get() = assertIs<DialogState.Move>(state.value.currentDialogState)
    private val deleteDialog get() = assertIs<DialogState.DeleteConfirmation>(state.value.currentDialogState)

    @Test
    fun `print goes to the screen that prints pages, only for pages`() = runTest {
        val printed = mutableListOf<String>()
        val actions = actions(print = { printed += it.id })

        actions.onActionClicked(WikiItem.Document(doc("d1", "pie")), ItemAction.Print)
        actions.onActionClicked(item, ItemAction.Print)

        assertEquals(listOf("d1"), printed)
    }

    @Test
    fun `a page open elsewhere is deleted only after a second confirmation`() = runTest {
        val actions = actions(delete = { force -> if (force) DeleteOutcome.Deleted else DeleteOutcome.InUse })
        actions.onActionClicked(item, ItemAction.Delete)

        actions.applyDelete()
        assertTrue(deleteDialog.openElsewhere)
        assertEquals(false, deleteDialog.working)
        assertTrue(deleted.isEmpty())

        actions.applyDelete()
        assertEquals(listOf("s" to false, "s" to true), deletes)
        assertNull(state.value.currentDialogState)
        assertEquals(listOf<WikiItem>(item), deleted)
        assertEquals(1, reloads)
    }

    @Test
    fun `the editor of the page deletes it with force, it is open there itself`() = runTest {
        val actions = actions(ownConnection = true)
        actions.onActionClicked(item, ItemAction.Delete, openElsewhere = false)
        assertEquals(false, deleteDialog.openElsewhere)

        actions.applyDelete()
        assertEquals(listOf("s" to true), deletes)
        assertEquals(listOf<WikiItem>(item), deleted)
    }

    @Test
    fun `the editor says up front that others have the page open`() = runTest {
        actions(ownConnection = true).onActionClicked(item, ItemAction.Delete, openElsewhere = true)
        assertTrue(deleteDialog.openElsewhere)
    }

    @Test
    fun `a delete queued without a connection closes the dialog, says so, and carries the links shown`() = runTest {
        val links = listOf(backlink("p1"), backlink("inside", internal = true))
        val actions = actions(backlinks = { Result.success(links) }, delete = { DeleteOutcome.Queued })
        actions.onActionClicked(item, ItemAction.Delete)

        actions.applyDelete()

        assertEquals(listOf<List<BacklinkModel>?>(links), seenOnDelete)
        assertNull(state.value.currentDialogState)
        assertEquals(listOf<BrowserMessage>(BrowserMessage.Text(R.string.delete_queued)), messages)
        assertTrue(deleted.isEmpty(), "it is still on the server")
    }

    @Test
    fun `a delete of a signed-out account says that it waits for the sign-in`() = runTest {
        val actions = actions(delete = { DeleteOutcome.QueuedUntilSignIn })
        actions.onActionClicked(item, ItemAction.Delete)

        actions.applyDelete()

        assertNull(state.value.currentDialogState)
        assertEquals(listOf<BrowserMessage>(BrowserMessage.Text(R.string.delete_queued_signed_out)), messages)
        assertTrue(deleted.isEmpty(), "it is still on the server")
    }

    @Test
    fun `a failed delete closes the dialog and reports the error`() = runTest {
        val actions = actions(delete = { throw IllegalStateException("down") })
        actions.onActionClicked(item, ItemAction.Delete)

        assertFailsWith<IllegalStateException> { actions.applyDelete() }
        assertNull(state.value.currentDialogState)
        assertTrue(deleted.isEmpty())
    }

    @Test
    fun `moving loads the folders to choose from`() = runTest {
        actions().onActionClicked(item, ItemAction.Move)

        assertNotNull(moveDialog.tree)
        assertNull(moveDialog.error)
    }

    @Test
    fun `moving says when there are no folders to choose from`() = runTest {
        actions(tree = { null }).onActionClicked(item, ItemAction.Move)

        assertNull(moveDialog.tree)
        assertNotNull(moveDialog.error)
    }

    @Test
    fun `a preview comes before the move, and applying closes the dialog and reloads`() = runTest {
        val requests = mutableListOf<MoveRequestModel>()
        val actions = actions(move = { requests += it; FuelResult.success(moveResult) })
        actions.onActionClicked(item, ItemAction.Rename)

        actions.previewMove(null, "b")
        assertNotNull(moveDialog.preview)
        assertEquals(false, moveDialog.working)

        actions.applyMove()
        assertEquals(listOf(true, false), requests.map { it.dryRun })
        assertNull(state.value.currentDialogState)
        assertEquals(1, reloads)
        assertTrue((messages.single() as BrowserMessage.Moved).newPath.startsWith("b/a"))
    }

    @Test
    fun `going back from a preview keeps the dialog`() = runTest {
        val actions = actions()
        actions.onActionClicked(item, ItemAction.Rename)
        actions.previewMove(null, "b")

        actions.backToTarget()

        assertNull(moveDialog.preview)
    }

    @Test
    fun `a failed move stays in the dialog with the reason`() = runTest {
        val body = """{"code":"conflict","message":"exists already"}"""
        val actions = actions(move = { FuelResult.error(fuelError(409, body)) })
        actions.onActionClicked(item, ItemAction.Rename)

        actions.previewMove(null, "b")

        assertEquals("exists already", moveDialog.error?.message)
        assertEquals(false, moveDialog.working)
        assertEquals(0, reloads)
    }

    @Test
    fun `a move goes on after its dialog is closed, and its end still shows without closing another dialog`() = runTest {
        val answer = CompletableDeferred<FuelResult<MoveResultModel, FuelError>>()
        val actions = actions(move = { if (it.dryRun) FuelResult.success(moveResult) else answer.await() })
        actions.onActionClicked(item, ItemAction.Rename)
        actions.previewMove(null, "b")
        val job = launch(start = CoroutineStart.UNDISPATCHED) { actions.applyMove() }
        assertTrue(moveDialog.working)

        // the user closes the dialog while the server works, and opens another one
        val other = DialogState.Backlinks(WikiItem.Section(section("other", "other")))
        state.update { it.copy(currentDialogState = other) }
        answer.complete(FuelResult.success(moveResult))
        job.join()

        assertEquals(other, state.value.currentDialogState)
        assertIs<BrowserMessage.Moved>(messages.single())
        assertEquals(1, reloads)
    }

    @Test
    fun `a move that fails after its dialog was closed says so`() = runTest {
        val answer = CompletableDeferred<FuelResult<MoveResultModel, FuelError>>()
        val actions = actions(move = { if (it.dryRun) FuelResult.success(moveResult) else answer.await() })
        actions.onActionClicked(item, ItemAction.Rename)
        actions.previewMove(null, "b")
        val job = launch(start = CoroutineStart.UNDISPATCHED) { actions.applyMove() }

        state.update { it.copy(currentDialogState = null) }
        answer.complete(FuelResult.error(fuelError(500, "{}")))
        job.join()

        assertNull(state.value.currentDialogState)
        assertEquals("a", assertIs<BrowserMessage.MoveFailed>(messages.single()).name)
    }

    @Test
    fun `a delete that ends after its dialog was closed leaves another dialog open`() = runTest {
        val answer = CompletableDeferred<DeleteOutcome>()
        val actions = ItemActions(
            state = DialogSlot({ state.value.currentDialogState }) { change ->
                state.update { it.copy(currentDialogState = change(it.currentDialogState)) }
            },
            moveItem = MoveItemUseCase(wiki = { MoveItemUseCase.Wiki(DummyMkDocsRestClient(), NoStore) }),
            getBacklinks = { Result.success(emptyList()) },
            loadTree = { null },
            showMessage = { messages += it },
            reload = { reloads++ },
            deleteItem = { _, _, _ -> answer.await() },
        )
        actions.onActionClicked(item, ItemAction.Delete)
        val job = launch(start = CoroutineStart.UNDISPATCHED) { actions.applyDelete() }
        assertTrue(deleteDialog.working)

        val other = DialogState.ItemActions(item)
        state.update { it.copy(currentDialogState = other) }
        answer.complete(DeleteOutcome.Deleted)
        job.join()

        assertEquals(other, state.value.currentDialogState)
        assertEquals(1, reloads)
    }

    @Test
    fun `applying without a preview does nothing`() = runTest {
        val requests = mutableListOf<MoveRequestModel>()
        val actions = actions(move = { requests += it; FuelResult.success(moveResult) })
        actions.onActionClicked(item, ItemAction.Rename)

        actions.applyMove()

        assertTrue(requests.isEmpty())
    }

    @Test
    fun `a late answer does not open a dialog the user closed`() = runTest {
        val answer = CompletableDeferred<Result<List<BacklinkModel>>>()
        val actions = actions(backlinks = { answer.await() })
        val job = launch(start = CoroutineStart.UNDISPATCHED) { actions.onActionClicked(item, ItemAction.UsedBy) }
        assertIs<DialogState.Backlinks>(state.value.currentDialogState)

        state.update { it.copy(currentDialogState = null) }
        answer.complete(Result.success(emptyList()))
        job.join()

        assertNull(state.value.currentDialogState)
    }

    @Test
    fun `a late answer does not go into the dialog of another item`() = runTest {
        val answer = CompletableDeferred<Result<List<BacklinkModel>>>()
        val other = WikiItem.Section(section("other", "other"))
        val actions = actions(backlinks = { answer.await() })
        val job = launch(start = CoroutineStart.UNDISPATCHED) { actions.onActionClicked(item, ItemAction.Delete) }

        state.update { it.copy(currentDialogState = DialogState.DeleteConfirmation(other)) }
        answer.complete(Result.success(emptyList()))
        job.join()

        assertEquals(DialogState.DeleteConfirmation(other), state.value.currentDialogState)
    }

    @Test
    fun `deleting says that the references could not be counted`() = runTest {
        actions(backlinks = { Result.failure(IllegalStateException()) }).onActionClicked(item, ItemAction.Delete)

        val dialog = assertIs<DialogState.DeleteConfirmation>(state.value.currentDialogState)
        assertTrue(dialog.usedByUnavailable)
    }

    @Test
    fun `the wiki tree comes from the cache when the server fails, and is null without both`() = runTest {
        val root = section("root", "root")
        assertNotNull(LoadWikiTreeUseCase(fresh = { error("down") }, cached = { root })())
        assertNull(LoadWikiTreeUseCase(fresh = { error("down") }, cached = { error("empty") })())
    }

    private val testAccounts = listOf(
        FeedAuthorModel(accountId = "a1", username = "anna", displayName = "Anna", color = "#1971c2"),
        FeedAuthorModel(accountId = "a2", username = "ben", displayName = "Ben", color = "#2f9e44"),
    )

    /** the audiences of a server; a reader gets no accounts and a 403 for changes */
    private inner class AudienceServer(private val editor: Boolean, var audiences: List<FeedAudienceModel> = emptyList()) :
        IMkDocsRestClient by DummyMkDocsRestClient() {
        val requests = mutableListOf<String>()

        /** holds the next change until it is completed */
        var gate: CompletableDeferred<Unit>? = null
        private val accounts = testAccounts

        var documents: List<FeedDocumentAudienceModel> = emptyList()

        private fun answer() = FeedAudiencesModel(audiences, if (editor) accounts else emptyList(), documents)

        override suspend fun setDocumentFeedAudience(documentId: String, accountIds: List<String>?): FuelResult<FeedAudiencesModel, FuelError> {
            requests += "PUT page $documentId ${accountIds ?: "everyone"}"
            documents = documents.filter { it.documentId != documentId } +
                FeedDocumentAudienceModel(documentId, "Orga/Team/plan.md", everyone = accountIds == null, accountIds = accountIds.orEmpty())
            return FuelResult.success(answer())
        }

        override suspend fun removeDocumentFeedAudience(documentId: String): FuelResult<FeedAudiencesModel, FuelError> {
            requests += "DELETE page $documentId"
            documents = documents.filter { it.documentId != documentId }
            return FuelResult.success(answer())
        }

        override suspend fun getFeedAudiences(): FuelResult<FeedAudiencesModel, FuelError> = FuelResult.success(answer())

        override suspend fun setFeedAudience(sectionId: String, accountIds: List<String>?) = gated(
            "PUT $sectionId ${accountIds ?: "everyone"}"
        ) {
            change("PUT $sectionId ${accountIds ?: "everyone"}") {
                it + FeedAudienceModel(sectionId, pathOf(sectionId), everyone = accountIds == null, accountIds = accountIds.orEmpty())
            }
        }

        private suspend fun gated(request: String, send: () -> FuelResult<FeedAudiencesModel, FuelError>): FuelResult<FeedAudiencesModel, FuelError> {
            gate?.let {
                gate = null
                started += request
                it.await()
            }
            return send()
        }

        /** the changes that wait at the gate */
        val started = mutableListOf<String>()

        override suspend fun removeFeedAudience(sectionId: String) = gated("DELETE $sectionId") { change("DELETE $sectionId") { it } }

        /** the next change fails, as with a lost connection */
        var failNext = false

        private fun change(request: String, update: (List<FeedAudienceModel>) -> List<FeedAudienceModel>): FuelResult<FeedAudiencesModel, FuelError> {
            requests += request
            if (failNext) {
                failNext = false
                return FuelResult.error(fuelError(500, "{}"))
            }
            if (!editor) return FuelResult.error(fuelError(403, """{"code":"forbidden"}"""))
            val sectionId = request.split(" ")[1]
            audiences = update(audiences.filter { it.sectionId != sectionId })
            return FuelResult.success(answer())
        }
    }

    private val plan = DocumentData(0, "d-plan", "plan", 0, Date(0), content = null, isOfflineAvailable = false)
    private val sub = section("s-team", "Team").copy(documents = listOf(plan))
    private val orga = section("s-orga", "Orga", subsections = listOf(sub))
    private val audienceTree = WikiTree(section("root", "root", subsections = listOf(orga)))
    private fun pathOf(sectionId: String) = audienceTree.pathOf(requireNotNull(audienceTree.section(sectionId)))

    private val audienceDialog get() = assertIs<DialogState.FeedAudienceSetting>(state.value.currentDialogState)

    /** signed in as [username], who has the account [OwnAccount.id] */
    private fun signIn(username: String = "anna") = tokens.put(backend.id, AuthSession("token-$username", null, username))

    private fun audienceActions(server: AudienceServer, tree: WikiTree = audienceTree): ItemActions {
        if (tokens.get(backend.id) == null) signIn()
        authApi.onServerInfo = { ServerInfo(name = "Wiki", features = listOf(ServerFeature.FEED_AUDIENCE, ServerFeature.FEED_AUDIENCE_DOCUMENTS)) }
        return actions(tree = { tree }, audienceClient = server)
    }

    @Test
    fun `a subfolder shows the audience it inherits, and each choice is saved at once`() = runTest {
        val server = AudienceServer(editor = true, audiences = listOf(FeedAudienceModel("s-orga", "Orga", accountIds = listOf("a1", "a2"))))
        val actions = audienceActions(server)

        actions.onActionClicked(WikiItem.Section(sub), ItemAction.FeedAudience)
        assertEquals("Orga/Team", audienceDialog.path)
        assertEquals(AudienceChoice.Inherit, audienceDialog.choice)
        assertEquals("Orga", audienceDialog.folder?.inheritedFrom)
        assertTrue(audienceDialog.mayChange)

        actions.chooseAudience(AudienceChoice.Only(setOf("a2", "a1")))
        actions.chooseAudience(AudienceChoice.Only(setOf("a2")))

        assertEquals(listOf("PUT s-team [a1, a2]", "PUT s-team [a2]"), server.requests)
        // the sheet stays open and shows what the server has
        assertEquals(AudienceChoice.Only(setOf("a2")), audienceDialog.choice)
        assertEquals(FeedAudience.Only(listOf("a2")), audienceDialog.folder?.own)
    }

    @Test
    fun `a page inherits from its folder, and its own choices go to the page, not the folder`() = runTest {
        val server = AudienceServer(editor = true, audiences = listOf(FeedAudienceModel("s-orga", "Orga", accountIds = listOf("a1"))))
        val actions = audienceActions(server)

        actions.onActionClicked(WikiItem.Document(plan), ItemAction.FeedAudience)
        assertEquals("Orga/Team/plan.md", audienceDialog.path)
        assertEquals(AudienceChoice.Inherit, audienceDialog.choice)
        assertEquals("Orga", audienceDialog.folder?.inheritedFrom)

        actions.chooseAudience(AudienceChoice.Everyone)
        assertEquals(FeedAudience.Everyone, audienceDialog.folder?.own)
        actions.chooseAudience(AudienceChoice.Inherit)

        assertEquals(listOf("PUT page d-plan everyone", "DELETE page d-plan"), server.requests)
        assertEquals(listOf("s-orga"), server.audiences.map { it.sectionId })
        // the sheet stays open
        assertEquals(AudienceChoice.Inherit, audienceDialog.choice)
    }

    @Test
    fun `everyone opens up a subfolder, and inheriting again removes its own setting`() = runTest {
        val server = AudienceServer(editor = true, audiences = listOf(FeedAudienceModel("s-orga", "Orga", accountIds = listOf("a1"))))
        val actions = audienceActions(server)

        actions.onActionClicked(WikiItem.Section(sub), ItemAction.FeedAudience)
        actions.chooseAudience(AudienceChoice.Everyone)
        actions.chooseAudience(AudienceChoice.Inherit)

        assertEquals(listOf("PUT s-team everyone", "DELETE s-team"), server.requests)
        assertEquals(listOf("s-orga"), server.audiences.map { it.sectionId })
        assertEquals(AudienceChoice.Inherit, audienceDialog.choice)
    }

    @Test
    fun `choosing what the folder has sends nothing, and no person at all means nobody`() = runTest {
        val server = AudienceServer(editor = true)
        val actions = audienceActions(server)

        actions.onActionClicked(WikiItem.Section(orga), ItemAction.FeedAudience)
        actions.chooseAudience(AudienceChoice.Inherit)
        assertEquals(emptyList(), server.requests)

        actions.chooseAudience(AudienceChoice.Only(emptySet()))

        assertEquals(listOf("PUT s-orga []"), server.requests)
        assertEquals(FeedAudience.Only(emptyList()), audienceDialog.folder?.own)
        assertEquals(AudienceChoice.Only(emptySet()), audienceDialog.choice)
    }

    @Test
    fun `People starts with the inherited accounts, or with the own one below everyone`() = runTest {
        val server = AudienceServer(editor = true, audiences = listOf(FeedAudienceModel("s-orga", "Orga", accountIds = listOf("a2"))))
        val actions = audienceActions(server)

        actions.onActionClicked(WikiItem.Section(sub), ItemAction.FeedAudience)
        assertEquals(AudienceChoice.Only(setOf("a2")), audienceDialog.startOfPeople)

        actions.onActionClicked(WikiItem.Section(orga), ItemAction.FeedAudience)
        actions.chooseAudience(AudienceChoice.Inherit)
        actions.onActionClicked(WikiItem.Section(sub), ItemAction.FeedAudience)
        assertEquals("a1", audienceDialog.ownAccountId)
        assertEquals(AudienceChoice.Only(setOf("a1")), audienceDialog.startOfPeople)
    }

    @Test
    fun `choices made while one is sent go out as the last of them`() = runTest {
        val server = AudienceServer(editor = true)
        val actions = audienceActions(server)
        actions.onActionClicked(WikiItem.Section(orga), ItemAction.FeedAudience)
        val gate = CompletableDeferred<Unit>().also { server.gate = it }

        val first = launch(start = CoroutineStart.UNDISPATCHED) { actions.chooseAudience(AudienceChoice.Only(setOf("a1"))) }
        val second = launch(start = CoroutineStart.UNDISPATCHED) { actions.chooseAudience(AudienceChoice.Only(setOf("a1", "a2"))) }
        val third = launch(start = CoroutineStart.UNDISPATCHED) { actions.chooseAudience(AudienceChoice.Everyone) }
        assertEquals(listOf("PUT s-orga [a1]"), server.started)
        // the sheet shows the last choice at once
        assertEquals(AudienceChoice.Everyone, audienceDialog.choice)

        gate.complete(Unit)
        first.join(); second.join(); third.join()

        assertEquals(listOf("PUT s-orga [a1]", "PUT s-orga everyone"), server.requests)
        assertEquals(AudienceChoice.Everyone, audienceDialog.choice)
    }

    @Test
    fun `the late answer for a folder does not land in the sheet of a page with the same id`() = runTest {
        // ids of sections and pages come from different places and may be equal
        val twin = DocumentData(0, "s-orga", "twin", 0, Date(0), content = null, isOfflineAvailable = false)
        val tree = WikiTree(section("root", "root", subsections = listOf(orga)).copy(documents = listOf(twin)))
        val server = AudienceServer(editor = true)
        val actions = audienceActions(server, tree)
        actions.onActionClicked(WikiItem.Section(orga), ItemAction.FeedAudience)
        val gate = CompletableDeferred<Unit>().also { server.gate = it }
        val folderChoice = launch(start = CoroutineStart.UNDISPATCHED) { actions.chooseAudience(AudienceChoice.Everyone) }

        actions.onActionClicked(WikiItem.Document(twin), ItemAction.FeedAudience)
        assertEquals("twin.md", audienceDialog.path)
        assertEquals(AudienceChoice.Inherit, audienceDialog.choice)

        gate.complete(Unit)
        folderChoice.join()

        assertEquals(listOf("PUT s-orga everyone"), server.requests)
        assertIs<WikiItem.Document>(audienceDialog.item)
        assertEquals(AudienceChoice.Inherit, audienceDialog.choice)
        assertEquals(null, audienceDialog.folder?.own)
    }

    @Test
    fun `a reader sees the audience but can not change it`() = runTest {
        val server = AudienceServer(editor = false, audiences = listOf(FeedAudienceModel("s-orga", "Orga", accountIds = listOf("a1"))))
        val actions = audienceActions(server)

        actions.onActionClicked(WikiItem.Section(orga), ItemAction.FeedAudience)
        assertFalse(audienceDialog.mayChange)
        actions.chooseAudience(AudienceChoice.Everyone)

        assertIs<AudienceChoice.Only>(audienceDialog.choice)
        assertEquals(emptyList(), server.requests)
    }

    @Test
    fun `a refusal of the server shows what the folder has and says so`() = runTest {
        val server = AudienceServer(editor = true)
        val actions = audienceActions(server)
        actions.onActionClicked(WikiItem.Section(orga), ItemAction.FeedAudience)
        // the role was taken away while the sheet was open
        val refusing = AudienceServer(editor = false)
        audienceActions(refusing).chooseAudience(AudienceChoice.Only(setOf("a1")))

        assertTrue(audienceDialog.forbidden)
        assertEquals(AudienceChoice.Inherit, audienceDialog.choice)
    }

    @Test
    fun `a failed change shows what the folder has again`() = runTest {
        val server = object : IMkDocsRestClient by AudienceServer(editor = true) {
            override suspend fun setFeedAudience(sectionId: String, accountIds: List<String>?): FuelResult<FeedAudiencesModel, FuelError> =
                FuelResult.error(fuelError(500, "{}"))
        }
        authApi.onServerInfo = { ServerInfo(name = "Wiki", features = listOf(ServerFeature.FEED_AUDIENCE, ServerFeature.FEED_AUDIENCE_DOCUMENTS)) }
        val actions = actions(tree = { audienceTree }, audienceClient = server)
        actions.onActionClicked(WikiItem.Section(orga), ItemAction.FeedAudience)

        assertFailsWith<FuelError> { actions.chooseAudience(AudienceChoice.Everyone) }

        assertEquals(AudienceChoice.Inherit, audienceDialog.choice)
    }

    @Test
    fun `a choice made while one is sent goes out also when the sheet is closed`() = runTest {
        val server = AudienceServer(editor = true)
        val actions = audienceActions(server)
        actions.onActionClicked(WikiItem.Section(orga), ItemAction.FeedAudience)
        val gate = CompletableDeferred<Unit>().also { server.gate = it }

        val first = launch(start = CoroutineStart.UNDISPATCHED) { actions.chooseAudience(AudienceChoice.Only(setOf("a2"))) }
        val second = launch(start = CoroutineStart.UNDISPATCHED) { actions.chooseAudience(AudienceChoice.Only(setOf("a1", "a2"))) }
        actions.dismiss()
        gate.complete(Unit)
        first.join(); second.join()

        assertEquals(listOf("PUT s-orga [a2]", "PUT s-orga [a1, a2]"), server.requests)
        assertNull(state.value.currentDialogState)
    }

    @Test
    fun `a sheet opened again while a choice waits shows that choice`() = runTest {
        val server = AudienceServer(editor = true)
        val actions = audienceActions(server)
        actions.onActionClicked(WikiItem.Section(orga), ItemAction.FeedAudience)
        val gate = CompletableDeferred<Unit>().also { server.gate = it }
        val first = launch(start = CoroutineStart.UNDISPATCHED) { actions.chooseAudience(AudienceChoice.Only(setOf("a2"))) }
        val second = launch(start = CoroutineStart.UNDISPATCHED) { actions.chooseAudience(AudienceChoice.Everyone) }
        actions.dismiss()

        actions.onActionClicked(WikiItem.Section(orga), ItemAction.FeedAudience)
        assertEquals(AudienceChoice.Everyone, audienceDialog.choice)

        gate.complete(Unit)
        first.join(); second.join()
        assertEquals(listOf("PUT s-orga [a2]", "PUT s-orga everyone"), server.requests)
        assertEquals(AudienceChoice.Everyone, audienceDialog.choice)
    }

    @Test
    fun `without anyone to start with, People sends nothing until a person is checked`() = runTest {
        ownAccount.known = false
        val server = AudienceServer(editor = true)
        val actions = audienceActions(server)
        actions.onActionClicked(WikiItem.Section(orga), ItemAction.FeedAudience)
        assertNull(audienceDialog.startOfPeople)

        actions.choosePeople()

        assertEquals(emptyList(), server.requests)
        assertTrue(audienceDialog.choosingPeople)
        assertEquals(AudienceChoice.Only(emptySet()), audienceDialog.choice)

        actions.chooseAudience(AudienceChoice.Only(setOf("a2")))
        assertEquals(listOf("PUT s-orga [a2]"), server.requests)
        assertFalse(audienceDialog.choosingPeople)
    }

    @Test
    fun `People with someone to start with sends at once`() = runTest {
        val server = AudienceServer(editor = true)
        val actions = audienceActions(server)
        actions.onActionClicked(WikiItem.Section(orga), ItemAction.FeedAudience)

        actions.choosePeople()

        assertEquals(listOf("PUT s-orga [a1]"), server.requests)
    }

    @Test
    fun `the own account is asked for once per server, not with each sheet`() = runTest {
        val server = AudienceServer(editor = true)
        authApi.onServerInfo = { ServerInfo(name = "Wiki", features = listOf(ServerFeature.FEED_AUDIENCE, ServerFeature.FEED_AUDIENCE_DOCUMENTS)) }
        val audiences = FeedAudienceActions(server, ServerFeatures(backends, authRepository), FamilyPinPermission(authRepository, backends), ownAccount, backends, authRepository)

        signIn()
        repeat(3) { assertEquals("a1", audiences.ownAccountId()) }

        assertEquals(1, ownAccount.asked)
    }

    @Test
    fun `signing in as someone else on the same server asks for the own account again`() = runTest {
        val audiences = FeedAudienceActions(AudienceServer(editor = true), ServerFeatures(backends, authRepository), FamilyPinPermission(authRepository, backends), ownAccount, backends, authRepository)
        signIn("anna")
        assertEquals("a1", audiences.ownAccountId())

        ownAccount.id = "a2"
        signIn("ben")

        assertEquals("a2", audiences.ownAccountId())
    }

    @Test
    fun `below nobody, People sends nothing until a person is checked`() = runTest {
        val server = AudienceServer(editor = true, audiences = listOf(FeedAudienceModel("s-orga", "Orga", accountIds = emptyList())))
        val actions = audienceActions(server)
        actions.onActionClicked(WikiItem.Section(sub), ItemAction.FeedAudience)
        assertEquals(FeedAudience.Only(emptyList()), audienceDialog.folder?.inherited)

        actions.choosePeople()

        assertEquals(emptyList(), server.requests)
        assertTrue(audienceDialog.choosingPeople)
    }

    @Test
    fun `an update while a choice is sent does not show the old setting in between`() = runTest {
        val server = AudienceServer(editor = true)
        val actions = audienceActions(server)
        actions.onActionClicked(WikiItem.Section(orga), ItemAction.FeedAudience)
        val before = assertNotNull(audienceDialog.audiences)
        val gate = CompletableDeferred<Unit>().also { server.gate = it }
        val sending = launch(start = CoroutineStart.UNDISPATCHED) { actions.chooseAudience(AudienceChoice.Everyone) }

        actions.audiencesChanged(before)
        assertEquals(AudienceChoice.Everyone, audienceDialog.choice)

        gate.complete(Unit)
        sending.join()
        assertEquals(AudienceChoice.Everyone, audienceDialog.choice)
    }

    @Test
    fun `a failure does not take back a choice that waits, which is sent then`() = runTest {
        val server = AudienceServer(editor = true)
        val actions = audienceActions(server)
        actions.onActionClicked(WikiItem.Section(orga), ItemAction.FeedAudience)
        val gate = CompletableDeferred<Unit>().also { server.gate = it }
        server.failNext = true

        var failure: Throwable? = null
        val first = launch(start = CoroutineStart.UNDISPATCHED) {
            failure = runCatching { actions.chooseAudience(AudienceChoice.Only(setOf("a2"))) }.exceptionOrNull()
        }
        val second = launch(start = CoroutineStart.UNDISPATCHED) { actions.chooseAudience(AudienceChoice.Everyone) }
        gate.complete(Unit)
        first.join()
        assertIs<FuelError>(failure)
        // the waiting choice still shows
        assertEquals(AudienceChoice.Everyone, audienceDialog.choice)
        second.join()

        assertEquals(listOf("PUT s-orga [a2]", "PUT s-orga everyone"), server.requests)
        assertEquals(AudienceChoice.Everyone, audienceDialog.choice)
    }

    @Test
    fun `after a failure the sheet shows what the server has now`() = runTest {
        // the change reached the server, but the answer got lost
        val server = object : IMkDocsRestClient by AudienceServer(editor = true) {
            var audiences = emptyList<FeedAudienceModel>()
            override suspend fun getFeedAudiences(): FuelResult<FeedAudiencesModel, FuelError> = FuelResult.success(FeedAudiencesModel(audiences, testAccounts))
            override suspend fun setFeedAudience(sectionId: String, accountIds: List<String>?): FuelResult<FeedAudiencesModel, FuelError> {
                audiences = listOf(FeedAudienceModel(sectionId, "Orga", everyone = true))
                return FuelResult.error(fuelError(504, "{}"))
            }
        }
        authApi.onServerInfo = { ServerInfo(name = "Wiki", features = listOf(ServerFeature.FEED_AUDIENCE, ServerFeature.FEED_AUDIENCE_DOCUMENTS)) }
        val actions = actions(tree = { audienceTree }, audienceClient = server)
        actions.onActionClicked(WikiItem.Section(orga), ItemAction.FeedAudience)

        assertFailsWith<FuelError> { actions.chooseAudience(AudienceChoice.Everyone) }

        assertEquals(AudienceChoice.Everyone, audienceDialog.choice)
    }

    @Test
    fun `the open sheet follows changes made elsewhere, and a choice is checked against them`() = runTest {
        val server = AudienceServer(editor = true, audiences = listOf(FeedAudienceModel("s-orga", "Orga", accountIds = listOf("a1"))))
        authApi.onServerInfo = { ServerInfo(name = "Wiki", features = listOf(ServerFeature.FEED_AUDIENCE, ServerFeature.FEED_AUDIENCE_DOCUMENTS)) }
        val audiences = FeedAudienceActions(server, ServerFeatures(backends, authRepository), FamilyPinPermission(authRepository, backends), ownAccount, backends, authRepository)
        val shared = ItemActions(
            state = DialogSlot({ state.value.currentDialogState }) { change ->
                state.update { it.copy(currentDialogState = change(it.currentDialogState)) }
            },
            moveItem = MoveItemUseCase(wiki = { MoveItemUseCase.Wiki(server, NoStore) }),
            getBacklinks = { Result.success(emptyList()) },
            loadTree = { audienceTree },
            showMessage = { messages += it },
            reload = { reloads++ },
            deleteItem = { _, _, _ -> DeleteOutcome.Deleted },
            audiences = audiences,
        )
        shared.onActionClicked(WikiItem.Section(orga), ItemAction.FeedAudience)

        // someone else opens Orga up for everyone
        server.audiences = listOf(FeedAudienceModel("s-orga", "Orga", everyone = true))
        audiences.current()?.let(shared::audiencesChanged)
        assertEquals(AudienceChoice.Everyone, audienceDialog.choice)

        // so going back to Anna has to be sent
        shared.chooseAudience(AudienceChoice.Only(setOf("a1")))
        assertEquals(listOf("PUT s-orga [a1]"), server.requests)
    }

    @Test
    fun `the audience of a folder can not be loaded on a server without it`() = runTest {
        val actions = actions(tree = { audienceTree }, audienceClient = AudienceServer(editor = true))
        actions.onActionClicked(WikiItem.Section(orga), ItemAction.FeedAudience)
        assertTrue(audienceDialog.unavailable)
    }

    private val ownAccount = OwnAccount()

    /** the signed-in account is Anna, unless it can not be loaded */
    private class OwnAccount : WikiChangesServer {
        var known = true
        var asked = 0
        var id = "a1"
        override suspend fun signedInAccount(): SignedInAccount {
            asked++
            if (!known) throw IllegalStateException("offline")
            return object : SignedInAccount {
                override val backendId = 7L
                override val accountId = id
                override suspend fun pins(): PinsModel? = null
                override suspend fun feed(before: String?, limit: Int): FeedPageModel? = null
            }
        }
    }
}

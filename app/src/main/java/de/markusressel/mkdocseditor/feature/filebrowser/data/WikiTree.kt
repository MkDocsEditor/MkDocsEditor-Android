package de.markusressel.mkdocseditor.feature.filebrowser.data

import de.markusressel.mkdocseditor.feature.uploads.domain.PendingFile

/**
 * An item of the wiki tree that a link can point to
 */
sealed interface WikiItem {
    val id: String

    /** the file name, which links are made of */
    val name: String

    /** what a list shows: the title of a page, the name of anything else */
    val shownTitle: String get() = name

    /** the file name of a page, when it says something its title does not */
    val secondaryName: String? get() = null

    data class Section(val section: SectionData) : WikiItem {
        override val id get() = section.id
        override val name get() = section.name
    }

    data class Document(val document: DocumentData) : WikiItem {
        override val id get() = document.id
        override val name get() = document.name
        override val shownTitle get() = document.shownTitle
        override val secondaryName get() = document.secondaryName?.let { "$it.md" }
    }

    data class Resource(val resource: ResourceData) : WikiItem {
        override val id get() = resource.id
        override val name get() = resource.name
    }
}

/**
 * Navigates the wiki tree by paths, the way MkDocs resolves links between files. Resolution
 * and link paths follow `docs/references.md` of the backend (see [LinkPaths]).
 *
 * @param root the root section of the wiki
 */
class WikiTree(val root: SectionData) {

    private val parents = HashMap<String, SectionData>()
    private val sectionsById = HashMap<String, SectionData>()
    private val documentParents = HashMap<String, SectionData>()
    private val resourceParents = HashMap<String, SectionData>()

    init {
        fun index(section: SectionData) {
            sectionsById[section.id] = section
            section.documents.forEach { documentParents[it.id] = section }
            section.resources.forEach { resourceParents[it.id] = section }
            section.subsections.forEach {
                parents[it.id] = section
                index(it)
            }
        }
        index(root)
    }

    fun section(id: String): SectionData? = sectionsById[id]

    fun documentById(id: String): DocumentData? = documentParents[id]?.documents?.firstOrNull { it.id == id }

    fun resourceById(id: String): ResourceData? = resourceParents[id]?.resources?.firstOrNull { it.id == id }

    fun parentOfSection(id: String): SectionData? = parents[id]

    fun parentOfDocument(id: String): SectionData? = documentParents[id]

    fun parentOfResource(id: String): SectionData? = resourceParents[id]

    fun parentOf(item: WikiItem): SectionData? = when (item) {
        is WikiItem.Section -> parentOfSection(item.id)
        is WikiItem.Document -> parentOfDocument(item.id)
        is WikiItem.Resource -> parentOfResource(item.id)
    }

    /** the sections from the root down to [section], both included */
    fun ancestorsAndSelf(section: SectionData): List<SectionData> {
        val result = mutableListOf(section)
        var current = parents[section.id]
        while (current != null) {
            result.add(0, current)
            current = parents[current.id]
        }
        return result
    }

    /** the path of a section below the root, like `a/b`, empty for the root */
    fun pathOf(section: SectionData): String =
        ancestorsAndSelf(section).drop(1).joinToString("/") { it.name }

    /** the path of an item below the root: `a/b`, `a/page.md`, `a/image.png` */
    fun pathOf(item: WikiItem): String {
        val parent = parentOf(item)
        val prefix = parent?.let { pathOf(it) }?.takeIf { it.isNotEmpty() }?.let { "$it/" } ?: ""
        return when (item) {
            is WikiItem.Section -> pathOf(item.section)
            is WikiItem.Document -> prefix + item.name + ".md"
            is WikiItem.Resource -> prefix + item.name
        }
    }

    private val itemsByPath: Map<String, WikiItem> by lazy {
        allItems().associateBy { pathOf(it) } + ("" to WikiItem.Section(root))
    }

    /** the index document of a section: `index.md`, else `README.md` */
    fun indexOf(section: SectionData): DocumentData? =
        section.documents.firstOrNull { it.name == "index" } ?: section.documents.firstOrNull { it.name == "README" }

    /** the item with this path below the docs folder (`""` is the root section) */
    fun itemAt(path: String): WikiItem? = itemsByPath[path]

    /**
     * Resolves a link or image destination written in a document of the folder [from], as
     * specified in `docs/references.md` of the backend: a section resolves to its index
     * document, or to itself without one.
     *
     * @return the target, or null for external links, anchors and broken destinations
     */
    fun resolve(from: SectionData, href: String): WikiItem? {
        val path = LinkPaths.resolvePath(documentPathIn(from), href) ?: return null
        return when (val item = itemsByPath[path]) {
            is WikiItem.Section -> indexOf(item.section)?.let { WikiItem.Document(it) } ?: item
            else -> item
        }
    }

    /**
     * The link destination from the document at [fromPath] to [target], computed with the
     * link path algorithm of the backend ([LinkPaths.linkPath])
     *
     * @param anchor optional heading id, without `#`
     */
    fun linkPath(fromPath: String, target: WikiItem, anchor: String = ""): String {
        val linkTarget = when (target) {
            is WikiItem.Section -> LinkPaths.Target(
                LinkPaths.TargetType.SECTION,
                pathOf(target),
                indexOf(target.section)?.let { pathOf(WikiItem.Document(it)) } ?: "",
            )
            is WikiItem.Document -> LinkPaths.Target(LinkPaths.TargetType.DOCUMENT, pathOf(target))
            is WikiItem.Resource -> LinkPaths.Target(LinkPaths.TargetType.RESOURCE, pathOf(target))
        }
        return LinkPaths.linkPath(fromPath, linkTarget, anchor)
    }

    /** the link destination from a document in the folder [from] to [target] */
    fun relativeLink(from: SectionData, target: WikiItem): String = linkPath(documentPathIn(from), target)

    /** a document path in [section] that no item has, for links that only need the folder */
    private fun documentPathIn(section: SectionData) = pathOf(section) + "/"

    /** a search hit and the names of the folders above it */
    data class SearchHit(val item: WikiItem, val folders: List<String>)

    /**
     * Finds items whose name contains every word of [query] (case and accent insensitive):
     * documents first, then folders, then files, each by name (as the web client does).
     * A page is also found by its title, and each word can be in either.
     */
    fun search(query: String, limit: Int = 50): List<SearchHit> {
        val words = normalize(query).split(Regex("\\s+")).filter { it.isNotEmpty() }
        if (words.isEmpty()) return emptyList()
        val rank = { item: WikiItem ->
            when (item) {
                is WikiItem.Document -> 0
                is WikiItem.Section -> 1
                is WikiItem.Resource -> 2
            }
        }
        return allItems()
            .filter { item ->
                val names = listOf(item.name, item.shownTitle).map(::normalize)
                words.all { word -> names.any { it.contains(word) } }
            }
            .sortedWith(compareBy<WikiItem>(rank).thenBy(String.CASE_INSENSITIVE_ORDER) { it.shownTitle })
            .take(limit)
            .map { item ->
                val parent = parentOf(item)
                SearchHit(item, parent?.let { ancestorsAndSelf(it).drop(1).map { s -> s.name } } ?: emptyList())
            }
    }

    private fun normalize(text: String): String =
        java.text.Normalizer.normalize(text.lowercase(), java.text.Normalizer.Form.NFD).replace(Regex("[\\u0300-\\u036f]"), "")

    /** all items of the tree, depth first */
    fun allItems(): List<WikiItem> {
        val result = mutableListOf<WikiItem>()
        fun collect(section: SectionData) {
            if (section.id != root.id) result += WikiItem.Section(section)
            section.documents.forEach { result += WikiItem.Document(it) }
            section.resources.forEach { result += WikiItem.Resource(it) }
            section.subsections.forEach { collect(it) }
        }
        collect(root)
        return result
    }

    companion object {
        fun isExternal(href: String): Boolean = LinkPaths.isExternal(href)

        /** percent-encodes a path segment like the link path algorithm does */
        fun encodeSegment(segment: String): String = LinkPaths.encode(segment)
    }
}

/** the id of a file the server does not have yet, see [WikiTree.withPending] */
internal const val PENDING_ID_PREFIX = "pending:"

/** the id of an own file at the path it was staged for, when the server put it elsewhere */
private const val REQUESTED_ID_SUFFIX = ":requested"

/**
 * The tree with the files that are on their way to the server added to their folders, so links to them resolve and
 * the pickers offer them (section 19 of docs/offline-resources.md in the backend). A path the tree has already wins;
 * a file whose folder is not in the tree yet is left out. An own file the server put elsewhere shows at both paths:
 * the page links to the requested one until the server's rewrite of the link has synced.
 */
internal fun WikiTree.withPending(pending: List<PendingFile>): WikiTree {
    if (pending.isEmpty()) return this
    // a new version of a file the tree has is no other file, also when that file moved
    val entries = pending.filter { file -> file.replaces?.let(::resourceById) == null }.flatMap { file ->
        listOfNotNull(
            Triple(file.path, PENDING_ID_PREFIX + file.reservationId, file),
            file.requestedPath?.takeIf { it != file.path }
                ?.let { Triple(it, PENDING_ID_PREFIX + file.reservationId + REQUESTED_ID_SUFFIX, file) },
        )
    }
    val byFolder = entries.filter { (path) -> itemAt(path) == null }.groupBy { (path) -> path.substringBeforeLast('/', "") }
    if (byFolder.isEmpty()) return this
    fun withFiles(section: SectionData): SectionData {
        val files = byFolder[pathOf(section)].orEmpty()
            .distinctBy { (path) -> path.substringAfterLast('/').lowercase() }
            .filter { (path) -> section.resources.none { it.name.equals(path.substringAfterLast('/'), ignoreCase = true) } }
            .map { (path, id, file) ->
                ResourceData(
                    entityId = 0,
                    id = id,
                    name = path.substringAfterLast('/'),
                    filesize = file.size,
                    modtime = java.util.Date(0),
                    isOfflineAvailable = file.own,
                    pending = file,
                )
            }
        return section.copy(
            subsections = section.subsections.map(::withFiles),
            resources = if (files.isEmpty()) section.resources else (section.resources + files).sortedBy { it.name.lowercase() },
        )
    }
    return WikiTree(withFiles(root))
}

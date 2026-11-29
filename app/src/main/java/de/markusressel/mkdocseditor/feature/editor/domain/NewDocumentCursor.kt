package de.markusressel.mkdocseditor.feature.editor.domain

/** the front matter the backend gives a new document: its title, then an empty line for the body */
private val GENERATED_FRONT_MATTER = Regex("---\ntitle: [^\n]*\n---\n\n")

/**
 * Where the cursor goes in a document the user has just created: on the empty line after the front matter, so typing
 * starts in the body. Null when the text is not only that front matter, for example because someone already wrote in
 * it, or for a backend that creates documents without one.
 */
internal fun newDocumentCursor(text: String): Int? = if (GENERATED_FRONT_MATTER.matches(text)) text.length else null

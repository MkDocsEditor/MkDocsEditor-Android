package de.markusressel.mkdocseditor.feature.uploads.domain

/**
 * The text a new page starts with, as docs/page-meta.md "New pages" of the backend specifies it. The backend and the web
 * client have the same rules, and `page-template.json` tests all three.
 */
internal object PageTemplate {
    private val PLAIN = Regex("^\\p{L}[\\p{L}\\p{N} _.,()'!?&+/-]*$")

    /** YAML would read these as something else than text */
    private val YAML_WORDS = setOf("y", "yes", "n", "no", "true", "false", "on", "off", "null")

    /** @param path of the page, relative to the docs folder */
    fun textOf(path: String): String = "---\ntitle: ${yamlString(titleOf(path))}\n---\n\n"

    /** the name of the file; an index page has the name of its folder */
    fun titleOf(path: String): String {
        val name = path.substringAfterLast('/').removeSuffix(".md")
        if (name.lowercase() != "index" && name.lowercase() != "readme") return name
        val folder = path.substringBeforeLast('/', "").substringAfterLast('/')
        if (folder.isEmpty()) return "Home"
        val words = folder.replace('-', ' ').replace('_', ' ')
        // one character stays one: ß has no single capital letter
        val first = words.codePointAt(0)
        return String(Character.toChars(Character.toUpperCase(first))) + words.substring(Character.charCount(first))
    }

    private fun yamlString(title: String): String {
        val plain = PLAIN.matches(title) && !title.endsWith(' ') && title.lowercase() !in YAML_WORDS
        return if (plain) title else "'" + title.replace("'", "''") + "'"
    }

    /** the title in the front matter of [text], null without one. Only for the forms [textOf] writes and simple others. */
    fun titleIn(text: String): String? {
        if (!text.startsWith("---\n")) return null
        val value = text.lineSequence().drop(1).takeWhile { it.trimEnd() != "---" }
            .firstOrNull { it.startsWith("title:") }?.removePrefix("title:")?.trim() ?: return null
        val unquoted = when {
            value.length >= 2 && value.startsWith('\'') && value.endsWith('\'') -> value.substring(1, value.length - 1).replace("''", "'")
            value.length >= 2 && value.startsWith('"') && value.endsWith('"') -> value.substring(1, value.length - 1)
            else -> value
        }
        return unquoted.trim().takeIf { it.isNotEmpty() }
    }
}

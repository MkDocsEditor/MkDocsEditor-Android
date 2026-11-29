package de.markusressel.mkdocseditor.feature.editor.ui.compose

/**
 * A tap on the title: the editor and the page go to the top of the document. Each tap is a new request, so this is
 * no data class, and a pane takes it once.
 *
 * @param animate whether the view moves there instead of jumping, off when the system turns animations off
 */
internal class ScrollToTop(val animate: Boolean)

/**
 * Which panes scroll themselves. The editor scrolls whenever it is shown. The page scrolls itself while reading, and
 * in a split only when it does not follow the editor anyway.
 *
 * @return the editor scrolls, the page scrolls
 */
internal fun scrollToTopPanes(editorShown: Boolean, previewShown: Boolean, previewFollowsEditor: Boolean): Pair<Boolean, Boolean> =
    editorShown to (previewShown && !(editorShown && previewFollowsEditor))

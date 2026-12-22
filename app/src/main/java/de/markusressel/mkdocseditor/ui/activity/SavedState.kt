package de.markusressel.mkdocseditor.ui.activity

import android.os.Bundle
import android.util.SparseArray
import com.github.ajalt.timberkt.Timber

/**
 * Android keeps the state of the app through an update. The screens in it are serialized objects, and one of a class that
 * the update changed can't be read any more: Compose would end the app when it restores them. Everything is read here
 * once, before anything restores from it.
 *
 * @param classLoader the one of the app
 * @return null when a part can't be read: the app starts as if there was no state. This bundle is empty then, because
 * Android hands it out again later.
 */
internal fun Bundle.takeIfReadable(classLoader: ClassLoader): Bundle? = try {
    readAll(this, classLoader)
    this
} catch (e: RuntimeException) {
    Timber.e(e) { "The saved state is not readable, starting without it" }
    clear()
    null
}

private fun readAll(value: Any?, classLoader: ClassLoader) {
    when (value) {
        is Bundle -> {
            value.classLoader = classLoader
            @Suppress("DEPRECATION") // whatever the type is
            value.keySet().forEach { readAll(value.get(it), classLoader) }
        }

        is SparseArray<*> -> (0 until value.size()).forEach { readAll(value.valueAt(it), classLoader) }
        // Compose keeps the state of the screens in maps, with bundles in them
        is Map<*, *> -> value.values.forEach { readAll(it, classLoader) }
        is Iterable<*> -> value.forEach { readAll(it, classLoader) }
        is Array<*> -> value.forEach { readAll(it, classLoader) }
    }
}

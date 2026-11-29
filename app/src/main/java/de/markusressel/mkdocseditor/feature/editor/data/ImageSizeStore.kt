package de.markusressel.mkdocseditor.feature.editor.data

import android.content.Context
import dagger.hilt.android.qualifiers.ApplicationContext
import de.markusressel.mkdocseditor.auth.token.KeyValueStore
import de.markusressel.mkdocseditor.auth.token.SharedPreferencesKeyValueStore
import de.markusressel.mkdocseditor.feature.editor.domain.ImageSizePreset
import javax.inject.Inject
import javax.inject.Singleton

private const val KEY = "max_width"
private const val ORIGINAL = "original"

/**
 * The image size the user chose last when inserting an image, on this device
 */
@Singleton
internal class ImageSizeStore(private val store: KeyValueStore) {

    @Inject
    constructor(@ApplicationContext context: Context) : this(
        SharedPreferencesKeyValueStore(context.getSharedPreferences("image_size", Context.MODE_PRIVATE))
    )

    /** @return the width limit, null for the original size */
    fun load(): Int? = when (val value = store.get(KEY)) {
        null -> ImageSizePreset.DEFAULT.maxWidth
        ORIGINAL -> null
        else -> value.toIntOrNull()?.takeIf { it > 0 } ?: ImageSizePreset.DEFAULT.maxWidth
    }

    fun save(maxWidth: Int?) = store.put(KEY, maxWidth?.toString() ?: ORIGINAL)
}

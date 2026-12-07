package eu.kanade.tachiyomi.ui.reader.loader

import eu.kanade.tachiyomi.util.lang.compareToCaseInsensitiveNaturalOrder
import tachiyomi.core.common.util.system.ImageUtil
import tachiyomi.core.common.util.system.MediaUtil
import java.io.InputStream

internal object ChapterMediaSelector {

    data class Item<T>(
        val item: T,
        val name: String,
        val isVideo: Boolean,
    )

    /**
     * Filters and sorts chapter entries using natural order while retaining motion-picture video items
     * alongside still/animated image pages.
     */
    fun <T> selectOrdered(
        entries: Sequence<T>,
        isFile: (T) -> Boolean,
        nameOf: (T) -> String,
        openStream: (T) -> InputStream,
    ): List<Item<T>> {
        return entries
            .filter { isFile(it) }
            .mapNotNull { entry ->
                val name = nameOf(entry)
                when {
                    MediaUtil.isVideoExtension(name) -> Item(entry, name, isVideo = true)
                    ImageUtil.isImageExtension(name) -> Item(entry, name, isVideo = false)
                    MediaUtil.isNonMediaName(name) -> null
                    else -> when (MediaUtil.findMediaType { openStream(entry) }) {
                        is MediaUtil.MediaType.Video -> Item(entry, name, isVideo = true)
                        is MediaUtil.MediaType.Image -> Item(entry, name, isVideo = false)
                        null -> null
                    }
                }
            }
            .sortedWith { f1, f2 -> f1.name.compareToCaseInsensitiveNaturalOrder(f2.name) }
            .toList()
    }
}

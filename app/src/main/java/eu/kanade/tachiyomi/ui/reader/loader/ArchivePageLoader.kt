package eu.kanade.tachiyomi.ui.reader.loader

import android.content.Context
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.ui.reader.model.ReaderPage
import mihon.core.archive.ArchiveReader
import java.util.UUID

/**
 * Loader used to load a chapter from an archive file.
 */
internal class ArchivePageLoader(
    private val reader: ArchiveReader,
    private val cacheContext: Context? = null,
) : PageLoader() {
    override var isLocal: Boolean = true

    private val motionScopeKey = "archive_${UUID.randomUUID()}"

    override suspend fun getPages(): List<ReaderPage> = reader.useEntries { entries ->
        ChapterMediaSelector.selectOrdered(
            entries = entries,
            isFile = { it.isFile },
            nameOf = { it.name },
            openStream = { reader.getInputStream(it.name)!! },
        ).mapIndexed { i, media ->
            ReaderPage(i).apply {
                stream = { reader.getInputStream(media.name)!! }
                mediaName = media.name
                motionScopeKey = this@ArchivePageLoader.motionScopeKey
                isVideo = media.isVideo
                status = Page.State.Ready
            }
        }
    }

    override suspend fun loadPage(page: ReaderPage) {
        check(!isRecycled)
    }

    override fun recycle() {
        super.recycle()
        cacheContext?.let { ReaderMotionCache.clearScope(it, motionScopeKey) }
        reader.close()
    }
}

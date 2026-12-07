package eu.kanade.tachiyomi.ui.reader.loader

import com.hippo.unifile.UniFile
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.ui.reader.model.ReaderPage

/**
 * Loader used to load a chapter from a directory given on [file].
 */
internal class DirectoryPageLoader(val file: UniFile) : PageLoader() {

    override var isLocal: Boolean = true

    override suspend fun getPages(): List<ReaderPage> {
        val files = file.listFiles()?.asSequence() ?: return emptyList()
        return ChapterMediaSelector.selectOrdered(
            entries = files,
            isFile = { !it.isDirectory },
            nameOf = { it.name.orEmpty() },
            openStream = { it.openInputStream() },
        ).mapIndexed { i, media ->
            val targetFile = media.item
            ReaderPage(i).apply {
                stream = { targetFile.openInputStream() }
                mediaName = media.name
                mediaUri = targetFile.uri
                isVideo = media.isVideo
                status = Page.State.Ready
            }
        }
    }
}

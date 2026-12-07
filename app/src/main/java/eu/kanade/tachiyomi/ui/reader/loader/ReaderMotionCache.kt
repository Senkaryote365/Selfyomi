package eu.kanade.tachiyomi.ui.reader.loader

import android.content.Context
import android.net.Uri
import eu.kanade.tachiyomi.ui.reader.model.ReaderPage
import eu.kanade.tachiyomi.util.storage.DiskUtil
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import tachiyomi.core.common.util.system.MediaUtil
import java.io.File
import java.io.IOException
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

sealed interface VideoMediaSource {
    data class ContentUri(val uri: Uri, val fallbackFileProvider: suspend () -> File) : VideoMediaSource
    data class LocalFile(val file: File) : VideoMediaSource
}

/**
 * Caches extracted archive video entries in app cache so Android [android.media.MediaPlayer] gets
 * seekable file descriptors without keeping multi-megabyte video buffers in RAM.
 */
object ReaderMotionCache {

    private const val CACHE_DIR_NAME = "reader_motion_cache"
    private const val MAX_CACHE_BYTES = 512L * 1024L * 1024L

    private val mutexes = ConcurrentHashMap<String, Mutex>()

    suspend fun resolveVideoSource(context: Context, page: ReaderPage): VideoMediaSource {
        page.mediaFile?.takeIf { it.exists() && it.length() > 0L }?.let { file ->
            return VideoMediaSource.LocalFile(file)
        }

        val uri = page.mediaUri
        if (uri != null && uri != Uri.EMPTY) {
            return VideoMediaSource.ContentUri(uri) {
                extractPageToFile(context, page)
            }
        }

        return VideoMediaSource.LocalFile(extractPageToFile(context, page))
    }

    suspend fun extractPageToFile(context: Context, page: ReaderPage): File = withContext(Dispatchers.IO) {
        val streamFn = page.stream ?: throw IOException("No media stream available for page ${page.number}")
        val scope = sanitizeSegment(page.motionScopeKey ?: "chapter_${page.chapter.chapter.id}")
        val extension = resolveExtension(page)
        val key = "${scope}_${page.index}.$extension"
        val mutex = mutexes.getOrPut(key) { Mutex() }

        mutex.withLock {
            val scopeDir = File(rootDir(context), scope).apply { mkdirs() }
            val target = File(scopeDir, "${page.index}.$extension")
            if (target.exists() && target.length() > 0L) {
                target.setLastModified(System.currentTimeMillis())
                return@withLock target
            }

            val tmpFile = File(scopeDir, "${page.index}.tmp")
            tmpFile.delete()
            streamFn().use { input ->
                tmpFile.outputStream().use { output ->
                    input.copyTo(output)
                }
            }
            if (!tmpFile.renameTo(target)) {
                tmpFile.copyTo(target, overwrite = true)
                tmpFile.delete()
            }
            pruneIfNeeded(rootDir(context), excluding = target)
            target
        }
    }

    fun clearScope(context: Context, scopeKey: String) {
        val scope = sanitizeSegment(scopeKey)
        File(rootDir(context), scope).deleteRecursively()
    }

    fun clearAll(context: Context) {
        rootDir(context).deleteRecursively()
        mutexes.clear()
    }

    private fun resolveExtension(page: ReaderPage): String {
        val ext = page.mediaName?.substringAfterLast('.', "")?.lowercase(Locale.ROOT)
        if (!ext.isNullOrEmpty() && MediaUtil.isVideoExtension(page.mediaName)) {
            return ext
        }
        return page.stream?.let { streamFn ->
            MediaUtil.findVideoType(streamFn)?.extension
        } ?: "mp4"
    }

    private fun rootDir(context: Context): File = File(context.cacheDir, CACHE_DIR_NAME)

    private fun sanitizeSegment(value: String): String {
        return DiskUtil.buildValidFilename(value).ifBlank { "default" }
    }

    private fun pruneIfNeeded(root: File, excluding: File) {
        if (!root.exists()) return
        val files = root.walkTopDown()
            .filter { it.isFile && !it.name.endsWith(".tmp") && it != excluding }
            .toList()
        var totalBytes = files.sumOf { it.length() } + excluding.length()
        if (totalBytes <= MAX_CACHE_BYTES) return

        for (file in files.sortedBy { it.lastModified() }) {
            val size = file.length()
            if (file.delete()) {
                totalBytes -= size
                if (totalBytes <= MAX_CACHE_BYTES) break
            }
        }
    }
}

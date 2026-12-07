package tachiyomi.core.common.util.system

import logcat.LogPriority
import java.io.ByteArrayInputStream
import java.io.File
import java.io.InputStream
import java.util.Locale

object MediaUtil {

    private const val SNIFF_BUFFER_SIZE = 64

    private val NON_MEDIA_EXTENSIONS = setOf(
        "xml",
        "json",
        "txt",
        "md",
        "nfo",
        "srt",
        "ass",
        "vtt",
        "db",
        "ini",
        "css",
        "js",
        "html",
        "xhtml",
        "opf",
        "ncx",
        "pdf",
        "cbz",
        "zip",
        "cbr",
        "rar",
        "cb7",
        "7z",
        "cbt",
        "tar",
        "epub",
    )

    // Still-image ISO-BMFF brands (AVIF/HEIF) share the "ftyp" box with MP4/MOV and must stay in ImageUtil.
    private val IMAGE_FTYP_BRANDS = setOf(
        "avif",
        "avis",
        "heic",
        "heix",
        "hevc",
        "hevx",
        "mif1",
        "msf1",
    )

    private val MP4_FTYP_BRANDS = setOf(
        "isom",
        "iso2",
        "iso5",
        "iso6",
        "mp41",
        "mp42",
        "avc1",
        "mp71",
        "dash",
        "f4v ",
    )

    private val M4V_FTYP_BRANDS = setOf(
        "M4V ",
        "M4VH",
        "M4VP",
    )

    enum class VideoType(val mime: String, val extension: String) {
        MP4("video/mp4", "mp4"),
        M4V("video/x-m4v", "m4v"),
        WEBM("video/webm", "webm"),
        MKV("video/x-matroska", "mkv"),
        MOV("video/quicktime", "mov"),
        THREE_GP("video/3gpp", "3gp"),
    }

    sealed interface MediaType {
        val mime: String
        val extension: String

        data class Image(val type: ImageUtil.ImageType) : MediaType {
            override val mime: String get() = type.mime
            override val extension: String get() = type.extension
        }

        data class Video(val type: VideoType) : MediaType {
            override val mime: String get() = type.mime
            override val extension: String get() = type.extension
        }
    }

    fun isVideoExtension(name: String?): Boolean {
        val extension = normalizedExtension(name) ?: return false
        return VideoType.entries.any { it.extension == extension }
    }

    fun isNonMediaName(name: String?): Boolean {
        val fileName = name?.substringAfterLast('/')?.substringAfterLast('\\') ?: return true
        if (fileName.isEmpty() || fileName.startsWith('.')) return true
        val extension = normalizedExtension(fileName) ?: return false
        return extension in NON_MEDIA_EXTENSIONS
    }

    fun isVideo(name: String?, openStream: (() -> InputStream)? = null): Boolean {
        if (name == null) return false
        if (isVideoExtension(name)) return true
        if (ImageUtil.isImageExtension(name) || isNonMediaName(name)) return false
        return openStream?.let { findVideoType(it) } != null
    }

    fun isVideo(file: File): Boolean {
        if (isVideoExtension(file.name)) return true
        if (ImageUtil.isImageExtension(file.name) || isNonMediaName(file.name)) return false
        return file.exists() && findVideoType { file.inputStream() } != null
    }

    fun isSupportedChapterMedia(name: String?, openStream: (() -> InputStream)? = null): Boolean {
        if (name == null) return false
        if (isVideoExtension(name) || ImageUtil.isImageExtension(name)) return true
        if (isNonMediaName(name)) return false
        val opener = openStream ?: return false
        return findMediaType(opener) != null
    }

    fun findVideoType(openStream: () -> InputStream): VideoType? {
        return try {
            openStream().use(::findVideoType)
        } catch (e: Exception) {
            logcat(LogPriority.ERROR) { "findVideoType: ${e.message}" }
            null
        }
    }

    fun findVideoType(stream: InputStream): VideoType? {
        val header = ByteArray(SNIFF_BUFFER_SIZE)
        var offset = 0
        while (offset < header.size) {
            val read = stream.read(header, offset, header.size - offset)
            if (read <= 0) break
            offset += read
        }
        return findVideoType(header, offset)
    }

    fun findVideoType(header: ByteArray, length: Int = header.size): VideoType? {
        if (length <= 0) return null

        // EBML header used by Matroska (.mkv) and WebM (.webm)
        if (length >= 4 &&
            header[0] == 0x1A.toByte() &&
            header[1] == 0x45.toByte() &&
            header[2] == 0xDF.toByte() &&
            header[3] == 0xA3.toByte()
        ) {
            val limit = minOf(length, SNIFF_BUFFER_SIZE)
            val ascii = header.copyOfRange(0, limit).toString(Charsets.ISO_8859_1)
            return when {
                ascii.contains("webm", ignoreCase = true) -> VideoType.WEBM
                ascii.contains("matroska", ignoreCase = true) -> VideoType.MKV
                else -> VideoType.MKV
            }
        }

        // ISO Base Media File Format ("ftyp" box at offset 4)
        if (length >= 12 &&
            header[4] == 'f'.code.toByte() &&
            header[5] == 't'.code.toByte() &&
            header[6] == 'y'.code.toByte() &&
            header[7] == 'p'.code.toByte()
        ) {
            val majorBrand = String(header, 8, 4, Charsets.US_ASCII)
            if (majorBrand in IMAGE_FTYP_BRANDS) return null

            brandToVideoType(majorBrand)?.let { return it }

            var brandOffset = 16
            while (brandOffset + 4 <= minOf(length, SNIFF_BUFFER_SIZE)) {
                val compatibleBrand = String(header, brandOffset, 4, Charsets.US_ASCII)
                if (compatibleBrand !in IMAGE_FTYP_BRANDS) {
                    brandToVideoType(compatibleBrand)?.let { return it }
                }
                brandOffset += 4
            }
        }

        return null
    }

    fun findMediaType(openStream: () -> InputStream): MediaType? {
        return try {
            val probe = ByteArray(SNIFF_BUFFER_SIZE)
            val read = openStream().use { stream ->
                var offset = 0
                while (offset < probe.size) {
                    val count = stream.read(probe, offset, probe.size - offset)
                    if (count <= 0) break
                    offset += count
                }
                offset
            }
            findVideoType(probe, read)?.let { return MediaType.Video(it) }

            val imageType = openStream().use { ImageUtil.findImageType(it) }
                ?: ByteArrayInputStream(probe, 0, read).use { ImageUtil.findImageType(it) }
            imageType?.let { MediaType.Image(it) }
        } catch (e: Exception) {
            logcat(LogPriority.ERROR) { "findMediaType: ${e.message}" }
            null
        }
    }

    fun findMediaExtension(stream: InputStream): String? {
        val bytes = stream.readBytes()
        findVideoType(bytes, bytes.size)?.let { return it.extension }
        return ByteArrayInputStream(bytes).use { ImageUtil.findImageType(it)?.extension }
    }

    fun getExtensionFromMimeType(mime: String?, openStream: () -> InputStream): String {
        val normalized = mime?.substringBefore(';')?.trim()?.lowercase(Locale.ROOT)
        if (normalized != null) {
            val videoExt = when (normalized) {
                "video/mp4" -> VideoType.MP4.extension
                "video/x-m4v" -> VideoType.M4V.extension
                "video/webm" -> VideoType.WEBM.extension
                "video/x-matroska", "video/matroska" -> VideoType.MKV.extension
                "video/quicktime" -> VideoType.MOV.extension
                "video/3gpp", "video/3gpp2" -> VideoType.THREE_GP.extension
                else -> VideoType.entries.find { it.mime == normalized }?.extension
            }
            if (videoExt != null) return videoExt

            val imageExt = when (normalized) {
                "image/jpg" -> ImageUtil.ImageType.JPEG.extension
                else -> ImageUtil.ImageType.entries.find { it.mime == normalized }?.extension
            }
            if (imageExt != null) return imageExt
        }
        return findMediaType(openStream)?.extension ?: "jpg"
    }

    private fun brandToVideoType(brand: String): VideoType? = when {
        brand == "qt  " -> VideoType.MOV
        brand in M4V_FTYP_BRANDS -> VideoType.M4V
        brand.startsWith("3gp") || brand.startsWith("3g2") -> VideoType.THREE_GP
        brand in MP4_FTYP_BRANDS -> VideoType.MP4
        else -> null
    }

    private fun normalizedExtension(name: String?): String? {
        val fileName = name?.substringAfterLast('/')?.substringAfterLast('\\') ?: return null
        val dotIndex = fileName.lastIndexOf('.')
        if (dotIndex <= 0 || dotIndex >= fileName.lastIndex) return null
        return fileName.substring(dotIndex + 1).lowercase(Locale.ROOT)
    }
}

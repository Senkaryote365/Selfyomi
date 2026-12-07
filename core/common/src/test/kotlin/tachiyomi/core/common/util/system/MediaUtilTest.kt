package tachiyomi.core.common.util.system

import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import java.io.ByteArrayInputStream

class MediaUtilTest {

    @Test
    fun `image extension check is case insensitive and handles jpeg`() {
        ImageUtil.isImageExtension("page_01.jpg") shouldBe true
        ImageUtil.isImageExtension("page_01.JPEG") shouldBe true
        ImageUtil.isImageExtension("folder/panel.WebP") shouldBe true
        ImageUtil.isImageExtension("cover.AVIF") shouldBe true
        ImageUtil.isImageExtension("clip.mp4") shouldBe false
        ImageUtil.isImageExtension("ComicInfo.xml") shouldBe false
        ImageUtil.isImageExtension("noextension") shouldBe false
    }

    @Test
    fun `video extension check is case insensitive across supported formats`() {
        MediaUtil.isVideoExtension("01_motion.mp4") shouldBe true
        MediaUtil.isVideoExtension("02_MOTION.MP4") shouldBe true
        MediaUtil.isVideoExtension("03.webm") shouldBe true
        MediaUtil.isVideoExtension("04.MKV") shouldBe true
        MediaUtil.isVideoExtension("05.mov") shouldBe true
        MediaUtil.isVideoExtension("06.m4v") shouldBe true
        MediaUtil.isVideoExtension("07.3gp") shouldBe true
        MediaUtil.isVideoExtension("08.png") shouldBe false
        MediaUtil.isVideoExtension(".nomedia") shouldBe false
    }

    @Test
    fun `findVideoType detects mp4 webm mkv mov and excludes avif or heic`() {
        MediaUtil.findVideoType(ftypHeader("isom")) shouldBe MediaUtil.VideoType.MP4
        MediaUtil.findVideoType(ftypHeader("mp42")) shouldBe MediaUtil.VideoType.MP4
        MediaUtil.findVideoType(ftypHeader("qt  ")) shouldBe MediaUtil.VideoType.MOV
        MediaUtil.findVideoType(ftypHeader("M4V ")) shouldBe MediaUtil.VideoType.M4V
        MediaUtil.findVideoType(ftypHeader("3gp5")) shouldBe MediaUtil.VideoType.THREE_GP

        // Image ISO-BMFF containers must not be misclassified as video
        MediaUtil.findVideoType(ftypHeader("avif")) shouldBe null
        MediaUtil.findVideoType(ftypHeader("avis")) shouldBe null
        MediaUtil.findVideoType(ftypHeader("heic")) shouldBe null
        MediaUtil.findVideoType(ftypHeader("mif1")) shouldBe null

        MediaUtil.findVideoType(ebmlHeader("webm")) shouldBe MediaUtil.VideoType.WEBM
        MediaUtil.findVideoType(ebmlHeader("matroska")) shouldBe MediaUtil.VideoType.MKV
    }

    @Test
    fun `isSupportedChapterMedia skips metadata and accepts video by extension or magic bytes`() {
        MediaUtil.isSupportedChapterMedia("ComicInfo.xml") shouldBe false
        MediaUtil.isSupportedChapterMedia(".nomedia") shouldBe false
        MediaUtil.isSupportedChapterMedia("001.JPG") shouldBe true
        MediaUtil.isSupportedChapterMedia("002.MP4") shouldBe true
        MediaUtil.isSupportedChapterMedia("003_stream") {
            ByteArrayInputStream(ftypHeader("isom"))
        } shouldBe true
        MediaUtil.isSupportedChapterMedia("004_webm") {
            ByteArrayInputStream(ebmlHeader("webm"))
        } shouldBe true
    }

    @Test
    fun `getExtensionFromMimeType resolves video and image MIME types`() {
        val empty = { ByteArrayInputStream(ByteArray(0)) }
        MediaUtil.getExtensionFromMimeType("video/mp4", empty) shouldBe "mp4"
        MediaUtil.getExtensionFromMimeType("video/webm; codecs=\"vp9\"", empty) shouldBe "webm"
        MediaUtil.getExtensionFromMimeType("image/jpeg", empty) shouldBe "jpg"
        MediaUtil.getExtensionFromMimeType("image/jpg", empty) shouldBe "jpg"
        MediaUtil.getExtensionFromMimeType(null) {
            ByteArrayInputStream(ebmlHeader("webm"))
        } shouldBe "webm"
    }

    private fun ftypHeader(brand: String): ByteArray {
        val brandBytes = brand.toByteArray(Charsets.US_ASCII)
        return byteArrayOf(
            0x00,
            0x00,
            0x00,
            0x18,
            'f'.code.toByte(),
            't'.code.toByte(),
            'y'.code.toByte(),
            'p'.code.toByte(),
            brandBytes[0],
            brandBytes[1],
            brandBytes[2],
            brandBytes[3],
            0x00,
            0x00,
            0x02,
            0x00,
        )
    }

    private fun ebmlHeader(docType: String): ByteArray {
        val docBytes = docType.toByteArray(Charsets.US_ASCII)
        return byteArrayOf(0x1A, 0x45, 0xDF.toByte(), 0xA3.toByte(), 0x42, 0x82.toByte()) + docBytes
    }
}

package eu.kanade.tachiyomi.ui.reader.viewer

import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test

class ReaderAnimatedRoutingTest {

    @Test
    fun `webp animates natively on API 28 plus and falls back below API 28`() {
        val webpHeader = byteArrayOf(
            'R'.code.toByte(),
            'I'.code.toByte(),
            'F'.code.toByte(),
            'F'.code.toByte(),
            0x24,
            0x00,
            0x00,
            0x00,
            'W'.code.toByte(),
            'E'.code.toByte(),
            'B'.code.toByte(),
            'P'.code.toByte(),
        )

        ReaderPageImageView.shouldUsePlatformAnimatedDrawable(webpHeader, webpHeader.size, sdkInt = 27) shouldBe false
        ReaderPageImageView.shouldUsePlatformAnimatedDrawable(webpHeader, webpHeader.size, sdkInt = 28) shouldBe true
        ReaderPageImageView.shouldUsePlatformAnimatedDrawable(webpHeader, webpHeader.size, sdkInt = 35) shouldBe true
    }

    @Test
    fun `gif routing respects Android sub-20ms delay clamp before API 34`() {
        val gif30Fps = buildTestGif(delayCentiseconds = 3, withGlobalColorTable = true)
        val gif100Fps = buildTestGif(delayCentiseconds = 1, withGlobalColorTable = true)
        val gifZeroDelay = buildTestGif(delayCentiseconds = 0, withGlobalColorTable = false)

        ReaderPageImageView.shouldUsePlatformAnimatedDrawable(gif30Fps, gif30Fps.size, sdkInt = 27) shouldBe false
        ReaderPageImageView.shouldUsePlatformAnimatedDrawable(gif30Fps, gif30Fps.size, sdkInt = 33) shouldBe true
        ReaderPageImageView.shouldUsePlatformAnimatedDrawable(gif100Fps, gif100Fps.size, sdkInt = 33) shouldBe false
        ReaderPageImageView.shouldUsePlatformAnimatedDrawable(gifZeroDelay, gifZeroDelay.size, sdkInt = 33) shouldBe
            false
        ReaderPageImageView.shouldUsePlatformAnimatedDrawable(gif100Fps, gif100Fps.size, sdkInt = 34) shouldBe true
        ReaderPageImageView.shouldUsePlatformAnimatedDrawable(gifZeroDelay, gifZeroDelay.size, sdkInt = 35) shouldBe
            true
    }

    @Test
    fun `apng routes to GPU view rather than Android platform AnimatedImageDrawable`() {
        val pngHeader = byteArrayOf(
            0x89.toByte(),
            'P'.code.toByte(),
            'N'.code.toByte(),
            'G'.code.toByte(),
            0x0D,
            0x0A,
            0x1A,
            0x0A,
            0x00,
            0x00,
            0x00,
            0x0D,
            'I'.code.toByte(),
            'H'.code.toByte(),
            'D'.code.toByte(),
            'R'.code.toByte(),
        )

        ReaderPageImageView.shouldUsePlatformAnimatedDrawable(pngHeader, pngHeader.size, sdkInt = 35) shouldBe false
    }

    @Test
    fun `gpu delay normalization supports 120fps and keeps crisp target dimensions`() {
        ReaderAnimatedGpuView.normalizeDelayMs(0) shouldBe 16
        ReaderAnimatedGpuView.normalizeDelayMs(4) shouldBe 8
        ReaderAnimatedGpuView.normalizeDelayMs(8) shouldBe 8
        ReaderAnimatedGpuView.normalizeDelayMs(33) shouldBe 33

        ReaderAnimatedGpuView.computeTargetSize(1080, 1920, maxDim = 2560) shouldBe (1080 to 1920)
        ReaderAnimatedGpuView.computeTargetSize(1440, 2880, maxDim = 2560) shouldBe (1280 to 2560)
    }

    private fun buildTestGif(delayCentiseconds: Int, withGlobalColorTable: Boolean): ByteArray {
        val packed = if (withGlobalColorTable) 0x80 else 0x00 // 2-color GCT (6 bytes) when enabled
        val bytes = mutableListOf<Byte>(
            'G'.code.toByte(),
            'I'.code.toByte(),
            'F'.code.toByte(),
            '8'.code.toByte(),
            '9'.code.toByte(),
            'a'.code.toByte(),
            0x02,
            0x00,
            0x02,
            0x00,
            packed.toByte(),
            0x00,
            0x00,
        )
        if (withGlobalColorTable) {
            repeat(6) { bytes += 0x00 }
        }
        // Netscape application extension block (sub-block size 3 + terminator)
        bytes += listOf<Byte>(0x21, 0xFF.toByte(), 0x03, 0x01, 0x00, 0x00, 0x00)
        // Graphic Control Extension (21 F9 04 <packed> <delayLo> <delayHi> <trans> 00)
        bytes += listOf<Byte>(
            0x21,
            0xF9.toByte(),
            0x04,
            0x04,
            (delayCentiseconds and 0xFF).toByte(),
            ((delayCentiseconds ushr 8) and 0xFF).toByte(),
            0x00,
            0x00,
        )
        bytes += 0x3B
        return bytes.toByteArray()
    }
}

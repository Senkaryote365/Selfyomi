package eu.kanade.tachiyomi.ui.reader.viewer

import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test

class ReaderAnimatedRoutingTest {

    @Test
    fun `webp animates natively at 1x on API 28 plus and uses GPU view for boosted speeds or pre-P`() {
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

        AnimatedImageRouting.shouldUsePlatformAnimatedDrawable(webpHeader, webpHeader.size, 27) shouldBe false
        AnimatedImageRouting.shouldUsePlatformAnimatedDrawable(webpHeader, webpHeader.size, 28) shouldBe true
        AnimatedImageRouting.shouldUsePlatformAnimatedDrawable(webpHeader, webpHeader.size, 35) shouldBe true
        AnimatedImageRouting.shouldUsePlatformAnimatedDrawable(
            webpHeader,
            webpHeader.size,
            sdkInt = 35,
            speedMultiplier = 2f,
        ) shouldBe false
    }

    @Test
    fun `gif routing respects Android sub-20ms delay clamp before API 34 and boosted speeds`() {
        val gif30Fps = buildTestGif(delayCentiseconds = 3, withGlobalColorTable = true)
        val gif100Fps = buildTestGif(delayCentiseconds = 1, withGlobalColorTable = true)
        val gifZeroDelay = buildTestGif(delayCentiseconds = 0, withGlobalColorTable = false)
        val gifSlow10Fps = buildTestGif(delayCentiseconds = 10, withGlobalColorTable = true)

        AnimatedImageRouting.shouldUsePlatformAnimatedDrawable(gif30Fps, gif30Fps.size, 27) shouldBe false
        AnimatedImageRouting.shouldUsePlatformAnimatedDrawable(gif30Fps, gif30Fps.size, 33) shouldBe true
        AnimatedImageRouting.shouldUsePlatformAnimatedDrawable(gif100Fps, gif100Fps.size, 33) shouldBe false
        AnimatedImageRouting.shouldUsePlatformAnimatedDrawable(gifZeroDelay, gifZeroDelay.size, 33) shouldBe false
        AnimatedImageRouting.shouldUsePlatformAnimatedDrawable(gif100Fps, gif100Fps.size, 34) shouldBe true
        AnimatedImageRouting.shouldUsePlatformAnimatedDrawable(gifZeroDelay, gifZeroDelay.size, 35) shouldBe true

        // Slow 100ms GIF stays on RenderThread at 2x (5cs) and 4x (3cs) even on API 33 when min60Fps is off,
        // while 8x (< 2cs) or min60Fps = true uses GPU view for exact millisecond pacing.
        AnimatedImageRouting.shouldUsePlatformAnimatedDrawable(
            gifSlow10Fps,
            gifSlow10Fps.size,
            sdkInt = 33,
            speedMultiplier = 4f,
            min60Fps = false,
        ) shouldBe true
        AnimatedImageRouting.shouldUsePlatformAnimatedDrawable(
            gifSlow10Fps,
            gifSlow10Fps.size,
            sdkInt = 35,
            speedMultiplier = 1f,
            min60Fps = true,
        ) shouldBe false
        AnimatedImageRouting.shouldUsePlatformAnimatedDrawable(
            gifSlow10Fps,
            gifSlow10Fps.size,
            sdkInt = 35,
            speedMultiplier = 8f,
            min60Fps = false,
        ) shouldBe false
        // Fast 30ms GIF at 4x (< 1cs) routes to GPU view for sub-10ms 120Hz cadence
        AnimatedImageRouting.shouldUsePlatformAnimatedDrawable(
            gif30Fps,
            gif30Fps.size,
            sdkInt = 35,
            speedMultiplier = 4f,
        ) shouldBe false
    }

    @Test
    fun `rewriting GIF frame delays scales centiseconds accurately in memory`() {
        val gif10Fps = buildTestGif(delayCentiseconds = 10, withGlobalColorTable = true)
        val rewritten2x = AnimatedImageRouting.rewriteGifFrameDelays(gif10Fps, speedMultiplier = 2f)
        val rewritten4x = AnimatedImageRouting.rewriteGifFrameDelays(gif10Fps, speedMultiplier = 4f)

        AnimatedImageRouting.probe(rewritten2x, rewritten2x.size).minGifDelayCs shouldBe 5
        AnimatedImageRouting.probe(rewritten4x, rewritten4x.size).minGifDelayCs shouldBe 3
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

        AnimatedImageRouting.shouldUsePlatformAnimatedDrawable(pngHeader, pngHeader.size, 35) shouldBe false
    }

    @Test
    fun `gpu delay normalization scales 1x 2x 4x cleanly and keeps crisp target dimensions`() {
        ReaderAnimatedGpuView.normalizeDelayMs(0) shouldBe 16
        ReaderAnimatedGpuView.normalizeDelayMs(4) shouldBe 8
        ReaderAnimatedGpuView.normalizeDelayMs(8) shouldBe 8
        ReaderAnimatedGpuView.normalizeDelayMs(100, speedMultiplier = 2f) shouldBe 50
        ReaderAnimatedGpuView.normalizeDelayMs(100, speedMultiplier = 4f) shouldBe 25
        ReaderAnimatedGpuView.normalizeDelayMs(100, speedMultiplier = 8f) shouldBe 13
        ReaderAnimatedGpuView.normalizeDelayMs(16, speedMultiplier = 4f) shouldBe 4
        ReaderAnimatedGpuView.normalizeDelayMs(16, speedMultiplier = 8f) shouldBe 2
        ReaderAnimatedGpuView.normalizeDelayMs(100, speedMultiplier = 1f, min60Fps = true) shouldBe 16
        ReaderAnimatedGpuView.normalizeDelayMs(100, speedMultiplier = 2f, min60Fps = true) shouldBe 8
        ReaderAnimatedGpuView.normalizeDelayMs(100, speedMultiplier = 4f, min60Fps = true) shouldBe 4
        ReaderAnimatedGpuView.normalizeDelayMs(100, speedMultiplier = 8f, min60Fps = true) shouldBe 2
        ReaderAnimatedGpuView.normalizeDelayMs(10, speedMultiplier = 1f, min60Fps = true) shouldBe 10

        ReaderAnimatedGpuView.computeTargetSize(1080, 1920, maxDim = 2560) shouldBe (1080 to 1920)
        ReaderAnimatedGpuView.computeTargetSize(1440, 2880, maxDim = 2560) shouldBe (1280 to 2560)

        // Keeps full display resolution when the entire animated loop fits VRAM budget,
        // and gracefully scales high-frame-count loops to fit VRAM without losing quality floor.
        ReaderAnimatedGpuView.computeAdaptiveTargetSize(
            srcW = 1080,
            srcH = 1440,
            maxDim = 2048,
            frameCount = 24,
            maxLoopBytes = 192L * 1024 * 1024,
        ) shouldBe (1080 to 1440)
        val (scaledW, scaledH) = ReaderAnimatedGpuView.computeAdaptiveTargetSize(
            srcW = 1440,
            srcH = 1920,
            maxDim = 2048,
            frameCount = 48,
            maxLoopBytes = 192L * 1024 * 1024,
        )
        (scaledW in 720 until 1440) shouldBe true
        (scaledW.toLong() * scaledH.toLong() * 4L * 48L <= 192L * 1024 * 1024 + 1024 * 1024) shouldBe true

        val (fit90W, fit90H) = ReaderAnimatedGpuView.computeAdaptiveTargetSize(
            srcW = 1080,
            srcH = 1440,
            maxDim = 2048,
            frameCount = 90,
            maxLoopBytes = 224L * 1024 * 1024,
        )
        (fit90W.toLong() * fit90H.toLong() * 4L * 90L <= 224L * 1024 * 1024 + 1024 * 1024) shouldBe true
        (fit90W >= 420) shouldBe true

        val (floorW, floorH) = ReaderAnimatedGpuView.computeAdaptiveTargetSize(
            srcW = 1440,
            srcH = 1920,
            maxDim = 2048,
            frameCount = 240,
            maxLoopBytes = 192L * 1024 * 1024,
        )
        floorW shouldBe 461
        floorH shouldBe 614
        val noImageGif = buildTestGif(delayCentiseconds = 10, withGlobalColorTable = true)
        AnimatedImageRouting.countFramesIfGif(noImageGif) shouldBe 0
    }

    private fun buildTestGif(delayCentiseconds: Int, withGlobalColorTable: Boolean): ByteArray {
        val packed = if (withGlobalColorTable) 0x80 else 0x00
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
        bytes += listOf<Byte>(0x21, 0xFF.toByte(), 0x03, 0x01, 0x00, 0x00, 0x00)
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

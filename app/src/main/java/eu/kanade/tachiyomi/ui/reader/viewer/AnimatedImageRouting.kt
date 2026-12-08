package eu.kanade.tachiyomi.ui.reader.viewer

import android.os.Build
import okio.BufferedSource
import kotlin.math.roundToInt

internal enum class AnimatedFormat {
    GIF,
    WEBP,
    OTHER,
}

internal data class AnimatedProbeResult(
    val format: AnimatedFormat,
    val minGifDelayCs: Int,
)

internal object AnimatedImageRouting {
    private const val PROBE_LIMIT_BYTES = 32 * 1024

    fun probe(source: BufferedSource): AnimatedProbeResult {
        return try {
            val peek = source.peek()
            val header = ByteArray(PROBE_LIMIT_BYTES)
            var totalRead = 0
            while (totalRead < header.size) {
                val read = peek.read(header, totalRead, header.size - totalRead)
                if (read <= 0) break
                totalRead += read
            }
            probe(header, totalRead)
        } catch (_: Exception) {
            AnimatedProbeResult(AnimatedFormat.OTHER, 0)
        }
    }

    fun probe(bytes: ByteArray, length: Int): AnimatedProbeResult {
        if (length < 12) return AnimatedProbeResult(AnimatedFormat.OTHER, 0)
        val isWebp = bytes[0] == 'R'.code.toByte() &&
            bytes[1] == 'I'.code.toByte() &&
            bytes[2] == 'F'.code.toByte() &&
            bytes[3] == 'F'.code.toByte() &&
            bytes[8] == 'W'.code.toByte() &&
            bytes[9] == 'E'.code.toByte() &&
            bytes[10] == 'B'.code.toByte() &&
            bytes[11] == 'P'.code.toByte()
        if (isWebp) return AnimatedProbeResult(AnimatedFormat.WEBP, 0)

        if (!isGifHeader(bytes, length)) {
            return AnimatedProbeResult(AnimatedFormat.OTHER, 0)
        }
        return AnimatedProbeResult(AnimatedFormat.GIF, findMinGifDelayCs(bytes, length))
    }

    fun shouldUsePlatformAnimatedDrawable(
        bytes: ByteArray,
        length: Int,
        sdkInt: Int,
        speedMultiplier: Float = 1f,
        min60Fps: Boolean = false,
    ): Boolean {
        return shouldUsePlatformAnimatedDrawable(probe(bytes, length), sdkInt, speedMultiplier, min60Fps)
    }

    fun shouldUsePlatformAnimatedDrawable(
        probe: AnimatedProbeResult,
        sdkInt: Int,
        speedMultiplier: Float = 1f,
        min60Fps: Boolean = false,
    ): Boolean {
        if (sdkInt < Build.VERSION_CODES.P) return false
        // Standard GIF uses centiseconds (10ms steps) so it cannot represent 16ms (60fps),
        // and WEBP/re-timed playback needs exact millisecond Choreographer pacing on GPU view.
        if (min60Fps) return false
        val safeSpeed = speedMultiplier.coerceIn(0.25f, 8f)
        return when (probe.format) {
            AnimatedFormat.WEBP -> safeSpeed <= 1.01f
            AnimatedFormat.GIF -> {
                if (safeSpeed <= 1.01f) {
                    if (sdkInt >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                        true
                    } else {
                        probe.minGifDelayCs >= 2
                    }
                } else {
                    if (probe.minGifDelayCs == Int.MAX_VALUE) {
                        true
                    } else if (probe.minGifDelayCs <= 0) {
                        false
                    } else {
                        val minPlatformCs = if (sdkInt >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE && safeSpeed <= 4.01f) {
                            1f
                        } else {
                            2f
                        }
                        (probe.minGifDelayCs / safeSpeed) >= minPlatformCs
                    }
                }
            }
            AnimatedFormat.OTHER -> false
        }
    }

    /**
     * Scales GIF Graphic Control Extension frame delays by dividing by [speedMultiplier] so Android's
     * RenderThread AnimatedImageDrawable plays sped-up GIFs without CPU re-encoding.
     */
    fun rewriteGifFrameDelays(bytes: ByteArray, speedMultiplier: Float): ByteArray {
        val safeSpeed = speedMultiplier.coerceIn(0.25f, 8f)
        if (safeSpeed <= 1.01f || !isGifHeader(bytes, bytes.size)) return bytes
        val out = bytes.copyOf()
        walkGifGceBlocks(out, out.size) { pos ->
            val origCs = (out[pos + 2].toInt() and 0xFF) or ((out[pos + 3].toInt() and 0xFF) shl 8)
            if (origCs > 0) {
                val scaledCs = (origCs / safeSpeed).roundToInt().coerceIn(1, 0xFFFF)
                out[pos + 2] = (scaledCs and 0xFF).toByte()
                out[pos + 3] = ((scaledCs ushr 8) and 0xFF).toByte()
            }
        }
        return out
    }

    fun countFramesIfGif(bytes: ByteArray, length: Int = bytes.size): Int {
        if (!isGifHeader(bytes, length)) return 0
        var frames = 0
        walkGifImageBlocks(bytes, length) { frames++ }
        return frames
    }

    private fun isGifHeader(bytes: ByteArray, length: Int): Boolean {
        return length >= 13 &&
            bytes[0] == 'G'.code.toByte() &&
            bytes[1] == 'I'.code.toByte() &&
            bytes[2] == 'F'.code.toByte() &&
            bytes[3] == '8'.code.toByte() &&
            (bytes[4] == '7'.code.toByte() || bytes[4] == '9'.code.toByte()) &&
            bytes[5] == 'a'.code.toByte()
    }

    private fun findMinGifDelayCs(bytes: ByteArray, length: Int): Int {
        var minDelay = Int.MAX_VALUE
        walkGifGceBlocks(bytes, length) { pos ->
            val delayCs = (bytes[pos + 2].toInt() and 0xFF) or ((bytes[pos + 3].toInt() and 0xFF) shl 8)
            if (delayCs < minDelay) {
                minDelay = delayCs
            }
        }
        return minDelay
    }

    private inline fun walkGifImageBlocks(
        bytes: ByteArray,
        length: Int,
        onImageBlock: () -> Unit,
    ) {
        if (!isGifHeader(bytes, length)) return
        val lsdPacked = bytes[10].toInt() and 0xFF
        val gctSize = if ((lsdPacked and 0x80) != 0) {
            3 * (1 shl ((lsdPacked and 0x07) + 1))
        } else {
            0
        }
        var pos = 13 + gctSize
        while (pos < length) {
            when (bytes[pos++].toInt() and 0xFF) {
                0x3B -> return
                0x21 -> {
                    if (pos >= length) return
                    pos++
                    pos = skipGifSubBlocks(bytes, length, pos)
                }
                0x2C -> {
                    if (pos + 9 > length) return
                    onImageBlock()
                    val lctPacked = bytes[pos + 8].toInt() and 0xFF
                    pos += 9
                    if ((lctPacked and 0x80) != 0) {
                        pos += 3 * (1 shl ((lctPacked and 0x07) + 1))
                    }
                    if (pos >= length) return
                    pos++
                    pos = skipGifSubBlocks(bytes, length, pos)
                }
                else -> return
            }
        }
    }

    private inline fun walkGifGceBlocks(
        bytes: ByteArray,
        length: Int,
        onGce: (posAtBlockSize: Int) -> Unit,
    ) {
        if (!isGifHeader(bytes, length)) return
        val lsdPacked = bytes[10].toInt() and 0xFF
        val gctSize = if ((lsdPacked and 0x80) != 0) {
            3 * (1 shl ((lsdPacked and 0x07) + 1))
        } else {
            0
        }
        var pos = 13 + gctSize
        while (pos < length) {
            when (bytes[pos++].toInt() and 0xFF) {
                0x3B -> return
                0x21 -> {
                    if (pos >= length) return
                    val label = bytes[pos++].toInt() and 0xFF
                    if (label == 0xF9 && pos + 3 < length && (bytes[pos].toInt() and 0xFF) == 4) {
                        onGce(pos)
                    }
                    pos = skipGifSubBlocks(bytes, length, pos)
                }
                0x2C -> {
                    if (pos + 9 > length) return
                    val lctPacked = bytes[pos + 8].toInt() and 0xFF
                    pos += 9
                    if ((lctPacked and 0x80) != 0) {
                        pos += 3 * (1 shl ((lctPacked and 0x07) + 1))
                    }
                    if (pos >= length) return
                    pos++
                    pos = skipGifSubBlocks(bytes, length, pos)
                }
                else -> return
            }
        }
    }

    private fun skipGifSubBlocks(bytes: ByteArray, length: Int, startPos: Int): Int {
        var pos = startPos
        while (pos < length) {
            val subLen = bytes[pos++].toInt() and 0xFF
            if (subLen == 0) break
            pos += subLen
        }
        return pos
    }
}

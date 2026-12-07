package eu.kanade.tachiyomi.data.coil

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.drawable.Animatable
import android.graphics.drawable.Drawable
import android.os.SystemClock
import androidx.core.graphics.createBitmap
import ca.mpreg.imagedecoder.ImageDecoder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import logcat.LogPriority
import tachiyomi.core.common.util.system.logcat
import java.io.ByteArrayInputStream

/**
 * Animated [Drawable] powered by [ImageDecoder] so formats without native Android animated drawable
 * support (such as animated AVIF, APNG, JXL, and pre-API-28 animated WebP) play in motion.
 */
class AnimatedDecoderDrawable(
    private val encodedBytes: ByteArray,
    private val isHdr: Boolean,
    initialBitmap: Bitmap,
    initialDelayMs: Int,
    private val sampleSize: Int = 1,
) : Drawable(), Animatable {

    private var currentBitmap: Bitmap = initialBitmap
    private var currentDelayMs: Int = normalizeDelay(initialDelayMs)
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val lock = Any()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var decodeJob: Job? = null

    @Volatile
    private var isPlaying = false

    @Volatile
    private var shouldResumeOnVisible = false

    override fun getIntrinsicWidth(): Int = initialWidth

    override fun getIntrinsicHeight(): Int = initialHeight

    private val initialWidth = initialBitmap.width
    private val initialHeight = initialBitmap.height

    override fun draw(canvas: Canvas) {
        val bitmap = synchronized(lock) { currentBitmap }
        if (!bitmap.isRecycled) {
            canvas.drawBitmap(bitmap, null, bounds, paint)
        }
    }

    override fun setAlpha(alpha: Int) {
        paint.alpha = alpha
        invalidateSelf()
    }

    override fun setColorFilter(colorFilter: ColorFilter?) {
        paint.colorFilter = colorFilter
        invalidateSelf()
    }

    @Deprecated("Deprecated in Java")
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT

    override fun isRunning(): Boolean = isPlaying

    override fun start() {
        shouldResumeOnVisible = true
        if (isPlaying) return
        isPlaying = true
        launchLoop()
    }

    override fun stop() {
        shouldResumeOnVisible = false
        pauseLoop()
    }

    override fun setVisible(visible: Boolean, restart: Boolean): Boolean {
        val changed = super.setVisible(visible, restart)
        if (visible) {
            if (restart || shouldResumeOnVisible) {
                start()
            }
        } else {
            pauseLoop()
        }
        return changed
    }

    private fun pauseLoop() {
        isPlaying = false
        decodeJob?.cancel()
        decodeJob = null
    }

    private fun launchLoop() {
        decodeJob?.cancel()
        decodeJob = scope.launch(Dispatchers.IO) {
            try {
                ImageDecoder.open(ByteArrayInputStream(encodedBytes)).use { decoder ->
                    // Frame 0 is already displayed in initialBitmap; advance to frame 1 first.
                    if (decoder.hasNext) {
                        decoder.decodeNext().close()
                    }
                    var delayMs = currentDelayMs.toLong()
                    while (isActive && isPlaying) {
                        val frameStart = SystemClock.uptimeMillis()
                        if (!decoder.hasNext) {
                            decoder.rewind()
                        }
                        val (nextBitmap, nextDuration) = decoder.decodeNext().use { frame ->
                            val decoded = decodeFrameToBitmap(frame, isHdr, sampleSize)
                            decoded to frame.duration
                        }
                        val elapsed = SystemClock.uptimeMillis() - frameStart
                        val waitMs = (delayMs - elapsed).coerceAtLeast(0L)
                        if (waitMs > 0L) {
                            delay(waitMs)
                        }
                        if (!isActive || !isPlaying) break
                        withContext(Dispatchers.Main.immediate) {
                            if (isPlaying) {
                                synchronized(lock) {
                                    currentBitmap = nextBitmap
                                }
                                currentDelayMs = normalizeDelay(nextDuration)
                                invalidateSelf()
                            }
                        }
                        delayMs = currentDelayMs.toLong()
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                logcat(LogPriority.ERROR, e) { "Animated decode loop failed" }
                withContext(Dispatchers.Main.immediate) {
                    isPlaying = false
                }
            }
        }
    }

    companion object {
        private const val DEFAULT_FRAME_DELAY_MS = 100
        private const val MIN_FRAME_DELAY_MS = 16

        fun normalizeDelay(durationMs: Int): Int {
            return if (durationMs <= 0) {
                DEFAULT_FRAME_DELAY_MS
            } else {
                durationMs.coerceAtLeast(MIN_FRAME_DELAY_MS)
            }
        }

        fun decodeFrameToBitmap(
            frame: ImageDecoder.Frame,
            isHdr: Boolean,
            sampleSize: Int = 1,
        ): Bitmap {
            val config = if (isHdr) Bitmap.Config.RGBA_F16 else Bitmap.Config.ARGB_8888
            val raw = createBitmap(frame.width, frame.height, config).apply {
                frame.image.rewind()
                copyPixelsFromBuffer(frame.image)
            }
            if (sampleSize <= 1) {
                return raw
            }
            val scaledWidth = (raw.width / sampleSize).coerceAtLeast(1)
            val scaledHeight = (raw.height / sampleSize).coerceAtLeast(1)
            return Bitmap.createScaledBitmap(raw, scaledWidth, scaledHeight, true).also {
                if (it !== raw) {
                    raw.recycle()
                }
            }
        }
    }
}

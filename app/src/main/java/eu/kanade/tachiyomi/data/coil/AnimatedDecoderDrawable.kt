package eu.kanade.tachiyomi.data.coil

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.drawable.Animatable
import android.graphics.drawable.Drawable
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.core.graphics.createBitmap
import ca.mpreg.imagedecoder.ImageDecoder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import logcat.LogPriority
import tachiyomi.core.common.util.system.logcat
import java.io.ByteArrayInputStream
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Animated [Drawable] powered by [ImageDecoder] with pipelined lookahead decoding, reusable bitmap
 * ring buffers, bounded loop caching, and monotonic frame scheduling for smooth mobile playback.
 */
class AnimatedDecoderDrawable(
    private val encodedBytes: ByteArray,
    private val isHdr: Boolean,
    initialBitmap: Bitmap,
    initialDelayMs: Int,
    private val maxTargetWidth: Int,
    private val maxTargetHeight: Int,
) : Drawable(), Animatable {

    private data class FrameEntry(
        val bitmap: Bitmap,
        val delayMs: Int,
    )

    private sealed interface ProducedItem {
        data class Frame(val entry: FrameEntry) : ProducedItem
        data object CacheCompleted : ProducedItem
    }

    private val initialWidth = initialBitmap.width
    private val initialHeight = initialBitmap.height

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val scalePaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val handlerToken = Any()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val mainScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val decodeScope = CoroutineScope(SupervisorJob() + Dispatchers.Default.limitedParallelism(1))

    @Volatile
    private var currentBitmap: Bitmap = initialBitmap

    @Volatile
    private var isPlaying = false

    @Volatile
    private var shouldResumeOnVisible = false

    private val cachedFrames = ArrayList<FrameEntry>()
    private var cachedBytesTotal = initialBitmap.allocationByteCount.toLong()
    private var isCacheComplete = false
    private var isCacheDisabled = cachedBytesTotal > MAX_LOOP_CACHE_BYTES / 2L

    private val streamRing = arrayOfNulls<Bitmap>(RING_BUFFER_SIZE)
    private var streamRingIndex = 0
    private var scratchRawBitmap: Bitmap? = null

    private var frameChannel: Channel<ProducedItem>? = null
    private var producerJob: Job? = null
    private var consumerJob: Job? = null
    private var cachedLoopIndex = 0
    private var cachedNextDueMs = 0L

    private val initialDelay = normalizeDelay(initialDelayMs)

    init {
        if (!isCacheDisabled) {
            cachedFrames += FrameEntry(initialBitmap, initialDelay)
        }
    }

    private val cachedFrameRunnable = object : Runnable {
        override fun run() {
            if (!isPlaying || !isCacheComplete || cachedFrames.isEmpty()) return
            cachedLoopIndex = (cachedLoopIndex + 1) % cachedFrames.size
            val entry = cachedFrames[cachedLoopIndex]
            currentBitmap = entry.bitmap
            invalidateSelf()

            val now = SystemClock.uptimeMillis()
            cachedNextDueMs += entry.delayMs
            if (now - cachedNextDueMs > entry.delayMs * MAX_LAG_MULTIPLIER) {
                cachedNextDueMs = now + entry.delayMs
            }
            mainHandler.postAtTime(this, handlerToken, cachedNextDueMs)
        }
    }

    override fun getIntrinsicWidth(): Int = initialWidth

    override fun getIntrinsicHeight(): Int = initialHeight

    override fun draw(canvas: Canvas) {
        val bitmap = currentBitmap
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
        if (isCacheComplete && cachedFrames.size > 1) {
            startCachedLoop()
        } else {
            launchStreamingLoop()
        }
    }

    override fun stop() {
        shouldResumeOnVisible = false
        pauseLoop()
    }

    override fun setVisible(visible: Boolean, restart: Boolean): Boolean {
        val changed = super.setVisible(visible, restart)
        if (visible) {
            if (shouldResumeOnVisible) {
                start()
            }
        } else {
            pauseLoop()
        }
        return changed
    }

    private fun pauseLoop() {
        isPlaying = false
        mainHandler.removeCallbacksAndMessages(handlerToken)
        consumerJob?.cancel()
        consumerJob = null
        producerJob?.cancel()
        producerJob = null
        frameChannel?.close()
        frameChannel = null
    }

    private fun startCachedLoop() {
        if (cachedFrames.isEmpty()) return
        mainHandler.removeCallbacksAndMessages(handlerToken)
        cachedLoopIndex = cachedLoopIndex.coerceIn(0, cachedFrames.lastIndex)
        val entry = cachedFrames[cachedLoopIndex]
        currentBitmap = entry.bitmap
        invalidateSelf()
        cachedNextDueMs = SystemClock.uptimeMillis() + entry.delayMs
        mainHandler.postAtTime(cachedFrameRunnable, handlerToken, cachedNextDueMs)
    }

    private fun launchStreamingLoop() {
        pauseLoop()
        isPlaying = true
        if (!isCacheDisabled && !isCacheComplete) {
            cachedFrames.clear()
            cachedFrames += FrameEntry(currentBitmap, initialDelay)
            cachedBytesTotal = currentBitmap.allocationByteCount.toLong()
        }

        val queue = Channel<ProducedItem>(capacity = 1)
        frameChannel = queue

        producerJob = decodeScope.launch {
            try {
                ImageDecoder.open(ByteArrayInputStream(encodedBytes)).use { decoder ->
                    // Frame 0 is already displayed in initialBitmap; advance cleanly to frame 1.
                    if (decoder.hasNext) {
                        decoder.decodeNext().close()
                    }
                    var decodedCount = 0
                    while (isActive && isPlaying) {
                        if (!decoder.hasNext) {
                            decoder.rewind()
                        }
                        val frame = decoder.decodeNext()
                        val frameIndex = frame.index
                        val frameDelayMs = normalizeDelay(frame.duration)

                        if (decodedCount > 0 && frameIndex == 0 && !isCacheDisabled && cachedFrames.size > 1) {
                            frame.close()
                            isCacheComplete = true
                            queue.send(ProducedItem.CacheCompleted)
                            return@launch
                        }

                        var storeInCache = false
                        val bitmap = frame.use { decodedFrame ->
                            val (targetW, targetH) = computeTargetSize(
                                srcWidth = decodedFrame.width,
                                srcHeight = decodedFrame.height,
                                maxWidth = maxTargetWidth,
                                maxHeight = maxTargetHeight,
                            )
                            val config = if (isHdr) Bitmap.Config.RGBA_F16 else Bitmap.Config.ARGB_8888
                            val estBytes = targetW.toLong() * targetH.toLong() * if (isHdr) 8L else 4L
                            if (!isCacheDisabled && cachedBytesTotal + estBytes <= MAX_LOOP_CACHE_BYTES) {
                                storeInCache = true
                                decodeIntoTargetBitmap(
                                    frame = decodedFrame,
                                    targetWidth = targetW,
                                    targetHeight = targetH,
                                    config = config,
                                    reusableDest = null,
                                )
                            } else {
                                if (!isCacheDisabled) {
                                    isCacheDisabled = true
                                    cachedFrames.clear()
                                    cachedBytesTotal = 0L
                                }
                                val slot = streamRingIndex % RING_BUFFER_SIZE
                                streamRingIndex++
                                val existing = streamRing[slot]?.takeIf {
                                    !it.isRecycled && it.width == targetW && it.height == targetH && it.config == config
                                }
                                decodeIntoTargetBitmap(
                                    frame = decodedFrame,
                                    targetWidth = targetW,
                                    targetHeight = targetH,
                                    config = config,
                                    reusableDest = existing,
                                ).also { streamRing[slot] = it }
                            }
                        }

                        decodedCount++
                        if (storeInCache) {
                            cachedFrames += FrameEntry(bitmap, frameDelayMs)
                            cachedBytesTotal += bitmap.allocationByteCount.toLong()
                        }

                        queue.send(ProducedItem.Frame(FrameEntry(bitmap, frameDelayMs)))
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                logcat(LogPriority.ERROR, e) { "Animated decode producer failed" }
                queue.close(e)
            }
        }

        consumerJob = mainScope.launch {
            try {
                var nextDueMs = SystemClock.uptimeMillis() + initialDelay
                while (isActive && isPlaying) {
                    val item = queue.receiveCatching().getOrNull() ?: break
                    when (item) {
                        is ProducedItem.CacheCompleted -> {
                            cachedLoopIndex = 0
                            startCachedLoop()
                            return@launch
                        }
                        is ProducedItem.Frame -> {
                            val now = SystemClock.uptimeMillis()
                            val waitMs = nextDueMs - now
                            if (waitMs > 0L) {
                                delay(waitMs)
                            }
                            if (!isActive || !isPlaying) break
                            val entry = item.entry
                            currentBitmap = entry.bitmap
                            invalidateSelf()

                            val presentedAt = SystemClock.uptimeMillis()
                            nextDueMs = if (presentedAt - nextDueMs > entry.delayMs * MAX_LAG_MULTIPLIER) {
                                presentedAt + entry.delayMs
                            } else {
                                nextDueMs + entry.delayMs
                            }
                        }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                logcat(LogPriority.ERROR, e) { "Animated decode consumer failed" }
                isPlaying = false
            }
        }
    }

    private fun decodeIntoTargetBitmap(
        frame: ImageDecoder.Frame,
        targetWidth: Int,
        targetHeight: Int,
        config: Bitmap.Config,
        reusableDest: Bitmap?,
    ): Bitmap {
        val srcW = frame.width
        val srcH = frame.height
        if (targetWidth == srcW && targetHeight == srcH) {
            val dst = reusableDest ?: createBitmap(srcW, srcH, config)
            frame.image.rewind()
            dst.copyPixelsFromBuffer(frame.image)
            return dst
        }

        val scratch = scratchRawBitmap?.takeIf {
            !it.isRecycled && it.width == srcW && it.height == srcH && it.config == config
        } ?: createBitmap(srcW, srcH, config).also {
            scratchRawBitmap = it
        }
        frame.image.rewind()
        scratch.copyPixelsFromBuffer(frame.image)

        val dst = reusableDest ?: createBitmap(targetWidth, targetHeight, config)
        Canvas(dst).drawBitmap(
            scratch,
            Rect(0, 0, srcW, srcH),
            Rect(0, 0, targetWidth, targetHeight),
            scalePaint,
        )
        return dst
    }

    companion object {
        private const val DEFAULT_FRAME_DELAY_MS = 33
        private const val MIN_FRAME_DELAY_MS = 16
        private const val MAX_ANIMATED_DIMENSION = 2048
        private const val MAX_LOOP_CACHE_BYTES = 16L * 1024 * 1024
        private const val RING_BUFFER_SIZE = 4
        private const val MAX_LAG_MULTIPLIER = 2L

        fun normalizeDelay(durationMs: Int): Int {
            return if (durationMs <= 0) {
                DEFAULT_FRAME_DELAY_MS
            } else {
                durationMs.coerceAtLeast(MIN_FRAME_DELAY_MS)
            }
        }

        fun computeTargetSize(
            srcWidth: Int,
            srcHeight: Int,
            maxWidth: Int,
            maxHeight: Int,
        ): Pair<Int, Int> {
            val capW = maxWidth.coerceIn(1, MAX_ANIMATED_DIMENSION)
            val capH = maxHeight.coerceIn(1, MAX_ANIMATED_DIMENSION)
            if (srcWidth <= capW && srcHeight <= capH) {
                return srcWidth to srcHeight
            }
            val scale = min(capW.toFloat() / srcWidth.toFloat(), capH.toFloat() / srcHeight.toFloat())
                .coerceIn(0.05f, 1f)
            val outW = (srcWidth * scale).roundToInt().coerceAtLeast(1)
            val outH = (srcHeight * scale).roundToInt().coerceAtLeast(1)
            return outW to outH
        }

        fun decodeInitialFrameBitmap(
            frame: ImageDecoder.Frame,
            isHdr: Boolean,
            maxWidth: Int,
            maxHeight: Int,
        ): Bitmap {
            val config = if (isHdr) Bitmap.Config.RGBA_F16 else Bitmap.Config.ARGB_8888
            val (targetW, targetH) = computeTargetSize(frame.width, frame.height, maxWidth, maxHeight)
            val raw = createBitmap(frame.width, frame.height, config).apply {
                frame.image.rewind()
                copyPixelsFromBuffer(frame.image)
            }
            if (targetW == frame.width && targetH == frame.height) {
                return raw
            }
            return Bitmap.createScaledBitmap(raw, targetW, targetH, true).also {
                if (it !== raw) {
                    raw.recycle()
                }
            }
        }
    }
}

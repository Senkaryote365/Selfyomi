package eu.kanade.tachiyomi.data.coil

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.drawable.Animatable
import android.graphics.drawable.Drawable
import android.os.Build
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
 * Animated [Drawable] powered by [ImageDecoder] with adaptive display resolution, opaque RGB_565
 * fast-path textures, hardware-resident short-loop caching, 4-frame lookahead pipelining, and a
 * reusable bitmap ring buffer for high-FPS playback on mobile devices.
 */
class AnimatedDecoderDrawable(
    private val encodedBytes: ByteArray,
    private val isHdr: Boolean,
    private val isOpaque: Boolean,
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
    private val fallbackBitmap = initialBitmap

    private val paint = Paint(Paint.FILTER_BITMAP_FLAG)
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
    private val srcRect = Rect()
    private val dstRect = Rect()

    private var frameChannel: Channel<ProducedItem>? = null
    private var producerJob: Job? = null
    private var consumerJob: Job? = null
    private var cachedLoopIndex = 0
    private var cachedNextDueMs = 0L

    private val initialDelay = normalizeDelay(initialDelayMs)

    init {
        if (!isCacheDisabled) {
            cachedFrames += FrameEntry(toCachedBitmap(initialBitmap), initialDelay)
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
        val candidate = currentBitmap
        val bitmap = if (
            candidate.isRecycled ||
            (!canvas.isHardwareAccelerated && isHardwareBitmap(candidate))
        ) {
            fallbackBitmap
        } else {
            candidate
        }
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
    override fun getOpacity(): Int = if (isOpaque) PixelFormat.OPAQUE else PixelFormat.TRANSLUCENT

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
            cachedFrames += FrameEntry(toCachedBitmap(fallbackBitmap), initialDelay)
            cachedBytesTotal = fallbackBitmap.allocationByteCount.toLong()
        }

        val queue = Channel<ProducedItem>(capacity = PREFETCH_BUFFER_CAPACITY)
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
                        val decodedBitmap = frame.use { decodedFrame ->
                            val (targetW, targetH) = computeTargetSize(
                                srcWidth = decodedFrame.width,
                                srcHeight = decodedFrame.height,
                                maxWidth = maxTargetWidth,
                                maxHeight = maxTargetHeight,
                            )
                            val dstConfig = preferredBitmapConfig(isHdr, isOpaque)
                            val estBytes = targetW.toLong() * targetH.toLong() * bytesPerPixel(dstConfig)
                            if (!isCacheDisabled && cachedBytesTotal + estBytes <= MAX_LOOP_CACHE_BYTES) {
                                storeInCache = true
                                val swBitmap = decodeIntoTargetBitmap(
                                    frame = decodedFrame,
                                    targetWidth = targetW,
                                    targetHeight = targetH,
                                    dstConfig = dstConfig,
                                    reusableDest = null,
                                )
                                toCachedBitmap(swBitmap).also {
                                    if (it !== swBitmap) {
                                        swBitmap.recycle()
                                    }
                                }
                            } else {
                                if (!isCacheDisabled) {
                                    isCacheDisabled = true
                                    cachedFrames.clear()
                                    cachedBytesTotal = 0L
                                }
                                val slot = streamRingIndex % RING_BUFFER_SIZE
                                streamRingIndex++
                                val existing = streamRing[slot]?.takeIf {
                                    !it.isRecycled && it.width == targetW && it.height == targetH &&
                                        it.config == dstConfig
                                }
                                decodeIntoTargetBitmap(
                                    frame = decodedFrame,
                                    targetWidth = targetW,
                                    targetHeight = targetH,
                                    dstConfig = dstConfig,
                                    reusableDest = existing,
                                ).also {
                                    it.prepareToDraw()
                                    streamRing[slot] = it
                                }
                            }
                        }

                        decodedCount++
                        if (storeInCache) {
                            cachedFrames += FrameEntry(decodedBitmap, frameDelayMs)
                            cachedBytesTotal += decodedBitmap.allocationByteCount.toLong()
                        }

                        queue.send(ProducedItem.Frame(FrameEntry(decodedBitmap, frameDelayMs)))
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
                    var item = queue.receiveCatching().getOrNull() ?: break
                    // If buffered frames already exist and playback is running behind, drop stale intermediate frames.
                    var now = SystemClock.uptimeMillis()
                    while (item is ProducedItem.Frame && now > nextDueMs + item.entry.delayMs) {
                        val newer = queue.tryReceive().getOrNull() ?: break
                        nextDueMs += item.entry.delayMs
                        item = newer
                        now = SystemClock.uptimeMillis()
                    }

                    when (item) {
                        is ProducedItem.CacheCompleted -> {
                            cachedLoopIndex = 0
                            startCachedLoop()
                            return@launch
                        }
                        is ProducedItem.Frame -> {
                            val waitMs = nextDueMs - SystemClock.uptimeMillis()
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
        dstConfig: Bitmap.Config,
        reusableDest: Bitmap?,
    ): Bitmap {
        val srcW = frame.width
        val srcH = frame.height
        val srcConfig = if (isHdr) Bitmap.Config.RGBA_F16 else Bitmap.Config.ARGB_8888
        if (dstConfig == srcConfig && targetWidth == srcW && targetHeight == srcH) {
            val dst = reusableDest ?: createBitmap(srcW, srcH, srcConfig)
            frame.image.rewind()
            dst.copyPixelsFromBuffer(frame.image)
            return dst
        }

        val scratch = scratchRawBitmap?.takeIf {
            !it.isRecycled && it.width == srcW && it.height == srcH && it.config == srcConfig
        } ?: createBitmap(srcW, srcH, srcConfig).also {
            scratchRawBitmap = it
        }
        frame.image.rewind()
        scratch.copyPixelsFromBuffer(frame.image)

        val dst = reusableDest ?: createBitmap(targetWidth, targetHeight, dstConfig)
        srcRect.set(0, 0, srcW, srcH)
        dstRect.set(0, 0, targetWidth, targetHeight)
        Canvas(dst).drawBitmap(scratch, srcRect, dstRect, scalePaint)
        return dst
    }

    private fun toCachedBitmap(swBitmap: Bitmap): Bitmap {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val hwCopy = swBitmap.copy(Bitmap.Config.HARDWARE, false)
            if (hwCopy != null) {
                return hwCopy
            }
        }
        swBitmap.prepareToDraw()
        return swBitmap
    }

    private fun isHardwareBitmap(bitmap: Bitmap): Boolean {
        return Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && bitmap.config == Bitmap.Config.HARDWARE
    }

    companion object {
        private const val DEFAULT_FRAME_DELAY_MS = 25
        private const val MIN_FRAME_DELAY_MS = 16
        private const val MAX_ANIMATED_DIMENSION = 1280
        private const val MAX_LOOP_CACHE_BYTES = 48L * 1024 * 1024
        private const val PREFETCH_BUFFER_CAPACITY = 4
        private const val RING_BUFFER_SIZE = PREFETCH_BUFFER_CAPACITY + 2
        private const val MAX_LAG_MULTIPLIER = 2L
        private const val ALPHA_SAMPLE_COUNT = 64

        fun normalizeDelay(durationMs: Int): Int {
            return if (durationMs <= 0) {
                DEFAULT_FRAME_DELAY_MS
            } else {
                durationMs.coerceAtLeast(MIN_FRAME_DELAY_MS)
            }
        }

        fun isFrameOpaque(frame: ImageDecoder.Frame, isHdr: Boolean): Boolean {
            if (isHdr) return false
            val buf = frame.image.duplicate()
            val capacity = buf.capacity()
            if (capacity < 4) return false
            val totalPixels = capacity / 4
            val step = (totalPixels / ALPHA_SAMPLE_COUNT).coerceAtLeast(1)
            var pixelIdx = 0
            while (pixelIdx < totalPixels) {
                val alpha = buf.get(pixelIdx * 4 + 3).toInt() and 0xFF
                if (alpha < 255) return false
                pixelIdx += step
            }
            return (buf.get(capacity - 1).toInt() and 0xFF) == 255
        }

        private fun preferredBitmapConfig(isHdr: Boolean, isOpaque: Boolean): Bitmap.Config {
            return when {
                isHdr -> Bitmap.Config.RGBA_F16
                isOpaque -> Bitmap.Config.RGB_565
                else -> Bitmap.Config.ARGB_8888
            }
        }

        private fun bytesPerPixel(config: Bitmap.Config): Long {
            return when (config) {
                Bitmap.Config.RGB_565 -> 2L
                Bitmap.Config.RGBA_F16 -> 8L
                else -> 4L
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

        fun decodeInitialFrame(
            frame: ImageDecoder.Frame,
            isHdr: Boolean,
            maxWidth: Int,
            maxHeight: Int,
        ): Pair<Bitmap, Boolean> {
            val isOpaque = isFrameOpaque(frame, isHdr)
            val srcConfig = if (isHdr) Bitmap.Config.RGBA_F16 else Bitmap.Config.ARGB_8888
            val dstConfig = preferredBitmapConfig(isHdr, isOpaque)
            val (targetW, targetH) = computeTargetSize(frame.width, frame.height, maxWidth, maxHeight)
            val raw = createBitmap(frame.width, frame.height, srcConfig).apply {
                frame.image.rewind()
                copyPixelsFromBuffer(frame.image)
            }
            if (dstConfig == srcConfig && targetW == frame.width && targetH == frame.height) {
                raw.prepareToDraw()
                return raw to isOpaque
            }
            val dst = createBitmap(targetW, targetH, dstConfig)
            Canvas(dst).drawBitmap(
                raw,
                Rect(0, 0, frame.width, frame.height),
                Rect(0, 0, targetW, targetH),
                Paint(Paint.FILTER_BITMAP_FLAG),
            )
            raw.recycle()
            dst.prepareToDraw()
            return dst to isOpaque
        }
    }
}

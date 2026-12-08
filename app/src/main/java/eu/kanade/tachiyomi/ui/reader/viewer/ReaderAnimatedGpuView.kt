package eu.kanade.tachiyomi.ui.reader.viewer

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.view.Choreographer
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import androidx.core.graphics.createBitmap
import ca.mpreg.imagedecoder.ImageDecoder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import logcat.LogPriority
import okio.BufferedSource
import tachiyomi.core.common.util.system.logcat
import java.io.ByteArrayInputStream
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Skia/RenderThread hardware-accelerated animated page renderer using GPU-resident
 * [Bitmap.Config.HARDWARE] (`AHardwareBuffer`) textures, single-open adaptive decoding,
 * adjacent-page pre-warming, and [Choreographer] VSYNC pacing for 60–120Hz playback without
 * `TextureView` offscreen FBO copy overhead.
 */
@SuppressLint("ViewConstructor")
class ReaderAnimatedGpuView(
    context: Context,
    private val isWebtoon: Boolean,
) : View(context) {

    private data class CachedGpuFrame(
        val bitmap: Bitmap,
        val rawDelayMs: Int,
    )

    private sealed interface ProducedGpuItem {
        data class Frame(
            val bitmap: Bitmap,
            val rawDelayMs: Int,
            val frameIndex: Int,
            val isCached: Boolean,
        ) : ProducedGpuItem

        data class LoopCompleted(val frames: List<CachedGpuFrame>) : ProducedGpuItem
    }

    private val decodeScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val choreographer: Choreographer by lazy(LazyThreadSafetyMode.NONE) {
        Choreographer.getInstance()
    }

    private var encodedBytes: ByteArray? = null
    private var isBound = false
    private var isPlaybackAllowed = false
    private var hasReportedLoaded = false

    @Volatile
    private var bindGeneration = 0

    @Volatile
    private var speedMultiplier = 1f

    @Volatile
    private var min60Fps = true

    @Volatile
    private var activePlaybackSignal: CompletableDeferred<Unit>? = null

    private var imageWidth = 0
    private var imageHeight = 0
    private var zoomScale = 1f
    private var panX = 0f
    private var panY = 0f
    private var transformDirty = true
    private var lastDrawViewW = 0
    private var lastDrawViewH = 0
    private var lastDrawBmpW = 0
    private var lastDrawBmpH = 0

    var onLoaded: (() -> Unit)? = null
    var onFallbackNeeded: (() -> Unit)? = null
    var onViewClicked: (() -> Unit)? = null
    var onScaleChanged: ((Float) -> Unit)? = null

    private val drawPaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val scalePaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val drawMatrix = Matrix()
    private val srcScaleRect = Rect()
    private val dstScaleRect = Rect()

    private var currentBitmap: Bitmap? = null
    private var currentBitmapIsCached = false
    private var fallbackSwBitmap: Bitmap? = null
    private var cachedFrames: List<CachedGpuFrame> = emptyList()
    private var partialPrewarmBitmaps = ArrayList<Bitmap>()
    private val streamingRecycleRing = ArrayDeque<Bitmap>()

    private var isLoopCached = false
    private var cachedIndex = 0
    private var nextFrameDueNanos = 0L
    private var isVsyncScheduled = false

    private var decodeJob: Job? = null
    private var frameChannel: Channel<ProducedGpuItem>? = null

    private var scratchRawBitmap: Bitmap? = null
    private var scratchScaledBitmap: Bitmap? = null

    private val scaleDetector = ScaleGestureDetector(
        context,
        object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(detector: ScaleGestureDetector): Boolean {
                if (isWebtoon) return false
                val newScale = (zoomScale * detector.scaleFactor).coerceIn(1f, MAX_ZOOM_SCALE)
                if (newScale != zoomScale) {
                    zoomScale = newScale
                    clampPan()
                    transformDirty = true
                    invalidate()
                    onScaleChanged?.invoke(newScale)
                }
                return true
            }
        },
    )

    private val gestureDetector = GestureDetector(
        context,
        object : GestureDetector.SimpleOnGestureListener() {
            override fun onDown(e: MotionEvent): Boolean = true

            override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
                onViewClicked?.invoke()
                return true
            }

            override fun onDoubleTap(e: MotionEvent): Boolean {
                if (isWebtoon) return false
                val targetScale = if (zoomScale > 1.05f) 1f else 2f
                zoomScale = targetScale
                if (targetScale == 1f) {
                    panX = 0f
                    panY = 0f
                } else {
                    clampPan()
                }
                transformDirty = true
                invalidate()
                onScaleChanged?.invoke(targetScale)
                return true
            }

            override fun onScroll(
                e1: MotionEvent?,
                e2: MotionEvent,
                distanceX: Float,
                distanceY: Float,
            ): Boolean {
                if (isWebtoon || zoomScale <= 1.01f || width <= 0 || height <= 0) {
                    return false
                }
                val prevX = panX
                val prevY = panY
                panX -= distanceX
                panY -= distanceY
                clampPan()
                transformDirty = true
                invalidate()
                val consumedX = abs(panX - prevX) > 0.5f
                val consumedY = abs(panY - prevY) > 0.5f
                if (!consumedX && !consumedY && abs(distanceX) > abs(distanceY)) {
                    parent?.requestDisallowInterceptTouchEvent(false)
                    return false
                }
                return true
            }
        },
    )

    private val vsyncCallback = Choreographer.FrameCallback { frameTimeNanos ->
        isVsyncScheduled = false
        onVsyncFrame(frameTimeNanos)
    }

    init {
        setWillNotDraw(false)
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        if (isWebtoon) {
            val w = MeasureSpec.getSize(widthMeasureSpec).coerceAtLeast(1)
            val h = if (imageWidth > 0 && imageHeight > 0) {
                (w.toFloat() * imageHeight.toFloat() / imageWidth.toFloat()).roundToInt().coerceAtLeast(1)
            } else {
                MeasureSpec.getSize(heightMeasureSpec).coerceAtLeast(1)
            }
            super.onMeasure(
                MeasureSpec.makeMeasureSpec(w, MeasureSpec.EXACTLY),
                MeasureSpec.makeMeasureSpec(h, MeasureSpec.EXACTLY),
            )
        } else {
            super.onMeasure(widthMeasureSpec, heightMeasureSpec)
        }
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        transformDirty = true
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (isWebtoon) return false
        if (zoomScale > 1.01f || event.pointerCount > 1) {
            parent?.requestDisallowInterceptTouchEvent(true)
        }
        val scaleHandled = scaleDetector.onTouchEvent(event)
        val gestureHandled = gestureDetector.onTouchEvent(event)
        return scaleHandled || gestureHandled || super.onTouchEvent(event)
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        syncPlayback()
    }

    override fun onDetachedFromWindow() {
        stopVsyncOnly()
        super.onDetachedFromWindow()
    }

    override fun onDraw(canvas: Canvas) {
        val candidate = currentBitmap ?: return
        val bmp = if (candidate.isRecycled || (!canvas.isHardwareAccelerated && isHardwareBitmap(candidate))) {
            fallbackSwBitmap?.takeIf { !it.isRecycled } ?: return
        } else {
            candidate
        }
        if (width <= 0 || height <= 0 || bmp.width <= 0 || bmp.height <= 0) return

        if (transformDirty ||
            lastDrawViewW != width ||
            lastDrawViewH != height ||
            lastDrawBmpW != bmp.width ||
            lastDrawBmpH != bmp.height
        ) {
            updateDrawMatrix(width, height, bmp.width, bmp.height)
            transformDirty = false
            lastDrawViewW = width
            lastDrawViewH = height
            lastDrawBmpW = bmp.width
            lastDrawBmpH = bmp.height
        }
        canvas.drawBitmap(bmp, drawMatrix, drawPaint)
    }

    fun applyColorFilter(filter: ColorFilter?) {
        if (drawPaint.colorFilter == filter) return
        drawPaint.colorFilter = filter
        invalidate()
    }

    fun bind(bytes: ByteArray, active: Boolean, speedMultiplier: Float = 1f, min60Fps: Boolean = false) {
        this.min60Fps = min60Fps
        startDecodePipeline(bytes = bytes, source = null, active = active, speedMultiplier = speedMultiplier)
    }

    fun bindSource(source: BufferedSource, active: Boolean, speedMultiplier: Float = 1f, min60Fps: Boolean = false) {
        this.min60Fps = min60Fps
        startDecodePipeline(bytes = null, source = source, active = active, speedMultiplier = speedMultiplier)
    }

    fun setSpeedMultiplier(speed: Float) {
        speedMultiplier = speed.coerceIn(MIN_SPEED_MULTIPLIER, MAX_SPEED_MULTIPLIER)
    }

    fun setPlaybackAllowed(allowed: Boolean) {
        if (isPlaybackAllowed == allowed) return
        isPlaybackAllowed = allowed
        if (allowed) {
            activePlaybackSignal?.complete(Unit)
        }
        syncPlayback()
    }

    fun zoomBy(factor: Float) {
        if (isWebtoon) return
        val newScale = (zoomScale * factor).coerceIn(1f, MAX_ZOOM_SCALE)
        if (newScale != zoomScale) {
            zoomScale = newScale
            clampPan()
            transformDirty = true
            invalidate()
            onScaleChanged?.invoke(newScale)
        }
    }

    fun canPanLeft(): Boolean {
        val maxX = currentMaxPanPxX()
        return !isWebtoon && zoomScale > 1.01f && panX < maxX - 1f
    }

    fun canPanRight(): Boolean {
        val maxX = currentMaxPanPxX()
        return !isWebtoon && zoomScale > 1.01f && panX > -maxX + 1f
    }

    fun panLeft() {
        panX += width * PAN_STEP_FRACTION
        clampPan()
        transformDirty = true
        invalidate()
    }

    fun panRight() {
        panX -= width * PAN_STEP_FRACTION
        clampPan()
        transformDirty = true
        invalidate()
    }

    fun release() {
        bindGeneration++
        isBound = false
        isPlaybackAllowed = false
        hasReportedLoaded = false
        encodedBytes = null
        stopVsyncOnly()

        activePlaybackSignal?.cancel()
        activePlaybackSignal = null
        decodeJob?.cancel()
        decodeJob = null
        val oldChannel = frameChannel
        frameChannel = null

        val staleBitmaps = collectOwnedBitmaps(oldChannel)
        oldChannel?.close()
        cachedFrames = emptyList()
        partialPrewarmBitmaps.clear()
        streamingRecycleRing.clear()
        currentBitmap = null
        currentBitmapIsCached = false
        fallbackSwBitmap = null
        isLoopCached = false
        cachedIndex = 0
        nextFrameDueNanos = 0L
        imageWidth = 0
        imageHeight = 0
        zoomScale = 1f
        panX = 0f
        panY = 0f
        transformDirty = true
        invalidate()

        val scratchToRecycle = listOfNotNull(scratchRawBitmap, scratchScaledBitmap)
        scratchRawBitmap = null
        scratchScaledBitmap = null
        scratchToRecycle.forEach { if (!it.isRecycled) it.recycle() }

        if (staleBitmaps.isNotEmpty()) {
            // Defer GPU HARDWARE bitmap release until queued RenderThread frames have retired.
            mainHandler.postDelayed(
                { staleBitmaps.forEach { if (!it.isRecycled) it.recycle() } },
                RECYCLE_DEFER_MS,
            )
        }
    }

    private fun startDecodePipeline(
        bytes: ByteArray?,
        source: BufferedSource?,
        active: Boolean,
        speedMultiplier: Float,
    ) {
        val safeSpeed = speedMultiplier.coerceIn(MIN_SPEED_MULTIPLIER, MAX_SPEED_MULTIPLIER)
        if (bytes != null && encodedBytes === bytes && isBound) {
            this.speedMultiplier = safeSpeed
            setPlaybackAllowed(active)
            return
        }
        release()
        encodedBytes = bytes
        isBound = true
        isPlaybackAllowed = active
        this.speedMultiplier = safeSpeed
        val generation = bindGeneration

        val signal = CompletableDeferred<Unit>().apply {
            if (active) complete(Unit)
        }
        activePlaybackSignal = signal
        val queue = Channel<ProducedGpuItem>(capacity = PREFETCH_CHANNEL_CAPACITY)
        frameChannel = queue

        val viewportCap = computeViewportCap()
        decodeJob = decodeScope.launch {
            try {
                val resolvedBytes = bytes ?: source?.peek()?.use { it.readByteArray() } ?: return@launch
                if (!isBound || bindGeneration != generation) return@launch
                encodedBytes = resolvedBytes

                // Single-open pipeline: frame 0 displays immediately while the same decoder continues.
                ImageDecoder.open(ByteArrayInputStream(resolvedBytes)).use { decoder ->
                    if (decoder.isHdr) {
                        mainHandler.post {
                            if (isBound && bindGeneration == generation) {
                                onFallbackNeeded?.invoke()
                            }
                        }
                        return@launch
                    }

                    val gifFrames = AnimatedImageRouting.countFramesIfGif(resolvedBytes)
                    val frameCount = max(decoder.pages, gifFrames).coerceAtLeast(1)
                    val preferHardwareCopy = frameCount <= MAX_HARDWARE_COPY_FRAMES
                    val firstDelayMs: Int
                    val firstTargetW: Int
                    val firstTargetH: Int
                    val firstSwCopy: Bitmap
                    val firstGpuBitmap: Bitmap

                    decoder.decodeNext().use { firstFrame ->
                        val (targetW, targetH) = computeAdaptiveTargetSize(
                            srcW = firstFrame.width,
                            srcH = firstFrame.height,
                            maxDim = viewportCap,
                            frameCount = frameCount,
                            maxLoopBytes = MAX_VRAM_CACHE_BYTES,
                        )
                        firstTargetW = targetW
                        firstTargetH = targetH
                        firstDelayMs = firstFrame.duration
                        firstSwCopy = decodeFrameBitmap(firstFrame, targetW, targetH)
                        firstGpuBitmap = toRenderBitmap(firstSwCopy, allowHardware = preferHardwareCopy)
                    }

                    if (!isBound || bindGeneration != generation) {
                        if (!firstSwCopy.isRecycled) firstSwCopy.recycle()
                        if (!firstGpuBitmap.isRecycled) firstGpuBitmap.recycle()
                        return@launch
                    }

                    val loopList = ArrayList<CachedGpuFrame>(frameCount.coerceAtMost(MAX_GPU_HARDWARE_FRAMES))
                    loopList += CachedGpuFrame(firstGpuBitmap, firstDelayMs)
                    var loopBytesTotal = firstTargetW.toLong() * firstTargetH.toLong() * 4L
                    var canCacheLoop = loopBytesTotal <= MAX_VRAM_CACHE_BYTES

                    mainHandler.post {
                        if (!isBound || bindGeneration != generation) {
                            if (!firstSwCopy.isRecycled) firstSwCopy.recycle()
                            if (!firstGpuBitmap.isRecycled) firstGpuBitmap.recycle()
                            return@post
                        }
                        imageWidth = firstTargetW
                        imageHeight = firstTargetH
                        fallbackSwBitmap = firstSwCopy
                        currentBitmap = firstGpuBitmap
                        currentBitmapIsCached = true
                        partialPrewarmBitmaps.add(firstGpuBitmap)
                        transformDirty = true
                        if (isWebtoon) requestLayout()
                        notifyLoadedOnce()
                        invalidate()
                        syncPlayback()
                    }

                    if (frameCount <= 1 && !decoder.hasNext) {
                        return@launch
                    }

                    var decodedAfterFirst = 0
                    var hwBitmapCount = if (isHardwareBitmap(firstGpuBitmap)) 1 else 0
                    while (isActive && isBound && bindGeneration == generation) {
                        if (!isPlaybackAllowed) {
                            val prewarmHitLimit =
                                decodedAfterFirst >= PREWARM_INACTIVE_FRAMES ||
                                    loopBytesTotal >= PREWARM_VRAM_BYTES
                            if (prewarmHitLimit) {
                                signal.await()
                            }
                        }
                        if (!isBound || bindGeneration != generation) break
                        if (!decoder.hasNext) {
                            decoder.rewind()
                        }

                        val frame = decoder.decodeNext()
                        val frameIndex = frame.index
                        if (frameIndex == 0 && decodedAfterFirst == 0) {
                            frame.close()
                            return@launch
                        }
                        if (decodedAfterFirst > 0 && frameIndex == 0 && canCacheLoop && loopList.size > 1) {
                            frame.close()
                            queue.send(ProducedGpuItem.LoopCompleted(loopList.toList()))
                            return@launch
                        }

                        val frameDelayMs: Int
                        val frameBitmap: Bitmap
                        val keepInCache: Boolean
                        frame.use { decoded ->
                            frameDelayMs = decoded.duration
                            val frameBytes = firstTargetW.toLong() * firstTargetH.toLong() * 4L
                            if (canCacheLoop &&
                                loopBytesTotal + frameBytes <= MAX_VRAM_CACHE_BYTES &&
                                loopList.size < MAX_CACHE_FRAME_COUNT
                            ) {
                                keepInCache = true
                                loopBytesTotal += frameBytes
                            } else {
                                keepInCache = false
                                if (canCacheLoop) {
                                    canCacheLoop = false
                                }
                            }
                            val allowHw = if (keepInCache) {
                                preferHardwareCopy && hwBitmapCount < MAX_GPU_HARDWARE_FRAMES
                            } else {
                                false
                            }
                            frameBitmap = if (allowHw) {
                                val preparedSw = decodeIntoScratchSw(decoded, firstTargetW, firstTargetH)
                                toGpuBitmap(preparedSw, allowHardware = true)
                            } else {
                                // Single-copy decode directly into target immutable bitmap without Binder IPC.
                                decodeFrameBitmap(decoded, firstTargetW, firstTargetH).apply {
                                    prepareToDraw()
                                }
                            }
                            if (keepInCache && isHardwareBitmap(frameBitmap)) {
                                hwBitmapCount++
                            }
                        }

                        decodedAfterFirst++
                        if (keepInCache) {
                            loopList += CachedGpuFrame(frameBitmap, frameDelayMs)
                        }
                        queue.send(
                            ProducedGpuItem.Frame(
                                bitmap = frameBitmap,
                                rawDelayMs = frameDelayMs,
                                frameIndex = frameIndex,
                                isCached = keepInCache,
                            ),
                        )
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                logcat(LogPriority.ERROR, e) { "Skia GPU animated decode failed, falling back" }
                mainHandler.post {
                    if (isBound && bindGeneration == generation) {
                        onFallbackNeeded?.invoke()
                    }
                }
            }
        }
    }

    private fun decodeFrameBitmap(
        frame: ImageDecoder.Frame,
        targetWidth: Int,
        targetHeight: Int,
    ): Bitmap {
        if (targetWidth == frame.width && targetHeight == frame.height) {
            return createBitmap(targetWidth, targetHeight, Bitmap.Config.ARGB_8888).apply {
                val src = frame.image.duplicate()
                src.rewind()
                copyPixelsFromBuffer(src)
            }
        }
        val raw = scratchRawBitmap?.takeIf {
            !it.isRecycled && it.width == frame.width && it.height == frame.height
        } ?: createBitmap(frame.width, frame.height, Bitmap.Config.ARGB_8888).also {
            scratchRawBitmap?.recycle()
            scratchRawBitmap = it
        }
        val src = frame.image.duplicate()
        src.rewind()
        raw.copyPixelsFromBuffer(src)

        val out = createBitmap(targetWidth, targetHeight, Bitmap.Config.ARGB_8888)
        srcScaleRect.set(0, 0, frame.width, frame.height)
        dstScaleRect.set(0, 0, targetWidth, targetHeight)
        Canvas(out).drawBitmap(raw, srcScaleRect, dstScaleRect, scalePaint)
        return out
    }

    private fun decodeIntoScratchSw(
        frame: ImageDecoder.Frame,
        targetWidth: Int,
        targetHeight: Int,
    ): Bitmap {
        val raw = scratchRawBitmap?.takeIf {
            !it.isRecycled && it.width == frame.width && it.height == frame.height
        } ?: createBitmap(frame.width, frame.height, Bitmap.Config.ARGB_8888).also {
            scratchRawBitmap?.recycle()
            scratchRawBitmap = it
        }
        val src = frame.image.duplicate()
        src.rewind()
        raw.copyPixelsFromBuffer(src)

        if (targetWidth == frame.width && targetHeight == frame.height) {
            return raw
        }

        val scaled = scratchScaledBitmap?.takeIf {
            !it.isRecycled && it.width == targetWidth && it.height == targetHeight
        } ?: createBitmap(targetWidth, targetHeight, Bitmap.Config.ARGB_8888).also {
            scratchScaledBitmap?.recycle()
            scratchScaledBitmap = it
        }
        srcScaleRect.set(0, 0, frame.width, frame.height)
        dstScaleRect.set(0, 0, targetWidth, targetHeight)
        Canvas(scaled).drawBitmap(raw, srcScaleRect, dstScaleRect, scalePaint)
        return scaled
    }

    private fun toRenderBitmap(swBitmap: Bitmap, allowHardware: Boolean): Bitmap {
        if (allowHardware) {
            val hwCopy = swBitmap.copy(Bitmap.Config.HARDWARE, false)
            if (hwCopy != null) {
                return hwCopy
            }
        }
        swBitmap.prepareToDraw()
        return swBitmap
    }

    private fun toGpuBitmap(swBitmap: Bitmap, allowHardware: Boolean): Bitmap {
        if (allowHardware) {
            val hwCopy = swBitmap.copy(Bitmap.Config.HARDWARE, false)
            if (hwCopy != null) {
                return hwCopy
            }
        }
        return swBitmap.copy(Bitmap.Config.ARGB_8888, false).apply {
            prepareToDraw()
        }
    }

    private fun syncPlayback() {
        val shouldPlay = isBound && isPlaybackAllowed && isAttachedToWindow && currentBitmap != null
        if (shouldPlay) {
            scheduleVsync()
        } else {
            stopVsyncOnly()
        }
    }

    private fun scheduleVsync() {
        if (!isVsyncScheduled && isBound && isPlaybackAllowed && isAttachedToWindow) {
            isVsyncScheduled = true
            choreographer.postFrameCallback(vsyncCallback)
        }
    }

    private fun stopVsyncOnly() {
        if (isVsyncScheduled) {
            choreographer.removeFrameCallback(vsyncCallback)
            isVsyncScheduled = false
        }
    }

    private fun frameDelayNs(rawDelayMs: Int): Long {
        return normalizeDelayMs(rawDelayMs, speedMultiplier, min60Fps) * 1_000_000L
    }

    private fun onVsyncFrame(frameTimeNanos: Long) {
        if (!isBound || !isPlaybackAllowed || !isAttachedToWindow) return

        var frameChanged = false
        if (nextFrameDueNanos == 0L) {
            val initialRawDelay = cachedFrames.firstOrNull()?.rawDelayMs ?: DEFAULT_FRAME_DELAY_MS
            nextFrameDueNanos = frameTimeNanos + frameDelayNs(initialRawDelay)
        }

        if (isLoopCached && cachedFrames.isNotEmpty()) {
            var steps = 0
            while (frameTimeNanos >= nextFrameDueNanos && steps < MAX_CATCHUP_STEPS) {
                cachedIndex = (cachedIndex + 1) % cachedFrames.size
                val entry = cachedFrames[cachedIndex]
                currentBitmap = entry.bitmap
                nextFrameDueNanos += frameDelayNs(entry.rawDelayMs)
                frameChanged = true
                steps++
            }
            val currentDelay = frameDelayNs(cachedFrames[cachedIndex].rawDelayMs)
            if (frameTimeNanos - nextFrameDueNanos > currentDelay * 3L) {
                nextFrameDueNanos = frameTimeNanos + currentDelay
            }
        } else if (frameTimeNanos >= nextFrameDueNanos) {
            var steps = 0
            while (frameTimeNanos >= nextFrameDueNanos && steps < MAX_CATCHUP_STEPS) {
                val item = frameChannel?.tryReceive()?.getOrNull() ?: break
                when (item) {
                    is ProducedGpuItem.LoopCompleted -> {
                        applyCompletedLoop(item.frames, frameTimeNanos)
                        frameChanged = true
                        steps = MAX_CATCHUP_STEPS
                    }
                    is ProducedGpuItem.Frame -> {
                        val previous = currentBitmap
                        if (previous != null && !currentBitmapIsCached) {
                            deferStreamingRecycle(previous)
                        }
                        if (item.isCached) {
                            partialPrewarmBitmaps.add(item.bitmap)
                        }
                        currentBitmap = item.bitmap
                        currentBitmapIsCached = item.isCached
                        nextFrameDueNanos += frameDelayNs(item.rawDelayMs)
                        frameChanged = true
                        steps++
                    }
                }
            }
            val delayNs = frameDelayNs(DEFAULT_FRAME_DELAY_MS)
            if (frameTimeNanos - nextFrameDueNanos > delayNs * 4L) {
                nextFrameDueNanos = frameTimeNanos + delayNs
            }
        }

        if (frameChanged) {
            invalidate()
        }
        scheduleVsync()
    }

    private fun applyCompletedLoop(frames: List<CachedGpuFrame>, frameTimeNanos: Long) {
        cachedFrames = frames
        isLoopCached = frames.size > 1
        partialPrewarmBitmaps.clear()
        // Drain any leftover Frame notices that are already stored inside `frames`.
        while (true) {
            val leftover = frameChannel?.tryReceive()?.getOrNull() ?: break
            if (leftover is ProducedGpuItem.Frame && !leftover.isCached) {
                deferStreamingRecycle(leftover.bitmap)
            }
        }
        if (frames.isNotEmpty()) {
            cachedIndex = 0
            currentBitmap = frames[0].bitmap
            currentBitmapIsCached = true
            nextFrameDueNanos = frameTimeNanos + frameDelayNs(frames[0].rawDelayMs)
        }
    }

    private fun isCachedBitmap(bitmap: Bitmap): Boolean {
        if (bitmap === fallbackSwBitmap) return true
        return partialPrewarmBitmaps.any { it === bitmap } || cachedFrames.any { it.bitmap === bitmap }
    }

    private fun deferStreamingRecycle(bitmap: Bitmap) {
        if (bitmap.isRecycled || isCachedBitmap(bitmap)) return
        streamingRecycleRing.addLast(bitmap)
        while (streamingRecycleRing.size > MAX_STREAMING_RING_SIZE) {
            val oldest = streamingRecycleRing.removeFirst()
            if (oldest !== currentBitmap && !oldest.isRecycled) {
                oldest.recycle()
            }
        }
    }

    private fun collectOwnedBitmaps(channel: Channel<ProducedGpuItem>?): List<Bitmap> {
        val unique = LinkedHashMap<Int, Bitmap>()
        fallbackSwBitmap?.let { unique[System.identityHashCode(it)] = it }
        currentBitmap?.let { unique[System.identityHashCode(it)] = it }
        cachedFrames.forEach { unique[System.identityHashCode(it.bitmap)] = it.bitmap }
        partialPrewarmBitmaps.forEach { unique[System.identityHashCode(it)] = it }
        streamingRecycleRing.forEach { unique[System.identityHashCode(it)] = it }
        while (channel != null) {
            val item = channel.tryReceive().getOrNull() ?: break
            when (item) {
                is ProducedGpuItem.Frame -> unique[System.identityHashCode(item.bitmap)] = item.bitmap
                is ProducedGpuItem.LoopCompleted -> item.frames.forEach {
                    unique[System.identityHashCode(it.bitmap)] = it.bitmap
                }
            }
        }
        return unique.values.toList()
    }

    private fun updateDrawMatrix(viewW: Int, viewH: Int, bmpW: Int, bmpH: Int) {
        val baseScale = min(viewW.toFloat() / bmpW.toFloat(), viewH.toFloat() / bmpH.toFloat())
        val effectiveScale = baseScale * zoomScale
        drawMatrix.reset()
        drawMatrix.postTranslate(-bmpW / 2f, -bmpH / 2f)
        drawMatrix.postScale(effectiveScale, effectiveScale)
        drawMatrix.postTranslate(viewW / 2f + panX, viewH / 2f + panY)
    }

    private fun currentMaxPanPxX(): Float {
        if (width <= 0 || height <= 0 || imageWidth <= 0 || imageHeight <= 0) return 0f
        val baseScale = min(width.toFloat() / imageWidth.toFloat(), height.toFloat() / imageHeight.toFloat())
        val scaledW = imageWidth * baseScale * zoomScale
        return ((scaledW - width) / 2f).coerceAtLeast(0f)
    }

    private fun clampPan() {
        if (width <= 0 || height <= 0 || imageWidth <= 0 || imageHeight <= 0) return
        val baseScale = min(width.toFloat() / imageWidth.toFloat(), height.toFloat() / imageHeight.toFloat())
        val scaledW = imageWidth * baseScale * zoomScale
        val scaledH = imageHeight * baseScale * zoomScale
        val maxX = ((scaledW - width) / 2f).coerceAtLeast(0f)
        val maxY = ((scaledH - height) / 2f).coerceAtLeast(0f)
        panX = panX.coerceIn(-maxX, maxX)
        panY = panY.coerceIn(-maxY, maxY)
    }

    private fun computeViewportCap(): Int {
        val dm = resources.displayMetrics
        return if (isWebtoon) {
            dm.widthPixels.coerceIn(720, MAX_TEXTURE_SIZE_CAP)
        } else {
            max(dm.widthPixels, dm.heightPixels).coerceIn(1080, MAX_TEXTURE_SIZE_CAP)
        }
    }

    private fun isHardwareBitmap(bitmap: Bitmap): Boolean {
        return bitmap.config == Bitmap.Config.HARDWARE
    }

    private fun notifyLoadedOnce() {
        if (!hasReportedLoaded) {
            hasReportedLoaded = true
            onLoaded?.invoke()
        }
    }

    companion object {
        private const val MIN_FRAME_DELAY_MS = 8
        private const val MIN_BOOSTED_FRAME_DELAY_MS = 2
        private const val DEFAULT_FRAME_DELAY_MS = 16
        private const val MAX_TEXTURE_SIZE_CAP = 2048
        private const val MAX_VRAM_CACHE_BYTES = 224L * 1024 * 1024
        private const val PREWARM_VRAM_BYTES = 48L * 1024 * 1024
        private const val PREWARM_INACTIVE_FRAMES = 10
        private const val PREFETCH_CHANNEL_CAPACITY = 12
        private const val MAX_CATCHUP_STEPS = 16
        private const val MAX_HARDWARE_COPY_FRAMES = 24
        private const val MAX_GPU_HARDWARE_FRAMES = 24
        private const val MAX_CACHE_FRAME_COUNT = 200
        private const val MAX_STREAMING_RING_SIZE = 6
        private const val MIN_ADAPTIVE_SHORT_SIDE = 720
        private const val MIN_LONG_LOOP_SHORT_SIDE = 420
        private const val RECYCLE_DEFER_MS = 120L
        private const val MIN_SPEED_MULTIPLIER = 0.25f
        private const val MAX_SPEED_MULTIPLIER = 8f
        private const val MAX_ZOOM_SCALE = 5F
        private const val PAN_STEP_FRACTION = 0.25F

        fun normalizeDelayMs(durationMs: Int, speedMultiplier: Float = 1f, min60Fps: Boolean = false): Int {
            val rawBaseMs = if (durationMs <= 0) DEFAULT_FRAME_DELAY_MS else durationMs
            val baseMs = if (min60Fps) rawBaseMs.coerceAtMost(DEFAULT_FRAME_DELAY_MS) else rawBaseMs
            val safeSpeed = speedMultiplier.coerceIn(MIN_SPEED_MULTIPLIER, MAX_SPEED_MULTIPLIER)
            val scaledMs = (baseMs / safeSpeed).roundToInt()
            val minDelay = if (safeSpeed > 1.01f) MIN_BOOSTED_FRAME_DELAY_MS else MIN_FRAME_DELAY_MS
            return scaledMs.coerceAtLeast(minDelay)
        }

        fun computeTargetSize(srcW: Int, srcH: Int, maxDim: Int): Pair<Int, Int> {
            val cap = maxDim.coerceAtLeast(512)
            if (srcW <= cap && srcH <= cap) {
                return srcW to srcH
            }
            val scale = min(cap.toFloat() / srcW.toFloat(), cap.toFloat() / srcH.toFloat())
                .coerceIn(0.05f, 1f)
            return (srcW * scale).roundToInt().coerceAtLeast(1) to
                (srcH * scale).roundToInt().coerceAtLeast(1)
        }

        fun computeAdaptiveTargetSize(
            srcW: Int,
            srcH: Int,
            maxDim: Int,
            frameCount: Int,
            maxLoopBytes: Long = MAX_VRAM_CACHE_BYTES,
        ): Pair<Int, Int> {
            val (baseW, baseH) = computeTargetSize(srcW, srcH, maxDim)
            if (frameCount <= 1 || maxLoopBytes <= 0L) {
                return baseW to baseH
            }
            val loopBytes = baseW.toLong() * baseH.toLong() * 4L * frameCount.toLong()
            if (loopBytes <= maxLoopBytes) {
                return baseW to baseH
            }
            val fitScale = sqrt(maxLoopBytes.toDouble() / loopBytes.toDouble()).toFloat()
            val shortSide = min(baseW, baseH).coerceAtLeast(1)
            val floorPx = if (frameCount > 60) MIN_LONG_LOOP_SHORT_SIDE else MIN_ADAPTIVE_SHORT_SIDE
            val minAllowedScale = (floorPx.toFloat() / shortSide.toFloat()).coerceIn(0.32f, 1f)
            val effectiveScale = max(fitScale, minAllowedScale).coerceIn(0.32f, 1f)
            return (baseW * effectiveScale).roundToInt().coerceAtLeast(1) to
                (baseH * effectiveScale).roundToInt().coerceAtLeast(1)
        }
    }
}

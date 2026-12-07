package eu.kanade.tachiyomi.ui.reader.viewer

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.SurfaceTexture
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLSurface
import android.opengl.GLES20
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.view.Choreographer
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.TextureView
import androidx.core.graphics.createBitmap
import ca.mpreg.imagedecoder.ImageDecoder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import logcat.LogPriority
import okio.BufferedSource
import tachiyomi.core.common.util.system.logcat
import java.io.ByteArrayInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.concurrent.ConcurrentLinkedQueue
import kotlin.math.abs
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Hardware-accelerated OpenGL ES animated page renderer using [TextureView], native RGBA GPU
 * textures, and dedicated render-thread [Choreographer] VSYNC callbacks for 120Hz+ true-color
 * playback without Compose/View hierarchy redraw overhead.
 */
@SuppressLint("ViewConstructor")
class ReaderAnimatedGpuView(
    context: Context,
    private val isWebtoon: Boolean,
) : TextureView(context) {

    private data class PixelPacket(
        val buffer: ByteBuffer,
        val width: Int,
        val height: Int,
        val rawDelayMs: Int,
        val frameIndex: Int,
        val isPoolBuffer: Boolean,
    )

    private sealed interface ProducedGpuItem {
        data class Frame(val packet: PixelPacket) : ProducedGpuItem
        data object CacheCompleted : ProducedGpuItem
    }

    private data class CachedGpuTexture(
        val textureId: Int,
        val rawDelayMs: Int,
    )

    private var mainScope = MainScope()
    private val decodeScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mainHandler = Handler(Looper.getMainLooper())

    private var encodedBytes: ByteArray? = null
    private var isBound = false
    private var isPlaybackAllowed = false
    private var hasReportedLoaded = false

    private var imageWidth = 0
    private var imageHeight = 0
    private var firstFrameRawDelayMs = DEFAULT_FRAME_DELAY_MS

    @Volatile
    private var speedMultiplier = 1f

    @Volatile
    private var min60Fps = true

    @Volatile
    private var bindGeneration = 0

    @Volatile
    private var zoomScale = 1f

    @Volatile
    private var panX = 0f

    @Volatile
    private var panY = 0f

    @Volatile
    private var transformDirty = true

    var onLoaded: (() -> Unit)? = null
    var onFallbackNeeded: (() -> Unit)? = null
    var onViewClicked: (() -> Unit)? = null
    var onScaleChanged: ((Float) -> Unit)? = null

    private var glThread: HandlerThread? = null
    private var glHandler: Handler? = null
    private var choreographer: Choreographer? = null
    private var isVsyncScheduled = false

    private var eglDisplay: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var eglContext: EGLContext = EGL14.EGL_NO_CONTEXT
    private var eglSurface: EGLSurface = EGL14.EGL_NO_SURFACE
    private var glProgram = 0
    private var aPositionLoc = -1
    private var aTexCoordLoc = -1
    private var uMatrixLoc = -1
    private var uTextureLoc = -1
    private var maxGpuTextureSize = MAX_TEXTURE_SIZE_CAP

    private var surfaceWidth = 0
    private var surfaceHeight = 0

    private val cachedTextures = ArrayList<CachedGpuTexture>()
    private var cachedVramBytes = 0L
    private var isVramCacheComplete = false
    private var isVramCacheDisabled = false
    private var cachedTexIndex = 0
    private var streamingTextureId = 0
    private var streamingTexWidth = 0
    private var streamingTexHeight = 0
    private var nextFrameDueNanos = 0L
    private var hasRenderedFirstFrame = false

    private var initialDecodeJob: Job? = null
    private var decodeJob: Job? = null
    private var frameChannel: Channel<ProducedGpuItem>? = null

    @Volatile
    private var pendingInitialPacket: PixelPacket? = null

    private val reusableBufferPool = ConcurrentLinkedQueue<ByteBuffer>()
    private val matrix = FloatArray(16)
    private var scratchDownscaleBitmap: Bitmap? = null
    private var scratchRawBitmap: Bitmap? = null

    private val quadVertices: FloatBuffer = ByteBuffer
        .allocateDirect(QUAD_COORDS.size * 4)
        .order(ByteOrder.nativeOrder())
        .asFloatBuffer()
        .apply {
            put(QUAD_COORDS)
            position(0)
        }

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
                    requestRenderOnGlThread()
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
                requestRenderOnGlThread()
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
                panX -= (2f * distanceX) / width.toFloat()
                panY += (2f * distanceY) / height.toFloat()
                clampPan()
                transformDirty = true
                requestRenderOnGlThread()
                val consumedX = abs(panX - prevX) > 1e-4f
                val consumedY = abs(panY - prevY) > 1e-4f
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
        onGlVsyncFrame(frameTimeNanos)
    }

    private val surfaceListener = object : SurfaceTextureListener {
        override fun onSurfaceTextureAvailable(surfaceTexture: SurfaceTexture, w: Int, h: Int) {
            surfaceWidth = w
            surfaceHeight = h
            startGlThreadAndInit(surfaceTexture, w, h)
        }

        override fun onSurfaceTextureSizeChanged(surfaceTexture: SurfaceTexture, w: Int, h: Int) {
            surfaceWidth = w
            surfaceHeight = h
            glHandler?.post {
                if (eglSurface !== EGL14.EGL_NO_SURFACE) {
                    GLES20.glViewport(0, 0, w, h)
                    transformDirty = true
                    drawCurrentTexture()
                }
            }
        }

        override fun onSurfaceTextureDestroyed(surfaceTexture: SurfaceTexture): Boolean {
            shutdownGlAndRender()
            return true
        }

        override fun onSurfaceTextureUpdated(surfaceTexture: SurfaceTexture) = Unit
    }

    init {
        isOpaque = false
        surfaceTextureListener = surfaceListener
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
        if (!mainScope.isActive) {
            mainScope = MainScope()
        }
        syncPlayback()
    }

    override fun onDetachedFromWindow() {
        stopPlaybackOnly()
        super.onDetachedFromWindow()
    }

    fun applyColorFilter(filter: ColorFilter?) {
        setLayerType(
            if (filter == null) LAYER_TYPE_NONE else LAYER_TYPE_HARDWARE,
            filter?.let { Paint().apply { colorFilter = it } },
        )
    }

    fun bind(bytes: ByteArray, active: Boolean, speedMultiplier: Float = 1f, min60Fps: Boolean = false) {
        this.min60Fps = min60Fps
        startInitialBind(bytes = bytes, source = null, active = active, speedMultiplier = speedMultiplier)
    }

    fun bindSource(source: BufferedSource, active: Boolean, speedMultiplier: Float = 1f, min60Fps: Boolean = false) {
        this.min60Fps = min60Fps
        startInitialBind(bytes = null, source = source, active = active, speedMultiplier = speedMultiplier)
    }

    fun setSpeedMultiplier(speed: Float) {
        speedMultiplier = speed.coerceIn(MIN_SPEED_MULTIPLIER, MAX_SPEED_MULTIPLIER)
    }

    private fun startInitialBind(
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
        zoomScale = 1f
        panX = 0f
        panY = 0f
        transformDirty = true

        initialDecodeJob = decodeScope.launch {
            try {
                val resolvedBytes = bytes ?: source?.peek()?.use { it.readByteArray() } ?: return@launch
                if (!isBound || bindGeneration != generation) return@launch
                encodedBytes = resolvedBytes
                ImageDecoder.open(ByteArrayInputStream(resolvedBytes)).use { dec ->
                    if (dec.isHdr) {
                        mainHandler.post {
                            if (isBound && bindGeneration == generation) {
                                onFallbackNeeded?.invoke()
                            }
                        }
                        return@launch
                    }
                    dec.decodeNext().use { firstFrame ->
                        val (targetW, targetH) = computeTargetSize(
                            srcW = firstFrame.width,
                            srcH = firstFrame.height,
                            maxDim = maxGpuTextureSize,
                        )
                        val packet = extractFramePacket(
                            frame = firstFrame,
                            targetWidth = targetW,
                            targetHeight = targetH,
                            frameIndex = 0,
                            usePool = false,
                        )
                        imageWidth = targetW
                        imageHeight = targetH
                        firstFrameRawDelayMs = packet.rawDelayMs
                        mainHandler.post {
                            if (!isBound || bindGeneration != generation) return@post
                            if (isWebtoon) requestLayout()
                            notifyLoadedOnce()
                            val handler = glHandler
                            if (handler != null) {
                                handler.post {
                                    uploadInitialTexture(packet)
                                    syncPlaybackOnGl()
                                }
                            } else {
                                pendingInitialPacket = packet
                            }
                        }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                logcat(LogPriority.ERROR, e) { "GPU animated initial decode failed, falling back" }
                mainHandler.post {
                    if (isBound && bindGeneration == generation) {
                        onFallbackNeeded?.invoke()
                    }
                }
            }
        }
    }

    fun setPlaybackAllowed(allowed: Boolean) {
        if (isPlaybackAllowed == allowed) return
        isPlaybackAllowed = allowed
        syncPlayback()
    }

    fun zoomBy(factor: Float) {
        if (isWebtoon) return
        val newScale = (zoomScale * factor).coerceIn(1f, MAX_ZOOM_SCALE)
        if (newScale != zoomScale) {
            zoomScale = newScale
            clampPan()
            transformDirty = true
            requestRenderOnGlThread()
            onScaleChanged?.invoke(newScale)
        }
    }

    fun canPanLeft(): Boolean {
        val maxX = currentMaxPanX()
        return !isWebtoon && zoomScale > 1.01f && panX < maxX - 0.01f
    }

    fun canPanRight(): Boolean {
        val maxX = currentMaxPanX()
        return !isWebtoon && zoomScale > 1.01f && panX > -maxX + 0.01f
    }

    fun panLeft() {
        panX += PAN_STEP_NDC
        clampPan()
        transformDirty = true
        requestRenderOnGlThread()
    }

    fun panRight() {
        panX -= PAN_STEP_NDC
        clampPan()
        transformDirty = true
        requestRenderOnGlThread()
    }

    fun release() {
        bindGeneration++
        isBound = false
        isPlaybackAllowed = false
        initialDecodeJob?.cancel()
        initialDecodeJob = null
        encodedBytes = null
        hasReportedLoaded = false
        pendingInitialPacket = null
        stopPlaybackOnly()
        shutdownGlAndRender()
        reusableBufferPool.clear()
        scratchDownscaleBitmap?.recycle()
        scratchDownscaleBitmap = null
        scratchRawBitmap?.recycle()
        scratchRawBitmap = null
    }

    private fun syncPlayback() {
        val shouldPlay = isBound && isPlaybackAllowed && isAttachedToWindow && surfaceTexture != null
        if (shouldPlay) {
            glHandler?.post { syncPlaybackOnGl() }
        } else {
            stopPlaybackOnly()
        }
    }

    private fun syncPlaybackOnGl() {
        if (!isBound || !isPlaybackAllowed || !isAttachedToWindow || eglSurface === EGL14.EGL_NO_SURFACE) return
        if (isVramCacheComplete && cachedTextures.isNotEmpty()) {
            scheduleVsyncOnGl()
            return
        }
        if (!isVramCacheDisabled && cachedTextures.size > 1 && decodeJob?.isActive != true) {
            // Interrupted mid-loop before all frames were cached; drop partial frames 1..k cleanly.
            val staleIds = IntArray(cachedTextures.size - 1) { cachedTextures[it + 1].textureId }
            GLES20.glDeleteTextures(staleIds.size, staleIds, 0)
            while (cachedTextures.size > 1) {
                cachedTextures.removeAt(cachedTextures.lastIndex)
            }
            cachedVramBytes = imageWidth.toLong() * imageHeight.toLong() * 4L
            cachedTexIndex = 0
            nextFrameDueNanos = 0L
        }
        startStreamingDecoderIfNeeded()
        scheduleVsyncOnGl()
    }

    private fun stopPlaybackOnly() {
        glHandler?.post {
            choreographer?.removeFrameCallback(vsyncCallback)
            isVsyncScheduled = false
        }
        decodeJob?.cancel()
        decodeJob = null
        frameChannel?.close()
        frameChannel = null
    }

    private fun startStreamingDecoderIfNeeded() {
        val bytes = encodedBytes ?: return
        if (decodeJob?.isActive == true) return

        val queue = Channel<ProducedGpuItem>(capacity = PREFETCH_CAPACITY)
        frameChannel = queue
        decodeJob = decodeScope.launch {
            try {
                ImageDecoder.open(ByteArrayInputStream(bytes)).use { decoder ->
                    // Frame 0 is already uploaded on the GPU; start cleanly from frame 1.
                    if (decoder.hasNext) {
                        decoder.decodeNext().close()
                    }
                    var expectedVramBytes = imageWidth.toLong() * imageHeight.toLong() * 4L
                    var canCacheWholeLoop = expectedVramBytes in 1L..MAX_VRAM_CACHE_BYTES
                    var decodedCount = 0
                    while (isActive && isPlaybackAllowed && isBound) {
                        if (!decoder.hasNext) {
                            decoder.rewind()
                        }
                        val frame = decoder.decodeNext()
                        val frameIndex = frame.index
                        if (frameIndex == 0 && decodedCount == 0) {
                            // Single-frame image; frame 0 is already displayed cleanly.
                            frame.close()
                            return@launch
                        }
                        if (decodedCount > 0 && frameIndex == 0 && canCacheWholeLoop) {
                            frame.close()
                            queue.send(ProducedGpuItem.CacheCompleted)
                            return@launch
                        }
                        val packet = frame.use { decoded ->
                            val (targetW, targetH) = computeTargetSize(
                                srcW = decoded.width,
                                srcH = decoded.height,
                                maxDim = maxGpuTextureSize,
                            )
                            if (canCacheWholeLoop) {
                                expectedVramBytes += targetW.toLong() * targetH.toLong() * 4L
                                if (expectedVramBytes > MAX_VRAM_CACHE_BYTES) {
                                    canCacheWholeLoop = false
                                }
                            }
                            extractFramePacket(
                                frame = decoded,
                                targetWidth = targetW,
                                targetHeight = targetH,
                                frameIndex = frameIndex,
                                usePool = true,
                            )
                        }
                        decodedCount++
                        queue.send(ProducedGpuItem.Frame(packet))
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                logcat(LogPriority.ERROR, e) { "GPU decode producer stopped" }
                queue.close(e)
            }
        }
    }

    private fun extractFramePacket(
        frame: ImageDecoder.Frame,
        targetWidth: Int,
        targetHeight: Int,
        frameIndex: Int,
        usePool: Boolean,
    ): PixelPacket {
        val byteCount = targetWidth * targetHeight * 4
        val buf = if (usePool) {
            pollPoolBuffer(byteCount)
        } else {
            ByteBuffer.allocateDirect(byteCount).order(ByteOrder.nativeOrder())
        }
        if (targetWidth == frame.width && targetHeight == frame.height) {
            val src = frame.image.duplicate()
            src.rewind()
            buf.clear()
            buf.put(src)
            buf.flip()
        } else {
            val raw = scratchRawBitmap?.takeIf {
                !it.isRecycled && it.width == frame.width && it.height == frame.height
            } ?: createBitmap(frame.width, frame.height, Bitmap.Config.ARGB_8888).also {
                scratchRawBitmap = it
            }
            frame.image.rewind()
            raw.copyPixelsFromBuffer(frame.image)
            val scaled = scratchDownscaleBitmap?.takeIf {
                !it.isRecycled && it.width == targetWidth && it.height == targetHeight
            } ?: createBitmap(targetWidth, targetHeight, Bitmap.Config.ARGB_8888).also {
                scratchDownscaleBitmap = it
            }
            Canvas(scaled).drawBitmap(
                raw,
                Rect(0, 0, frame.width, frame.height),
                Rect(0, 0, targetWidth, targetHeight),
                Paint(Paint.FILTER_BITMAP_FLAG),
            )
            buf.clear()
            scaled.copyPixelsToBuffer(buf)
            buf.flip()
        }
        return PixelPacket(
            buffer = buf,
            width = targetWidth,
            height = targetHeight,
            rawDelayMs = frame.duration,
            frameIndex = frameIndex,
            isPoolBuffer = usePool,
        )
    }

    private fun pollPoolBuffer(requiredBytes: Int): ByteBuffer {
        while (true) {
            val pooled = reusableBufferPool.poll() ?: break
            if (pooled.capacity() >= requiredBytes) {
                pooled.clear()
                return pooled
            }
        }
        return ByteBuffer.allocateDirect(requiredBytes).order(ByteOrder.nativeOrder())
    }

    private fun returnPoolBuffer(packet: PixelPacket) {
        if (packet.isPoolBuffer && reusableBufferPool.size < PREFETCH_CAPACITY + 3) {
            packet.buffer.clear()
            reusableBufferPool.offer(packet.buffer)
        }
    }

    private fun startGlThreadAndInit(surfaceTexture: SurfaceTexture, w: Int, h: Int) {
        shutdownGlAndRender()
        val thread = HandlerThread("Selfyomi-AnimGPU").apply { start() }
        glThread = thread
        val handler = Handler(thread.looper)
        glHandler = handler
        handler.post {
            if (!initEglAndShaders(surfaceTexture, w, h)) {
                mainHandler.post { onFallbackNeeded?.invoke() }
                return@post
            }
            choreographer = Choreographer.getInstance()
            pendingInitialPacket?.let { packet ->
                pendingInitialPacket = null
                uploadInitialTexture(packet)
            }
            syncPlaybackOnGl()
        }
    }

    private fun requestRenderOnGlThread() {
        glHandler?.post {
            if (eglSurface !== EGL14.EGL_NO_SURFACE && hasRenderedFirstFrame) {
                drawCurrentTexture()
            }
        }
    }

    private fun scheduleVsyncOnGl() {
        if (!isVsyncScheduled && isPlaybackAllowed && isAttachedToWindow && eglSurface !== EGL14.EGL_NO_SURFACE) {
            isVsyncScheduled = true
            choreographer?.postFrameCallback(vsyncCallback)
        }
    }

    private fun frameDelayNs(rawDelayMs: Int): Long {
        return normalizeDelayMs(rawDelayMs, speedMultiplier, min60Fps) * 1_000_000L
    }

    private fun onGlVsyncFrame(frameTimeNanos: Long) {
        if (!isBound || !isPlaybackAllowed || !isAttachedToWindow || eglSurface === EGL14.EGL_NO_SURFACE) return

        var needsDraw = transformDirty
        if (nextFrameDueNanos == 0L) {
            nextFrameDueNanos = frameTimeNanos + frameDelayNs(firstFrameRawDelayMs)
        }

        if (isVramCacheComplete && cachedTextures.isNotEmpty()) {
            var steps = 0
            while (frameTimeNanos >= nextFrameDueNanos && steps < MAX_CATCHUP_STEPS) {
                cachedTexIndex = (cachedTexIndex + 1) % cachedTextures.size
                val delay = frameDelayNs(cachedTextures[cachedTexIndex].rawDelayMs)
                nextFrameDueNanos += delay
                needsDraw = true
                steps++
            }
            val currentDelay = frameDelayNs(cachedTextures[cachedTexIndex].rawDelayMs)
            if (frameTimeNanos - nextFrameDueNanos > currentDelay * 3L) {
                nextFrameDueNanos = frameTimeNanos + currentDelay
            }
        } else if (frameTimeNanos >= nextFrameDueNanos) {
            var item = frameChannel?.tryReceive()?.getOrNull()
            // Only skip queued frames once streaming mode is active; while populating the VRAM loop,
            // every frame must upload in order before CacheCompleted arrives.
            if (isVramCacheDisabled) {
                var skips = 0
                while (item is ProducedGpuItem.Frame && skips < MAX_STREAM_SKIPS) {
                    val itemDelayNs = frameDelayNs(item.packet.rawDelayMs)
                    if (frameTimeNanos <= nextFrameDueNanos + itemDelayNs) break
                    val newer = frameChannel?.tryReceive()?.getOrNull() ?: break
                    nextFrameDueNanos += itemDelayNs
                    returnPoolBuffer(item.packet)
                    item = newer
                    skips++
                }
            }
            when (item) {
                is ProducedGpuItem.CacheCompleted -> {
                    if (!isVramCacheDisabled && cachedTextures.size > 1) {
                        isVramCacheComplete = true
                        cachedTexIndex = 0
                        nextFrameDueNanos = frameTimeNanos + frameDelayNs(cachedTextures[0].rawDelayMs)
                        needsDraw = true
                    }
                }
                is ProducedGpuItem.Frame -> {
                    val packet = item.packet
                    uploadFrameOnGl(packet)
                    returnPoolBuffer(packet)
                    val packetDelayNs = frameDelayNs(packet.rawDelayMs)
                    nextFrameDueNanos = if (frameTimeNanos - nextFrameDueNanos > packetDelayNs * 3L) {
                        frameTimeNanos + packetDelayNs
                    } else {
                        nextFrameDueNanos + packetDelayNs
                    }
                    needsDraw = true
                }
                null -> Unit
            }
        }

        if (needsDraw && hasRenderedFirstFrame) {
            drawCurrentTexture()
        }
        scheduleVsyncOnGl()
    }

    private fun uploadInitialTexture(packet: PixelPacket) {
        if (eglSurface === EGL14.EGL_NO_SURFACE) {
            returnPoolBuffer(packet)
            return
        }
        clearTexturesOnly()
        val texId = createRgbaTexture(packet.width, packet.height, packet.buffer)
        cachedTextures += CachedGpuTexture(texId, packet.rawDelayMs)
        cachedVramBytes = packet.width.toLong() * packet.height.toLong() * 4L
        isVramCacheDisabled = cachedVramBytes > MAX_VRAM_CACHE_BYTES
        isVramCacheComplete = false
        cachedTexIndex = 0
        hasRenderedFirstFrame = true
        transformDirty = true
        returnPoolBuffer(packet)
        drawCurrentTexture()
    }

    private fun uploadFrameOnGl(packet: PixelPacket) {
        val frameBytes = packet.width.toLong() * packet.height.toLong() * 4L
        if (!isVramCacheDisabled && cachedVramBytes + frameBytes <= MAX_VRAM_CACHE_BYTES) {
            val texId = createRgbaTexture(packet.width, packet.height, packet.buffer)
            cachedTextures += CachedGpuTexture(texId, packet.rawDelayMs)
            cachedVramBytes += frameBytes
            cachedTexIndex = cachedTextures.lastIndex
            hasRenderedFirstFrame = true
            return
        }

        if (!isVramCacheDisabled) {
            isVramCacheDisabled = true
            clearCachedTexturesExceptStreaming()
        }

        if (streamingTextureId == 0 || streamingTexWidth != packet.width || streamingTexHeight != packet.height) {
            if (streamingTextureId != 0) {
                GLES20.glDeleteTextures(1, intArrayOf(streamingTextureId), 0)
            }
            streamingTextureId = createRgbaTexture(packet.width, packet.height, packet.buffer)
            streamingTexWidth = packet.width
            streamingTexHeight = packet.height
        } else {
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, streamingTextureId)
            GLES20.glTexSubImage2D(
                GLES20.GL_TEXTURE_2D,
                0,
                0,
                0,
                packet.width,
                packet.height,
                GLES20.GL_RGBA,
                GLES20.GL_UNSIGNED_BYTE,
                packet.buffer,
            )
        }
        hasRenderedFirstFrame = true
    }

    private fun drawCurrentTexture() {
        val activeTex = when {
            isVramCacheDisabled && streamingTextureId != 0 -> streamingTextureId
            cachedTextures.isNotEmpty() -> {
                val safeIndex = cachedTexIndex.coerceIn(0, cachedTextures.lastIndex)
                cachedTextures[safeIndex].textureId
            }
            else -> return
        }
        if (eglSurface === EGL14.EGL_NO_SURFACE || surfaceWidth <= 0 || surfaceHeight <= 0) return

        updateTransformMatrix()
        transformDirty = false

        GLES20.glViewport(0, 0, surfaceWidth, surfaceHeight)
        GLES20.glClearColor(0f, 0f, 0f, 0f)
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)

        GLES20.glUseProgram(glProgram)
        GLES20.glUniformMatrix4fv(uMatrixLoc, 1, false, matrix, 0)

        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, activeTex)
        GLES20.glUniform1i(uTextureLoc, 0)

        quadVertices.position(0)
        GLES20.glEnableVertexAttribArray(aPositionLoc)
        GLES20.glVertexAttribPointer(aPositionLoc, 2, GLES20.GL_FLOAT, false, 16, quadVertices)

        quadVertices.position(2)
        GLES20.glEnableVertexAttribArray(aTexCoordLoc)
        GLES20.glVertexAttribPointer(aTexCoordLoc, 2, GLES20.GL_FLOAT, false, 16, quadVertices)

        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)

        GLES20.glDisableVertexAttribArray(aPositionLoc)
        GLES20.glDisableVertexAttribArray(aTexCoordLoc)

        EGL14.eglSwapBuffers(eglDisplay, eglSurface)
    }

    private fun updateTransformMatrix() {
        val viewW = surfaceWidth.toFloat().coerceAtLeast(1f)
        val viewH = surfaceHeight.toFloat().coerceAtLeast(1f)
        val imgW = imageWidth.toFloat().coerceAtLeast(1f)
        val imgH = imageHeight.toFloat().coerceAtLeast(1f)
        val viewAspect = viewW / viewH
        val imgAspect = imgW / imgH
        val baseScaleX: Float
        val baseScaleY: Float
        if (imgAspect > viewAspect) {
            baseScaleX = 1f
            baseScaleY = viewAspect / imgAspect
        } else {
            baseScaleX = imgAspect / viewAspect
            baseScaleY = 1f
        }
        val sx = baseScaleX * zoomScale
        val sy = baseScaleY * zoomScale
        val maxX = (sx - 1f).coerceAtLeast(0f)
        val maxY = (sy - 1f).coerceAtLeast(0f)
        val tx = panX.coerceIn(-maxX, maxX)
        val ty = panY.coerceIn(-maxY, maxY)

        matrix.fill(0f)
        matrix[0] = sx
        matrix[5] = sy
        matrix[10] = 1f
        matrix[12] = tx
        matrix[13] = ty
        matrix[15] = 1f
    }

    private fun currentMaxPanX(): Float {
        if (width <= 0 || height <= 0 || imageWidth <= 0 || imageHeight <= 0) return 0f
        val viewAspect = width.toFloat() / height.toFloat()
        val imgAspect = imageWidth.toFloat() / imageHeight.toFloat()
        val baseScaleX = if (imgAspect > viewAspect) 1f else imgAspect / viewAspect
        return (baseScaleX * zoomScale - 1f).coerceAtLeast(0f)
    }

    private fun clampPan() {
        if (width <= 0 || height <= 0 || imageWidth <= 0 || imageHeight <= 0) return
        val viewAspect = width.toFloat() / height.toFloat()
        val imgAspect = imageWidth.toFloat() / imageHeight.toFloat()
        val baseScaleX = if (imgAspect > viewAspect) 1f else imgAspect / viewAspect
        val baseScaleY = if (imgAspect > viewAspect) viewAspect / imgAspect else 1f
        val maxX = (baseScaleX * zoomScale - 1f).coerceAtLeast(0f)
        val maxY = (baseScaleY * zoomScale - 1f).coerceAtLeast(0f)
        panX = panX.coerceIn(-maxX, maxX)
        panY = panY.coerceIn(-maxY, maxY)
    }

    private fun createRgbaTexture(w: Int, h: Int, buffer: ByteBuffer): Int {
        val ids = IntArray(1)
        GLES20.glGenTextures(1, ids, 0)
        val id = ids[0]
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, id)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
        buffer.rewind()
        GLES20.glPixelStorei(GLES20.GL_UNPACK_ALIGNMENT, 4)
        GLES20.glTexImage2D(
            GLES20.GL_TEXTURE_2D,
            0,
            GLES20.GL_RGBA,
            w,
            h,
            0,
            GLES20.GL_RGBA,
            GLES20.GL_UNSIGNED_BYTE,
            buffer,
        )
        return id
    }

    private fun initEglAndShaders(surfaceTexture: SurfaceTexture, w: Int, h: Int): Boolean {
        eglDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        if (eglDisplay === EGL14.EGL_NO_DISPLAY) return false
        val version = IntArray(2)
        if (!EGL14.eglInitialize(eglDisplay, version, 0, version, 1)) return false

        val configAttribs = intArrayOf(
            EGL14.EGL_RENDERABLE_TYPE,
            EGL14.EGL_OPENGL_ES2_BIT,
            EGL14.EGL_RED_SIZE,
            8,
            EGL14.EGL_GREEN_SIZE,
            8,
            EGL14.EGL_BLUE_SIZE,
            8,
            EGL14.EGL_ALPHA_SIZE,
            8,
            EGL14.EGL_NONE,
        )
        val configs = arrayOfNulls<EGLConfig>(1)
        val numConfigs = IntArray(1)
        if (!EGL14.eglChooseConfig(eglDisplay, configAttribs, 0, configs, 0, 1, numConfigs, 0) ||
            numConfigs[0] <= 0 ||
            configs[0] == null
        ) {
            return false
        }

        val ctxAttribs = intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE)
        eglContext = EGL14.eglCreateContext(eglDisplay, configs[0], EGL14.EGL_NO_CONTEXT, ctxAttribs, 0)
        if (eglContext === EGL14.EGL_NO_CONTEXT) return false

        val surfaceAttribs = intArrayOf(EGL14.EGL_NONE)
        eglSurface = EGL14.eglCreateWindowSurface(eglDisplay, configs[0], surfaceTexture, surfaceAttribs, 0)
        if (eglSurface === EGL14.EGL_NO_SURFACE) return false

        if (!EGL14.eglMakeCurrent(eglDisplay, eglSurface, eglSurface, eglContext)) return false
        EGL14.eglSwapInterval(eglDisplay, 0)

        val maxTex = IntArray(1)
        GLES20.glGetIntegerv(GLES20.GL_MAX_TEXTURE_SIZE, maxTex, 0)
        maxGpuTextureSize = maxTex[0].coerceIn(1024, MAX_TEXTURE_SIZE_CAP)

        val vs = compileShader(GLES20.GL_VERTEX_SHADER, VERTEX_SHADER)
        val fs = compileShader(GLES20.GL_FRAGMENT_SHADER, FRAGMENT_SHADER)
        if (vs == 0 || fs == 0) return false
        val prog = GLES20.glCreateProgram()
        GLES20.glAttachShader(prog, vs)
        GLES20.glAttachShader(prog, fs)
        GLES20.glLinkProgram(prog)
        val linkStatus = IntArray(1)
        GLES20.glGetProgramiv(prog, GLES20.GL_LINK_STATUS, linkStatus, 0)
        GLES20.glDeleteShader(vs)
        GLES20.glDeleteShader(fs)
        if (linkStatus[0] == 0) {
            GLES20.glDeleteProgram(prog)
            return false
        }
        glProgram = prog
        aPositionLoc = GLES20.glGetAttribLocation(prog, "aPosition")
        aTexCoordLoc = GLES20.glGetAttribLocation(prog, "aTexCoord")
        uMatrixLoc = GLES20.glGetUniformLocation(prog, "uMatrix")
        uTextureLoc = GLES20.glGetUniformLocation(prog, "uTexture")

        GLES20.glEnable(GLES20.GL_BLEND)
        GLES20.glBlendFunc(GLES20.GL_ONE, GLES20.GL_ONE_MINUS_SRC_ALPHA)
        GLES20.glViewport(0, 0, w, h)
        return true
    }

    private fun compileShader(type: Int, src: String): Int {
        val shader = GLES20.glCreateShader(type)
        if (shader == 0) return 0
        GLES20.glShaderSource(shader, src)
        GLES20.glCompileShader(shader)
        val status = IntArray(1)
        GLES20.glGetShaderiv(shader, GLES20.GL_COMPILE_STATUS, status, 0)
        if (status[0] == 0) {
            GLES20.glDeleteShader(shader)
            return 0
        }
        return shader
    }

    private fun clearCachedTexturesExceptStreaming() {
        if (cachedTextures.isEmpty()) return
        val ids = IntArray(cachedTextures.size) { cachedTextures[it].textureId }
        GLES20.glDeleteTextures(ids.size, ids, 0)
        cachedTextures.clear()
        cachedVramBytes = 0L
    }

    private fun clearTexturesOnly() {
        clearCachedTexturesExceptStreaming()
        if (streamingTextureId != 0) {
            GLES20.glDeleteTextures(1, intArrayOf(streamingTextureId), 0)
            streamingTextureId = 0
            streamingTexWidth = 0
            streamingTexHeight = 0
        }
        isVramCacheComplete = false
        isVramCacheDisabled = false
        hasRenderedFirstFrame = false
    }

    private fun shutdownGlAndRender() {
        val thread = glThread
        val handler = glHandler
        glThread = null
        glHandler = null
        if (thread != null && handler != null) {
            handler.post {
                choreographer?.removeFrameCallback(vsyncCallback)
                isVsyncScheduled = false
                if (eglDisplay !== EGL14.EGL_NO_DISPLAY && eglContext !== EGL14.EGL_NO_CONTEXT) {
                    clearTexturesOnly()
                    if (glProgram != 0) {
                        GLES20.glDeleteProgram(glProgram)
                        glProgram = 0
                    }
                    EGL14.eglMakeCurrent(
                        eglDisplay,
                        EGL14.EGL_NO_SURFACE,
                        EGL14.EGL_NO_SURFACE,
                        EGL14.EGL_NO_CONTEXT,
                    )
                }
                if (eglSurface !== EGL14.EGL_NO_SURFACE) {
                    EGL14.eglDestroySurface(eglDisplay, eglSurface)
                    eglSurface = EGL14.EGL_NO_SURFACE
                }
                if (eglContext !== EGL14.EGL_NO_CONTEXT) {
                    EGL14.eglDestroyContext(eglDisplay, eglContext)
                    eglContext = EGL14.EGL_NO_CONTEXT
                }
                if (eglDisplay !== EGL14.EGL_NO_DISPLAY) {
                    EGL14.eglTerminate(eglDisplay)
                    eglDisplay = EGL14.EGL_NO_DISPLAY
                }
                thread.quitSafely()
            }
        }
        choreographer = null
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
        private const val MAX_TEXTURE_SIZE_CAP = 2560
        private const val MAX_VRAM_CACHE_BYTES = 160L * 1024 * 1024
        private const val PREFETCH_CAPACITY = 4
        private const val MAX_CATCHUP_STEPS = 16
        private const val MAX_STREAM_SKIPS = 8
        private const val MIN_SPEED_MULTIPLIER = 0.25f
        private const val MAX_SPEED_MULTIPLIER = 8f
        private const val MAX_ZOOM_SCALE = 5F
        private const val PAN_STEP_NDC = 0.5F

        private val QUAD_COORDS = floatArrayOf(
            -1f, 1f, 0f, 0f,
            -1f, -1f, 0f, 1f,
            1f, 1f, 1f, 0f,
            1f, -1f, 1f, 1f,
        )

        private const val VERTEX_SHADER = """
            uniform mat4 uMatrix;
            attribute vec2 aPosition;
            attribute vec2 aTexCoord;
            varying vec2 vTexCoord;
            void main() {
                vTexCoord = aTexCoord;
                gl_Position = uMatrix * vec4(aPosition, 0.0, 1.0);
            }
        """

        private const val FRAGMENT_SHADER = """
            precision mediump float;
            uniform sampler2D uTexture;
            varying vec2 vTexCoord;
            void main() {
                gl_FragColor = texture2D(uTexture, vTexCoord);
            }
        """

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
    }
}

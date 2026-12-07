package eu.kanade.tachiyomi.ui.reader.viewer

import android.content.Context
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.PointF
import android.graphics.RectF
import android.graphics.drawable.Animatable
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.os.Build
import android.util.AttributeSet
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.FrameLayout
import android.widget.ImageView
import androidx.annotation.AttrRes
import androidx.annotation.CallSuper
import androidx.annotation.StyleRes
import androidx.appcompat.widget.AppCompatImageView
import androidx.core.os.postDelayed
import androidx.core.view.isVisible
import coil3.asDrawable
import coil3.dispose
import coil3.imageLoader
import coil3.request.CachePolicy
import coil3.request.Disposable
import coil3.request.ImageRequest
import coil3.request.allowRgb565
import coil3.request.crossfade
import coil3.size.Dimension
import coil3.size.Precision
import coil3.size.Scale
import coil3.size.Size
import coil3.size.ViewSizeResolver
import com.davemorrissey.labs.subscaleview.ImageSource
import com.davemorrissey.labs.subscaleview.SubsamplingScaleImageView
import com.davemorrissey.labs.subscaleview.SubsamplingScaleImageView.EASE_IN_OUT_QUAD
import com.davemorrissey.labs.subscaleview.SubsamplingScaleImageView.EASE_OUT_QUAD
import com.davemorrissey.labs.subscaleview.SubsamplingScaleImageView.SCALE_TYPE_CENTER_INSIDE
import com.github.chrisbanes.photoview.PhotoView
import eu.kanade.tachiyomi.data.coil.ImageDecoder
import eu.kanade.tachiyomi.data.coil.cropBorders
import eu.kanade.tachiyomi.data.coil.webtoonStrips
import eu.kanade.tachiyomi.ui.reader.model.ReaderPage
import eu.kanade.tachiyomi.ui.reader.viewer.webtoon.WebtoonStripImageView
import eu.kanade.tachiyomi.util.system.animatorDurationScale
import eu.kanade.tachiyomi.util.view.isVisibleOnScreen
import okio.BufferedSource

/**
 * A wrapper view for showing page image.
 *
 * Animated image will be drawn by [PhotoView] while [SubsamplingScaleImageView] will take non-animated image.
 *
 * @param isWebtoon if true, [WebtoonStripImageView] will be used instead of [SubsamplingScaleImageView]
 * and [AppCompatImageView] will be used instead of [PhotoView]
 */
open class ReaderPageImageView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    @AttrRes defStyleAttrs: Int = 0,
    @StyleRes defStyleRes: Int = 0,
    private val isWebtoon: Boolean = false,
) : FrameLayout(context, attrs, defStyleAttrs, defStyleRes) {

    private var pageView: View? = null

    /**
     * The reader's grayscale and inverted colours for the page image alone, so the transition and error views
     * keep theirs - see [LocalPageColorFilter].
     */
    var pageColorFilter: ColorFilter? = null
        set(value) {
            if (field == value) return
            field = value
            applyPageColorFilter()
        }

    private fun applyPageColorFilter() {
        val filter = pageColorFilter
        when (val view = pageView) {
            is ImageView -> view.colorFilter = filter
            is WebtoonStripImageView -> view.colorFilter = filter
            is ReaderVideoView -> view.applyColorFilter(filter)
            is ReaderAnimatedGpuView -> view.applyColorFilter(filter)
            // Drawn with its own paints: a layer takes the filter instead, as wide as the screen it fills.
            is SubsamplingScaleImageView -> view.setLayerType(
                if (filter == null) LAYER_TYPE_NONE else LAYER_TYPE_HARDWARE,
                filter?.let { Paint().apply { colorFilter = it } },
            )
        }
    }

    private var stripRequest: Disposable? = null

    private var config: Config? = null

    var onImageLoaded: (() -> Unit)? = null
    var onImageLoadError: ((Throwable?) -> Unit)? = null
    var onScaleChanged: ((newScale: Float) -> Unit)? = null
    var onViewClicked: (() -> Unit)? = null
    var onVideoControlPressChange: ((Boolean) -> Unit)? = null

    /**
     * For automatic background. Will be set as background color when [onImageLoaded] is called.
     */
    var pageBackground: Drawable? = null

    private var isMediaPlaybackActive: Boolean = false

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        if (isMediaPlaybackActive) {
            ((pageView as? ImageView)?.drawable as? Animatable)?.start()
        }
    }

    override fun onDetachedFromWindow() {
        ((pageView as? ImageView)?.drawable as? Animatable)?.stop()
        super.onDetachedFromWindow()
    }

    @CallSuper
    open fun onImageLoaded() {
        onImageLoaded?.invoke()
        background = pageBackground
    }

    @CallSuper
    open fun onImageLoadError(error: Throwable?) {
        onImageLoadError?.invoke(error)
    }

    @CallSuper
    open fun onScaleChanged(newScale: Float) {
        onScaleChanged?.invoke(newScale)
    }

    @CallSuper
    open fun onViewClicked() {
        onViewClicked?.invoke()
    }

    /** Zooms by [factor], keeping the image point at [x], [y] of this view in place. */
    fun zoomBy(factor: Float, x: Float, y: Float) {
        when (val view = pageView) {
            is SubsamplingScaleImageView -> {
                if (!view.isReady) return
                val newScale = (view.scale * factor).coerceIn(view.minScale, view.maxScale)
                // The image point under x, y has to stay there, so the new centre is that point less the offset
                // from the view's centre to x, y, in image pixels at the new scale
                val focus = view.viewToSourceCoord(x, y) ?: return
                view.setScaleAndCenter(
                    newScale,
                    PointF(
                        focus.x - (x - view.width / 2f) / newScale,
                        focus.y - (y - view.height / 2f) / newScale,
                    ),
                )
                onScaleChanged(newScale)
            }
            is PhotoView -> {
                val newScale = (view.scale * factor).coerceIn(view.minimumScale, view.maximumScale)
                view.setScale(newScale, x, y, false)
                onScaleChanged(view.scale)
            }
            is ReaderAnimatedGpuView -> view.zoomBy(factor)
        }
    }

    open fun onPageSelected(forward: Boolean) {
        with(pageView as? SubsamplingScaleImageView) {
            if (this == null) return
            if (isReady) {
                landscapeZoom(forward)
            } else {
                setOnImageEventListener(
                    object : SubsamplingScaleImageView.DefaultOnImageEventListener() {
                        override fun onReady() {
                            setupZoom(config)
                            landscapeZoom(forward)
                            this@ReaderPageImageView.onImageLoaded()
                        }

                        override fun onImageLoadError(e: Exception) {
                            onImageLoadError(e)
                        }
                    },
                )
            }
        }
    }

    private fun SubsamplingScaleImageView.landscapeZoom(forward: Boolean) {
        if (
            config != null &&
            config!!.landscapeZoom &&
            config!!.minimumScaleType == SCALE_TYPE_CENTER_INSIDE &&
            sWidth > sHeight &&
            scale == minScale
        ) {
            handler?.postDelayed(500) {
                val point = when (config!!.zoomStartPosition) {
                    ZoomStartPosition.LEFT -> if (forward) PointF(0F, 0F) else PointF(sWidth.toFloat(), 0F)
                    ZoomStartPosition.RIGHT -> if (forward) PointF(sWidth.toFloat(), 0F) else PointF(0F, 0F)
                    ZoomStartPosition.CENTER -> center
                }

                val targetScale = height.toFloat() / sHeight.toFloat()
                animateScaleAndCenter(targetScale, point)!!
                    .withDuration(500)
                    .withEasing(EASE_IN_OUT_QUAD)
                    .withInterruptible(true)
                    .start()
            }
        }
    }

    fun setImage(drawable: Drawable, config: Config) {
        this.config = config
        if (drawable is Animatable) {
            prepareAnimatedImageView()
            setAnimatedImage(drawable, config)
        } else {
            prepareNonAnimatedImageView()
            setNonAnimatedImage(drawable, config)
        }
    }

    fun setImage(source: BufferedSource, isAnimated: Boolean, config: Config) {
        this.config = config
        if (isAnimated) {
            if (shouldUsePlatformAnimatedDrawable(source)) {
                prepareAnimatedImageView()
                setAnimatedImage(source, config)
            } else {
                prepareAnimatedGpuView()
                setAnimatedGpuImage(source, config)
            }
        } else if (isWebtoon) {
            prepareStripImageView()
            setStripImage(source, config)
        } else {
            prepareNonAnimatedImageView()
            setNonAnimatedImage(source, config)
        }
    }

    fun setVideo(page: ReaderPage, active: Boolean) {
        prepareVideoView()
        (pageView as? ReaderVideoView)?.apply {
            isVisible = true
            setPlaybackAllowed(active)
            bind(page)
        }
    }

    fun setVideoPlaybackActive(active: Boolean) {
        isMediaPlaybackActive = active
        (pageView as? ReaderVideoView)?.setPlaybackAllowed(active)
        (pageView as? ReaderAnimatedGpuView)?.setPlaybackAllowed(active)
        ((pageView as? ImageView)?.drawable as? Animatable)?.let { animatable ->
            if (active && isAttachedToWindow) {
                animatable.start()
            } else {
                animatable.stop()
            }
        }
    }

    fun recycle() {
        stripRequest?.dispose()
        stripRequest = null
        isMediaPlaybackActive = false
        pageView?.let {
            when (it) {
                is SubsamplingScaleImageView -> it.recycle()
                is AppCompatImageView -> {
                    (it.drawable as? Animatable)?.stop()
                    it.dispose()
                    it.setImageDrawable(null)
                }
                is WebtoonStripImageView -> it.recycle()
                is ReaderVideoView -> it.release()
                is ReaderAnimatedGpuView -> it.release()
            }
            it.isVisible = false
        }
    }

    /**
     * Check if the image can be panned to the left
     */
    fun canPanLeft(): Boolean {
        (pageView as? ReaderAnimatedGpuView)?.let { return it.canPanLeft() }
        return canPan { it.left }
    }

    /**
     * Check if the image can be panned to the right
     */
    fun canPanRight(): Boolean {
        (pageView as? ReaderAnimatedGpuView)?.let { return it.canPanRight() }
        return canPan { it.right }
    }

    /**
     * Check whether the image can be panned.
     * @param fn a function that returns the direction to check for
     */
    private fun canPan(fn: (RectF) -> Float): Boolean {
        (pageView as? SubsamplingScaleImageView)?.let { view ->
            RectF().let {
                view.getPanRemaining(it)
                return fn(it) > 1
            }
        }
        return false
    }

    /**
     * Pans the image to the left by a screen's width worth.
     */
    fun panLeft() {
        (pageView as? ReaderAnimatedGpuView)?.let {
            it.panLeft()
            return
        }
        pan { center, view -> center.also { it.x -= view.width / view.scale } }
    }

    /**
     * Pans the image to the right by a screen's width worth.
     */
    fun panRight() {
        (pageView as? ReaderAnimatedGpuView)?.let {
            it.panRight()
            return
        }
        pan { center, view -> center.also { it.x += view.width / view.scale } }
    }

    /**
     * Pans the image.
     * @param fn a function that computes the new center of the image
     */
    private fun pan(fn: (PointF, SubsamplingScaleImageView) -> PointF) {
        (pageView as? SubsamplingScaleImageView)?.let { view ->

            val target = fn(view.center ?: return, view)
            view.animateCenter(target)!!
                .withEasing(EASE_OUT_QUAD)
                .withDuration(250)
                .withInterruptible(true)
                .start()
        }
    }

    private fun prepareVideoView() {
        if (pageView is ReaderVideoView) return
        removeView(pageView)

        pageView = ReaderVideoView(context, isWebtoon).apply {
            onVideoLoaded = { this@ReaderPageImageView.onImageLoaded() }
            onVideoError = { error -> this@ReaderPageImageView.onImageLoadError(error) }
            onControlPressChange = { pressed -> this@ReaderPageImageView.onVideoControlPressChange?.invoke(pressed) }
        }
        val heightParam = if (isWebtoon) WRAP_CONTENT else MATCH_PARENT
        addView(pageView, MATCH_PARENT, heightParam)
        applyPageColorFilter()
    }

    private fun prepareNonAnimatedImageView() {
        if (pageView is SubsamplingScaleImageView) return
        removeView(pageView)

        pageView = SubsamplingScaleImageView(context).apply {
            setDoubleTapZoomStyle(SubsamplingScaleImageView.ZOOM_FOCUS_CENTER)
            setPanLimit(SubsamplingScaleImageView.PAN_LIMIT_INSIDE)
            setMinimumTileDpi(180)
            setOnStateChangedListener(
                object : SubsamplingScaleImageView.OnStateChangedListener {
                    override fun onScaleChanged(newScale: Float, origin: Int) {
                        this@ReaderPageImageView.onScaleChanged(newScale)
                    }

                    override fun onCenterChanged(newCenter: PointF?, origin: Int) {
                        // Not used
                    }
                },
            )
            setOnClickListener { this@ReaderPageImageView.onViewClicked() }
        }
        addView(pageView, MATCH_PARENT, MATCH_PARENT)
        applyPageColorFilter()
    }

    private fun SubsamplingScaleImageView.setupZoom(config: Config?) {
        // 5x zoom
        maxScale = scale * MAX_ZOOM_SCALE
        setDoubleTapZoomScale(scale * 2)

        when (config?.zoomStartPosition) {
            ZoomStartPosition.LEFT -> setScaleAndCenter(scale, PointF(0F, 0F))
            ZoomStartPosition.RIGHT -> setScaleAndCenter(scale, PointF(sWidth.toFloat(), 0F))
            ZoomStartPosition.CENTER -> setScaleAndCenter(scale, center)
            null -> {}
        }
    }

    @IgnorableReturnValue
    private fun setNonAnimatedImage(
        data: Any,
        config: Config,
    ) = (pageView as? SubsamplingScaleImageView)?.apply {
        setDoubleTapZoomDuration(config.zoomDuration.getSystemScaledDuration())
        setMinimumScaleType(config.minimumScaleType)
        setMinimumDpi(1) // Just so that very small image will be fit for initial load
        setCropBorders(config.cropBorders)
        setOnImageEventListener(
            object : SubsamplingScaleImageView.DefaultOnImageEventListener() {
                override fun onReady() {
                    setupZoom(config)
                    if (isVisibleOnScreen()) landscapeZoom(true)
                    this@ReaderPageImageView.onImageLoaded()
                }

                override fun onImageLoadError(e: Exception) {
                    this@ReaderPageImageView.onImageLoadError(e)
                }
            },
        )

        when (data) {
            is BitmapDrawable -> {
                setImage(ImageSource.bitmap(data.bitmap))
                isVisible = true
            }
            is BufferedSource -> {
                setImage(ImageSource.inputStream(data.inputStream()))
                isVisible = true
            }
            else -> {
                throw IllegalArgumentException("Not implemented for class ${data::class.simpleName}")
            }
        }
    }

    private fun prepareStripImageView() {
        if (pageView is WebtoonStripImageView) return
        removeView(pageView)

        pageView = WebtoonStripImageView(context)
        addView(pageView, MATCH_PARENT, WRAP_CONTENT)
        applyPageColorFilter()
    }

    private fun setStripImage(data: BufferedSource, config: Config) {
        val view = pageView as? WebtoonStripImageView ?: return
        view.onReload = { requestStrips(view, data, config, isReload = true) }
        requestStrips(view, data, config, isReload = false)
    }

    private fun requestStrips(view: WebtoonStripImageView, data: BufferedSource, config: Config, isReload: Boolean) {
        // A recycled view is reused for another page, where a request still running for the old one must not land
        stripRequest?.dispose()
        stripRequest = ImageRequest.Builder(context)
            // Peeking leaves the data whole for decoding again after the strips were freed off screen
            .data(data.peek())
            .memoryCachePolicy(CachePolicy.DISABLED)
            .diskCachePolicy(CachePolicy.DISABLED)
            .target(
                onSuccess = { result ->
                    view.setImage(result as ImageDecoder.StripsImage)
                    if (!isReload) {
                        view.isVisible = true
                        onImageLoaded()
                    }
                },
            )
            .listener(
                onError = { _, result ->
                    onImageLoadError(result.throwable)
                },
            )
            .size(ViewSizeResolver(this))
            .precision(Precision.INEXACT)
            .cropBorders(config.cropBorders)
            .webtoonStrips(true)
            .crossfade(false)
            .build()
            .let(context.imageLoader::enqueue)
    }

    private fun prepareAnimatedGpuView() {
        if (pageView is ReaderAnimatedGpuView) return
        removeView(pageView)

        pageView = ReaderAnimatedGpuView(context, isWebtoon).apply {
            onLoaded = { this@ReaderPageImageView.onImageLoaded() }
            onViewClicked = { this@ReaderPageImageView.onViewClicked() }
            onScaleChanged = { newScale -> this@ReaderPageImageView.onScaleChanged(newScale) }
        }
        val heightParam = if (isWebtoon) WRAP_CONTENT else MATCH_PARENT
        addView(pageView, MATCH_PARENT, heightParam)
        applyPageColorFilter()
    }

    private fun setAnimatedGpuImage(source: BufferedSource, config: Config) {
        val bytes = source.peek().readByteArray()
        (pageView as? ReaderAnimatedGpuView)?.apply {
            onFallbackNeeded = {
                prepareAnimatedImageView()
                setAnimatedImage(source.peek(), config)
            }
            isVisible = true
            bind(bytes, isMediaPlaybackActive)
        }
    }

    private fun prepareAnimatedImageView() {
        if (pageView is AppCompatImageView) return
        removeView(pageView)

        pageView = if (isWebtoon) {
            AppCompatImageView(context)
        } else {
            PhotoView(context)
        }.apply {
            adjustViewBounds = true

            if (this is PhotoView) {
                setScaleLevels(1F, 2F, MAX_ZOOM_SCALE)
                // Force 2 scale levels on double tap
                setOnDoubleTapListener(
                    object : GestureDetector.SimpleOnGestureListener() {
                        override fun onDoubleTap(e: MotionEvent): Boolean {
                            if (scale > 1F) {
                                setScale(1F, e.x, e.y, true)
                            } else {
                                setScale(2F, e.x, e.y, true)
                            }
                            return true
                        }

                        override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
                            this@ReaderPageImageView.onViewClicked()
                            return super.onSingleTapConfirmed(e)
                        }
                    },
                )
                setOnScaleChangeListener { _, _, _ ->
                    this@ReaderPageImageView.onScaleChanged(scale)
                }
            }
        }
        val heightParam = if (isWebtoon) WRAP_CONTENT else MATCH_PARENT
        addView(pageView, MATCH_PARENT, heightParam)
        applyPageColorFilter()
    }

    @IgnorableReturnValue
    private fun setAnimatedImage(
        data: Any,
        config: Config,
    ) = (pageView as? AppCompatImageView)?.apply {
        if (this is PhotoView) {
            setZoomTransitionDuration(config.zoomDuration.getSystemScaledDuration())
        }

        val displayMetrics = resources.displayMetrics
        val maxWidth = displayMetrics.widthPixels.coerceIn(1, MAX_ANIMATED_WIDTH)
        val maxHeight = displayMetrics.heightPixels.coerceIn(1, MAX_ANIMATED_HEIGHT)
        val requestSize = if (isWebtoon) {
            Size(
                Dimension.Pixels(maxWidth),
                Dimension.Pixels((maxHeight * 2).coerceAtMost(MAX_ANIMATED_WEBTOON_HEIGHT)),
            )
        } else {
            Size(Dimension.Pixels(maxWidth), Dimension.Pixels(maxHeight))
        }
        val requestData = (data as? BufferedSource)?.peek() ?: data
        val request = ImageRequest.Builder(context)
            .data(requestData)
            .size(requestSize)
            .precision(Precision.INEXACT)
            .scale(Scale.FIT)
            .allowRgb565(false)
            .memoryCachePolicy(CachePolicy.DISABLED)
            .diskCachePolicy(CachePolicy.DISABLED)
            .target(
                onSuccess = { result ->
                    if (pageView !== this@apply) return@target
                    val drawable = result.asDrawable(context.resources)
                    isVisible = true
                    setImageDrawable(drawable)
                    if (isMediaPlaybackActive && this@ReaderPageImageView.isAttachedToWindow) {
                        (drawable as? Animatable)?.start()
                    }
                    this@ReaderPageImageView.onImageLoaded()
                },
            )
            .listener(
                onError = { _, result ->
                    onImageLoadError(result.throwable)
                },
            )
            .crossfade(false)
            .build()
        context.imageLoader.enqueue(request)
    }

    private fun shouldUsePlatformAnimatedDrawable(source: BufferedSource): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) return false
        return try {
            val probe = source.peek()
            val header = ByteArray(PLATFORM_PROBE_LIMIT_BYTES)
            var totalRead = 0
            while (totalRead < header.size) {
                val read = probe.read(header, totalRead, header.size - totalRead)
                if (read <= 0) break
                totalRead += read
            }
            shouldUsePlatformAnimatedDrawable(header, totalRead, Build.VERSION.SDK_INT)
        } catch (_: Exception) {
            false
        }
    }

    private fun Int.getSystemScaledDuration(): Int {
        return (this * context.animatorDurationScale).toInt().coerceAtLeast(1)
    }

    /**
     * All of the config except [zoomDuration] will only be used for non-animated image.
     */
    data class Config(
        val zoomDuration: Int,
        val minimumScaleType: Int = SCALE_TYPE_CENTER_INSIDE,
        val cropBorders: Boolean = false,
        val zoomStartPosition: ZoomStartPosition = ZoomStartPosition.CENTER,
        val landscapeZoom: Boolean = false,
    )

    enum class ZoomStartPosition {
        LEFT,
        CENTER,
        RIGHT,
    }

    companion object {
        internal fun shouldUsePlatformAnimatedDrawable(
            header: ByteArray,
            length: Int,
            sdkInt: Int,
        ): Boolean {
            if (sdkInt < Build.VERSION_CODES.P || length < 12) return false
            val isWebp = header[0] == 'R'.code.toByte() &&
                header[1] == 'I'.code.toByte() &&
                header[2] == 'F'.code.toByte() &&
                header[3] == 'F'.code.toByte() &&
                header[8] == 'W'.code.toByte() &&
                header[9] == 'E'.code.toByte() &&
                header[10] == 'B'.code.toByte() &&
                header[11] == 'P'.code.toByte()
            if (isWebp) return true

            val isGif = length >= 13 &&
                header[0] == 'G'.code.toByte() &&
                header[1] == 'I'.code.toByte() &&
                header[2] == 'F'.code.toByte() &&
                header[3] == '8'.code.toByte() &&
                (header[4] == '7'.code.toByte() || header[4] == '9'.code.toByte()) &&
                header[5] == 'a'.code.toByte()
            if (!isGif) return false
            if (sdkInt >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) return true
            return !gifHasSub20MsFrameDelay(header, length)
        }

        private fun gifHasSub20MsFrameDelay(bytes: ByteArray, length: Int): Boolean {
            val lsdPacked = bytes[10].toInt() and 0xFF
            val gctSize = if ((lsdPacked and 0x80) != 0) {
                3 * (1 shl ((lsdPacked and 0x07) + 1))
            } else {
                0
            }
            var pos = 13 + gctSize
            while (pos < length) {
                when (bytes[pos++].toInt() and 0xFF) {
                    0x3B -> return false
                    0x21 -> {
                        if (pos >= length) return false
                        val label = bytes[pos++].toInt() and 0xFF
                        if (label == 0xF9 && pos + 3 < length) {
                            val blockSize = bytes[pos].toInt() and 0xFF
                            if (blockSize == 4) {
                                val delayCs = (bytes[pos + 2].toInt() and 0xFF) or
                                    ((bytes[pos + 3].toInt() and 0xFF) shl 8)
                                if (delayCs <= 1) return true
                            }
                        }
                        pos = skipGifSubBlocks(bytes, length, pos)
                    }
                    0x2C -> {
                        if (pos + 9 > length) return false
                        val lctPacked = bytes[pos + 8].toInt() and 0xFF
                        pos += 9
                        if ((lctPacked and 0x80) != 0) {
                            pos += 3 * (1 shl ((lctPacked and 0x07) + 1))
                        }
                        if (pos >= length) return false
                        pos++
                        pos = skipGifSubBlocks(bytes, length, pos)
                    }
                    else -> return false
                }
            }
            return false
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
}

private const val MAX_ZOOM_SCALE = 5F
private const val MAX_ANIMATED_WIDTH = 2560
private const val MAX_ANIMATED_HEIGHT = 2560
private const val MAX_ANIMATED_WEBTOON_HEIGHT = 4096
private const val PLATFORM_PROBE_LIMIT_BYTES = 32 * 1024

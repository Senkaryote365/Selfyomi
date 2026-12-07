package eu.kanade.tachiyomi.ui.reader.viewer

import android.annotation.SuppressLint
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.SurfaceTexture
import android.graphics.drawable.GradientDrawable
import android.media.AudioAttributes
import android.media.MediaMetadataRetriever
import android.media.MediaPlayer
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.Surface
import android.view.TextureView
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import androidx.core.view.isVisible
import eu.kanade.tachiyomi.R
import eu.kanade.tachiyomi.ui.reader.loader.ReaderMotionCache
import eu.kanade.tachiyomi.ui.reader.loader.VideoMediaSource
import eu.kanade.tachiyomi.ui.reader.model.ReaderPage
import eu.kanade.tachiyomi.util.system.dpToPx
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import logcat.LogPriority
import tachiyomi.core.common.util.system.logcat
import java.io.FileInputStream
import java.util.Locale
import java.util.concurrent.CopyOnWriteArraySet
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Shared reader session mute state so toggling mute applies across motion-picture pages.
 */
object MotionPlaybackState {
    @Volatile
    var isMuted: Boolean = false
        private set

    private val listeners = CopyOnWriteArraySet<(Boolean) -> Unit>()

    fun toggleMuted(): Boolean {
        isMuted = !isMuted
        val muted = isMuted
        listeners.forEach { it(muted) }
        return muted
    }

    fun addListener(listener: (Boolean) -> Unit) {
        listeners += listener
    }

    fun removeListener(listener: (Boolean) -> Unit) {
        listeners -= listener
    }
}

/**
 * Native inline motion-picture player for manga/comic chapters using [TextureView] and [MediaPlayer].
 */
@SuppressLint("ViewConstructor")
class ReaderVideoView(
    context: Context,
    private val isWebtoon: Boolean,
) : FrameLayout(context) {

    private var scope: CoroutineScope = MainScope()
    private var loadJob: Job? = null
    private var progressJob: Job? = null

    private var currentPage: ReaderPage? = null
    private var resolvedSource: VideoMediaSource? = null
    private var usedFallbackFile = false
    private var hasNotifiedLoaded = false

    private var mediaPlayer: MediaPlayer? = null
    private var surface: Surface? = null
    private var isPrepared = false
    private var isPlaybackAllowed = false
    private var isUserPaused = false

    private var videoWidth = 0
    private var videoHeight = 0
    private var durationMs = 0

    var onVideoLoaded: (() -> Unit)? = null
    var onVideoError: ((Throwable?) -> Unit)? = null
    var onControlPressChange: ((Boolean) -> Unit)? = null

    private val textureView = TextureView(context).apply {
        layoutParams = LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT, Gravity.CENTER)
    }

    private val centerPauseBadge = ImageView(context).apply {
        setImageResource(R.drawable.ic_reader_play_24)
        scaleType = ImageView.ScaleType.CENTER
        background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(0x99101218.toInt())
        }
        imageTintList = ColorStateList.valueOf(Color.WHITE)
        val size = 56.dpToPx
        layoutParams = LayoutParams(size, size, Gravity.CENTER)
        isVisible = false
    }

    private val progressBar = ProgressBar(
        context,
        null,
        android.R.attr.progressBarStyleHorizontal,
    ).apply {
        max = PROGRESS_MAX
        progress = 0
        progressTintList = ColorStateList.valueOf(0xE6FFFFFF.toInt())
        progressBackgroundTintList = ColorStateList.valueOf(0x33FFFFFF)
        isClickable = false
        isFocusable = false
        layoutParams = LayoutParams(LayoutParams.MATCH_PARENT, 3.dpToPx, Gravity.BOTTOM)
    }

    private val playPauseButton = ImageButton(context).apply {
        setImageResource(R.drawable.ic_reader_pause_24)
        background = createButtonBackground()
        imageTintList = ColorStateList.valueOf(Color.WHITE)
        contentDescription = "Play or pause"
        val size = 34.dpToPx
        layoutParams = LinearLayout.LayoutParams(size, size)
        setOnClickListener { toggleUserPause() }
    }

    private val muteButton = ImageButton(context).apply {
        setImageResource(muteIconRes(MotionPlaybackState.isMuted))
        background = createButtonBackground()
        imageTintList = ColorStateList.valueOf(Color.WHITE)
        contentDescription = "Mute or unmute"
        val size = 34.dpToPx
        layoutParams = LinearLayout.LayoutParams(size, size)
        setOnClickListener { MotionPlaybackState.toggleMuted() }
    }

    private val timeLabel = TextView(context).apply {
        setTextColor(Color.WHITE)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
        setPadding(6.dpToPx, 0, 8.dpToPx, 0)
        gravity = Gravity.CENTER
        maxLines = 1
        includeFontPadding = false
        layoutParams = LinearLayout.LayoutParams(96.dpToPx, 28.dpToPx)
        text = "MOTION"
    }

    @SuppressLint("ClickableViewAccessibility")
    private val controlsPill = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = 18.dpToPx.toFloat()
            setColor(0xA6101218.toInt())
            setStroke(1.dpToPx, 0x33FFFFFF)
        }
        setPadding(4.dpToPx, 2.dpToPx, 4.dpToPx, 2.dpToPx)
        layoutParams = LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT, Gravity.BOTTOM or Gravity.END)
            .apply {
                setMargins(12.dpToPx, 12.dpToPx, 12.dpToPx, 14.dpToPx)
            }
        addView(playPauseButton)
        addView(muteButton)
        addView(timeLabel)

        val pressInterceptor = OnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    parent?.requestDisallowInterceptTouchEvent(true)
                    onControlPressChange?.invoke(true)
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    onControlPressChange?.invoke(false)
                }
            }
            false
        }
        playPauseButton.setOnTouchListener(pressInterceptor)
        muteButton.setOnTouchListener(pressInterceptor)
    }

    private val muteListener: (Boolean) -> Unit = { muted ->
        post {
            muteButton.setImageResource(muteIconRes(muted))
            applyMuteState()
        }
    }

    private val surfaceListener = object : TextureView.SurfaceTextureListener {
        override fun onSurfaceTextureAvailable(surfaceTexture: SurfaceTexture, width: Int, height: Int) {
            surface?.release()
            surface = Surface(surfaceTexture)
            val player = mediaPlayer
            if (player != null) {
                runCatching { player.setSurface(surface) }
                syncPlaybackState()
            } else if (!isPrepared) {
                resolvedSource?.let(::prepareMediaPlayer)
            }
        }

        override fun onSurfaceTextureSizeChanged(surfaceTexture: SurfaceTexture, width: Int, height: Int) = Unit

        override fun onSurfaceTextureDestroyed(surfaceTexture: SurfaceTexture): Boolean {
            pauseInternal()
            runCatching { mediaPlayer?.setSurface(null) }
            surface?.release()
            surface = null
            return true
        }

        override fun onSurfaceTextureUpdated(surfaceTexture: SurfaceTexture) = Unit
    }

    init {
        isClickable = false
        isFocusable = false
        addView(textureView)
        addView(centerPauseBadge)
        addView(progressBar)
        addView(controlsPill)
        textureView.surfaceTextureListener = surfaceListener
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        MotionPlaybackState.addListener(muteListener)
        muteButton.setImageResource(muteIconRes(MotionPlaybackState.isMuted))
        if (!scope.isActive) {
            scope = MainScope()
        }
        syncPlaybackState()
    }

    override fun onDetachedFromWindow() {
        MotionPlaybackState.removeListener(muteListener)
        onControlPressChange?.invoke(false)
        pauseInternal()
        super.onDetachedFromWindow()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val availableWidth = MeasureSpec.getSize(widthMeasureSpec)
        val availableHeight = MeasureSpec.getSize(heightMeasureSpec)

        if (isWebtoon) {
            val targetWidth = availableWidth.coerceAtLeast(1)
            val targetHeight = if (videoWidth > 0 && videoHeight > 0) {
                (targetWidth.toFloat() * videoHeight.toFloat() / videoWidth.toFloat())
                    .roundToInt()
                    .coerceAtLeast(1)
            } else {
                (targetWidth * 9f / 16f).roundToInt().coerceAtLeast(1)
            }
            updateTextureLayoutParams(targetWidth, targetHeight)
            super.onMeasure(
                MeasureSpec.makeMeasureSpec(targetWidth, MeasureSpec.EXACTLY),
                MeasureSpec.makeMeasureSpec(targetHeight, MeasureSpec.EXACTLY),
            )
        } else {
            val containerWidth = if (availableWidth > 0) availableWidth else resources.displayMetrics.widthPixels
            val containerHeight = if (availableHeight > 0) availableHeight else resources.displayMetrics.heightPixels
            if (videoWidth > 0 && videoHeight > 0) {
                val scale = min(
                    containerWidth.toFloat() / videoWidth.toFloat(),
                    containerHeight.toFloat() / videoHeight.toFloat(),
                )
                val fittedW = (videoWidth * scale).roundToInt().coerceAtLeast(1)
                val fittedH = (videoHeight * scale).roundToInt().coerceAtLeast(1)
                updateTextureLayoutParams(fittedW, fittedH)
            } else {
                updateTextureLayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT)
            }
            super.onMeasure(widthMeasureSpec, heightMeasureSpec)
        }
    }

    fun applyColorFilter(filter: ColorFilter?) {
        textureView.setLayerType(
            if (filter == null) LAYER_TYPE_NONE else LAYER_TYPE_HARDWARE,
            filter?.let { Paint().apply { colorFilter = it } },
        )
    }

    fun bind(page: ReaderPage) {
        if (currentPage === page && (mediaPlayer != null || loadJob?.isActive == true)) {
            syncPlaybackState()
            return
        }

        releaseMediaPlayerOnly()
        loadJob?.cancel()
        if (!scope.isActive) {
            scope = MainScope()
        }

        currentPage = page
        resolvedSource = null
        usedFallbackFile = false
        hasNotifiedLoaded = false
        isPrepared = false
        isUserPaused = false
        videoWidth = 0
        videoHeight = 0
        durationMs = 0
        if (isAttachedToWindow) {
            MotionPlaybackState.addListener(muteListener)
            muteButton.setImageResource(muteIconRes(MotionPlaybackState.isMuted))
        }
        updateUiControls()

        loadJob = scope.launch {
            try {
                val source = ReaderMotionCache.resolveVideoSource(context, page)
                val meta = withContext(Dispatchers.IO) { probeMetadata(context, source) }
                if (!isActive || currentPage !== page) return@launch

                resolvedSource = source
                if (meta != null) {
                    if (meta.width > 0 && meta.height > 0) {
                        videoWidth = meta.width
                        videoHeight = meta.height
                        requestLayout()
                    }
                    if (meta.durationMs > 0) {
                        durationMs = meta.durationMs
                    }
                }
                updateUiControls()

                if (textureView.isAvailable) {
                    prepareMediaPlayer(source)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                logcat(LogPriority.ERROR, e) { "Failed to resolve motion page ${page.number}" }
                if (!hasNotifiedLoaded) {
                    onVideoError?.invoke(e)
                }
            }
        }
    }

    fun setPlaybackAllowed(allowed: Boolean) {
        if (isPlaybackAllowed == allowed) return
        isPlaybackAllowed = allowed
        syncPlaybackState()
    }

    fun release() {
        MotionPlaybackState.removeListener(muteListener)
        onControlPressChange?.invoke(false)
        loadJob?.cancel()
        loadJob = null
        releaseMediaPlayerOnly()
        currentPage = null
        resolvedSource = null
        isPlaybackAllowed = false
        isUserPaused = false
        hasNotifiedLoaded = false
        videoWidth = 0
        videoHeight = 0
        durationMs = 0
        scope.cancel()
        scope = MainScope()
    }

    private fun prepareMediaPlayer(source: VideoMediaSource) {
        val activeSurface = surface ?: return
        releaseMediaPlayerOnly()

        val player = MediaPlayer()
        mediaPlayer = player
        isPrepared = false

        try {
            player.setAudioAttributes(
                AudioAttributes.Builder()
                    .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE)
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .build(),
            )
            player.setSurface(activeSurface)
            player.isLooping = true

            when (source) {
                is VideoMediaSource.ContentUri -> player.setDataSource(context, source.uri)
                is VideoMediaSource.LocalFile -> {
                    FileInputStream(source.file).use { fis ->
                        player.setDataSource(fis.fd)
                    }
                }
            }

            player.setOnVideoSizeChangedListener { _, w, h ->
                if (w > 0 && h > 0 && (w != videoWidth || h != videoHeight)) {
                    videoWidth = w
                    videoHeight = h
                    requestLayout()
                }
            }

            player.setOnSeekCompleteListener { mp ->
                if (mediaPlayer === mp) {
                    syncPlaybackState()
                }
            }

            player.setOnPreparedListener { mp ->
                if (mediaPlayer !== mp) return@setOnPreparedListener
                isPrepared = true
                if (mp.videoWidth > 0 && mp.videoHeight > 0) {
                    videoWidth = mp.videoWidth
                    videoHeight = mp.videoHeight
                    requestLayout()
                }
                if (mp.duration > 0) {
                    durationMs = mp.duration
                }
                applyMuteState()
                notifyVideoLoadedOnce()
                val shouldStartNow = isPlaybackAllowed && !isUserPaused && surface != null && isAttachedToWindow
                if (shouldStartNow) {
                    syncPlaybackState()
                } else {
                    // Reveal first frame immediately when preloaded offscreen.
                    runCatching { mp.seekTo(0) }
                    updateUiControls()
                }
            }

            player.setOnErrorListener { mp, what, extra ->
                if (mediaPlayer !== mp) return@setOnErrorListener true
                if (source is VideoMediaSource.ContentUri && !usedFallbackFile) {
                    fallbackToTempFile(source)
                    return@setOnErrorListener true
                }
                isPrepared = false
                progressJob?.cancel()
                val error = IllegalStateException("MediaPlayer failed (what=$what, extra=$extra)")
                logcat(LogPriority.ERROR, error)
                if (!hasNotifiedLoaded) {
                    onVideoError?.invoke(error)
                }
                true
            }

            player.prepareAsync()
        } catch (e: Throwable) {
            if (source is VideoMediaSource.ContentUri && !usedFallbackFile) {
                fallbackToTempFile(source)
                return
            }
            logcat(LogPriority.ERROR, e) { "MediaPlayer setup failed" }
            releaseMediaPlayerOnly()
            if (!hasNotifiedLoaded) {
                onVideoError?.invoke(e)
            }
        }
    }

    private fun fallbackToTempFile(source: VideoMediaSource.ContentUri) {
        usedFallbackFile = true
        releaseMediaPlayerOnly()
        loadJob?.cancel()
        loadJob = scope.launch {
            try {
                val file = source.fallbackFileProvider()
                val fileSource = VideoMediaSource.LocalFile(file)
                resolvedSource = fileSource
                if (isActive && textureView.isAvailable) {
                    prepareMediaPlayer(fileSource)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                if (!hasNotifiedLoaded) {
                    onVideoError?.invoke(e)
                }
            }
        }
    }

    private fun releaseMediaPlayerOnly() {
        progressJob?.cancel()
        progressJob = null
        isPrepared = false
        mediaPlayer?.let { mp ->
            runCatching { mp.setOnPreparedListener(null) }
            runCatching { mp.setOnVideoSizeChangedListener(null) }
            runCatching { mp.setOnErrorListener(null) }
            runCatching {
                if (mp.isPlaying) mp.stop()
            }
            runCatching { mp.setSurface(null) }
            runCatching { mp.reset() }
            runCatching { mp.release() }
        }
        mediaPlayer = null
    }

    private fun toggleUserPause() {
        isUserPaused = !isUserPaused
        syncPlaybackState()
    }

    private fun syncPlaybackState() {
        val player = mediaPlayer
        val shouldPlay = isPrepared && isPlaybackAllowed && !isUserPaused && surface != null && isAttachedToWindow
        if (player != null && isPrepared) {
            val currentlyPlaying = runCatching { player.isPlaying }.getOrDefault(false)
            if (shouldPlay && !currentlyPlaying) {
                applyMuteState()
                runCatching { player.start() }
                startProgressLoop()
            } else if (!shouldPlay && currentlyPlaying) {
                runCatching { player.pause() }
                progressJob?.cancel()
            }
        } else if (!shouldPlay) {
            progressJob?.cancel()
        }
        updateUiControls()
    }

    private fun pauseInternal() {
        progressJob?.cancel()
        val player = mediaPlayer
        if (player != null && isPrepared) {
            runCatching {
                if (player.isPlaying) player.pause()
            }
        }
        updateUiControls()
    }

    private fun applyMuteState() {
        val player = mediaPlayer ?: return
        if (!isPrepared) return
        val volume = if (MotionPlaybackState.isMuted) 0f else 1f
        runCatching { player.setVolume(volume, volume) }
    }

    private fun startProgressLoop() {
        progressJob?.cancel()
        progressJob = scope.launch {
            while (isActive) {
                updateTimeAndProgress()
                delay(PROGRESS_POLL_MS)
            }
        }
    }

    private fun updateUiControls() {
        val playing = mediaPlayer?.let { isPrepared && runCatching { it.isPlaying }.getOrDefault(false) } == true
        playPauseButton.setImageResource(
            if (playing) R.drawable.ic_reader_pause_24 else R.drawable.ic_reader_play_24,
        )
        centerPauseBadge.isVisible = isUserPaused && isPrepared
        updateTimeAndProgress()
    }

    private fun updateTimeAndProgress() {
        val player = mediaPlayer
        val duration = if (durationMs > 0) {
            durationMs
        } else if (player != null && isPrepared) {
            runCatching { player.duration }.getOrDefault(0).coerceAtLeast(0)
        } else {
            0
        }
        val position = if (player != null && isPrepared) {
            runCatching { player.currentPosition }.getOrDefault(0).coerceIn(0, duration.coerceAtLeast(1))
        } else {
            0
        }

        if (duration > 0) {
            progressBar.progress = ((position.toLong() * PROGRESS_MAX) / duration).toInt().coerceIn(0, PROGRESS_MAX)
            timeLabel.text = "${formatDuration(position)} / ${formatDuration(duration)}"
        } else {
            progressBar.progress = 0
            timeLabel.text = "MOTION"
        }
    }

    private fun updateTextureLayoutParams(targetWidth: Int, targetHeight: Int) {
        val params = textureView.layoutParams as? LayoutParams ?: return
        if (params.width != targetWidth || params.height != targetHeight || params.gravity != Gravity.CENTER) {
            params.width = targetWidth
            params.height = targetHeight
            params.gravity = Gravity.CENTER
            textureView.layoutParams = params
        }
    }

    private fun notifyVideoLoadedOnce() {
        if (!hasNotifiedLoaded) {
            hasNotifiedLoaded = true
            onVideoLoaded?.invoke()
        }
    }

    private data class VideoMetadata(
        val width: Int,
        val height: Int,
        val durationMs: Int,
    )

    private fun probeMetadata(context: Context, source: VideoMediaSource): VideoMetadata? {
        val retriever = MediaMetadataRetriever()
        return try {
            when (source) {
                is VideoMediaSource.ContentUri -> retriever.setDataSource(context, source.uri)
                is VideoMediaSource.LocalFile -> retriever.setDataSource(source.file.absolutePath)
            }
            val rawW = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: 0
            val rawH = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: 0
            val rotation = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)
                ?.toIntOrNull() ?: 0
            val dur = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toIntOrNull() ?: 0
            val (w, h) = if (rotation % 180 != 0) rawH to rawW else rawW to rawH
            VideoMetadata(width = w, height = h, durationMs = dur)
        } catch (_: Throwable) {
            null
        } finally {
            runCatching { retriever.release() }
        }
    }

    private fun createButtonBackground(): GradientDrawable = GradientDrawable().apply {
        shape = GradientDrawable.OVAL
        setColor(0x00000000)
    }

    private fun muteIconRes(muted: Boolean): Int =
        if (muted) R.drawable.ic_reader_volume_off_24 else R.drawable.ic_reader_volume_up_24

    private fun formatDuration(ms: Int): String {
        val totalSeconds = (ms / 1000).coerceAtLeast(0)
        val minutes = totalSeconds / 60
        val seconds = totalSeconds % 60
        return String.format(Locale.US, "%d:%02d", minutes, seconds)
    }
}

private const val PROGRESS_MAX = 1000
private const val PROGRESS_POLL_MS = 250L

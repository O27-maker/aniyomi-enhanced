package eu.kanade.tachiyomi.ui.reader.viewer

import android.content.Context
import android.graphics.PointF
import android.graphics.RectF
import android.graphics.drawable.Animatable
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.util.AttributeSet
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.widget.FrameLayout
import androidx.annotation.AttrRes
import androidx.annotation.CallSuper
import androidx.annotation.StyleRes
import androidx.appcompat.widget.AppCompatImageView
import androidx.core.os.postDelayed
import androidx.core.view.isVisible
import coil3.BitmapImage
import coil3.asDrawable
import coil3.dispose
import coil3.imageLoader
import coil3.request.CachePolicy
import coil3.request.Disposable
import coil3.request.ImageRequest
import coil3.request.crossfade
import coil3.size.Precision
import coil3.size.ViewSizeResolver
import com.davemorrissey.labs.subscaleview.ImageSource
import com.davemorrissey.labs.subscaleview.SubsamplingScaleImageView
import com.davemorrissey.labs.subscaleview.SubsamplingScaleImageView.EASE_IN_OUT_QUAD
import com.davemorrissey.labs.subscaleview.SubsamplingScaleImageView.EASE_OUT_QUAD
import com.davemorrissey.labs.subscaleview.SubsamplingScaleImageView.SCALE_TYPE_CENTER_INSIDE
import com.github.chrisbanes.photoview.PhotoView
import eu.kanade.domain.base.BasePreferences
import eu.kanade.tachiyomi.data.coil.cropBorders
import eu.kanade.tachiyomi.data.coil.customDecoder
import eu.kanade.tachiyomi.ui.reader.viewer.webtoon.WebtoonSubsamplingImageView
import eu.kanade.tachiyomi.util.system.animatorDurationScale
import eu.kanade.tachiyomi.util.view.isVisibleOnScreen
import okio.BufferedSource
import tachiyomi.core.common.util.system.ImageUtil
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get

/**
 * A wrapper view for showing page image.
 *
 * Animated image will be drawn by [PhotoView] while [SubsamplingScaleImageView] will take non-animated image.
 *
 * @param isWebtoon if true, [WebtoonSubsamplingImageView] will be used instead of [SubsamplingScaleImageView]
 * and [AppCompatImageView] will be used instead of [PhotoView]
 */
open class ReaderPageImageView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    @AttrRes defStyleAttrs: Int = 0,
    @StyleRes defStyleRes: Int = 0,
    private val isWebtoon: Boolean = false,
) : FrameLayout(context, attrs, defStyleAttrs, defStyleRes) {

    private val alwaysDecodeLongStripWithSSIV by lazy {
        Injekt.get<BasePreferences>().alwaysDecodeLongStripWithSSIV().get()
    }

    private var pageView: View? = null
    private var imageContentVisible = true
    private var spreadColumnIsLeft: Boolean? = null

    private var config: Config? = null

    /** Suppress only the second tap in a double-tap gesture; pinch events still pass through. */
    private fun configureDoubleTapZoom(enabled: Boolean) {
        val imageView = pageView as? SubsamplingScaleImageView ?: return
        if (enabled) {
            imageView.setOnTouchListener(null)
            return
        }

        imageView.setOnTouchListener(object : View.OnTouchListener {
            private var suppressGesture = false
            private val detector = GestureDetector(
                context,
                object : GestureDetector.SimpleOnGestureListener() {
                    override fun onDoubleTap(e: MotionEvent): Boolean {
                        suppressGesture = true
                        return true
                    }
                },
            )

            override fun onTouch(view: View, event: MotionEvent): Boolean {
                detector.onTouchEvent(event)
                if (!suppressGesture) return false
                if (event.actionMasked == MotionEvent.ACTION_UP ||
                    event.actionMasked == MotionEvent.ACTION_CANCEL
                ) {
                    suppressGesture = false
                }
                return true
            }
        })
    }

    /** Active Coil request, released when this page holder is recycled. */
    private var imageRequest: Disposable? = null

    /** Invalidates callbacks that outlive the request or page-view lifecycle that created them. */
    private var imageRequestGeneration = 0L
    private var landscapeZoomHandler: android.os.Handler? = null
    private var landscapeZoomRunnable: Runnable? = null

    private fun cancelLandscapeZoom() {
        landscapeZoomRunnable?.let { landscapeZoomHandler?.removeCallbacks(it) }
        landscapeZoomRunnable = null
        landscapeZoomHandler = null
    }

    private fun beginImageRequest(): Long {
        cancelLandscapeZoom()
        imageRequest?.dispose()
        imageRequest = null
        imageRequestGeneration += 1
        return imageRequestGeneration
    }

    /**
     * Keep animated pages from running while their pager holder is detached.
     * The drawable itself remains attached to the image view so zoom and decoded
     * image state are preserved when a Spread holder is reattached.
     */
    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        (pageView as? AppCompatImageView)?.drawable
            ?.let { it as? Animatable }
            ?.start()
    }

    override fun onDetachedFromWindow() {
        cancelLandscapeZoom()
        (pageView as? AppCompatImageView)?.drawable
            ?.let { it as? Animatable }
            ?.stop()
        super.onDetachedFromWindow()
    }

    /** Show or hide decoded pixels while retaining the loading overlay and image state. */
    fun setImageContentVisible(visible: Boolean) {
        imageContentVisible = visible
        // INVISIBLE keeps the image view measured so SubsamplingScaleImageView can
        // decode and become ready while a Spread pair waits for its partner.
        pageView?.visibility = if (visible) View.VISIBLE else View.INVISIBLE
    }

    /** Align fitted page pixels toward the center seam without cropping or enlarging the page. */
    fun setSpreadColumn(isLeft: Boolean?) {
        spreadColumnIsLeft = isLeft
        post { updateSpreadImageAlignment() }
    }

    private fun updateSpreadImageAlignment() {
        val imageView = pageView as? SubsamplingScaleImageView ?: return
        val isLeft = spreadColumnIsLeft
        if (isLeft == null) {
            imageView.translationX = 0f
            return
        }
        if (!imageView.isReady || imageView.width <= 0) return
        val displayedWidth = imageView.sWidth * imageView.scale
        val horizontalInset = ((imageView.width - displayedWidth) / 2f).coerceAtLeast(0f)
        imageView.translationX = if (isLeft) horizontalInset else -horizontalInset
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        updateSpreadImageAlignment()
    }

    var onImageLoaded: (() -> Unit)? = null
    var onImageLoadError: (() -> Unit)? = null
    var onScaleChanged: ((newScale: Float) -> Unit)? = null
    var onViewClicked: (() -> Unit)? = null

    /**
     * For automatic background. Will be set as background color when [onImageLoaded] is called.
     */
    var pageBackground: Drawable? = null

    @CallSuper
    open fun onImageLoaded() {
        updateSpreadImageAlignment()
        onImageLoaded?.invoke()
        background = pageBackground
    }

    @CallSuper
    open fun onImageLoadError() {
        onImageLoadError?.invoke()
    }

    @CallSuper
    open fun onScaleChanged(newScale: Float) {
        updateSpreadImageAlignment()
        onScaleChanged?.invoke(newScale)
    }

    @CallSuper
    open fun onViewClicked() {
        onViewClicked?.invoke()
    }

    open fun onPageSelected(forward: Boolean) {
        val requestGeneration = imageRequestGeneration
        with(pageView as? SubsamplingScaleImageView) {
            if (this == null) return
            if (isReady) {
                landscapeZoom(forward)
            } else {
                setOnImageEventListener(
                    object : SubsamplingScaleImageView.DefaultOnImageEventListener() {
                        override fun onReady() {
                            if (imageRequestGeneration == requestGeneration) {
                                setupZoom(config)
                                landscapeZoom(forward)
                                this@ReaderPageImageView.onImageLoaded()
                            }
                        }

                        override fun onImageLoadError(e: Exception) {
                            if (imageRequestGeneration == requestGeneration) {
                                this@ReaderPageImageView.onImageLoadError()
                            }
                        }
                    },
                )
            }
        }
    }

    private fun SubsamplingScaleImageView.landscapeZoom(forward: Boolean) {
        if (config != null &&
            config!!.landscapeZoom &&
            config!!.minimumScaleType == SCALE_TYPE_CENTER_INSIDE &&
            sWidth > sHeight &&
            scale == minScale
        ) {
            val targetHandler = handler ?: return
            val requestGeneration = imageRequestGeneration
            cancelLandscapeZoom()
            val runnable = Runnable {
                landscapeZoomRunnable = null
                landscapeZoomHandler = null
                if (
                    imageRequestGeneration == requestGeneration &&
                    pageView === this &&
                    isAttachedToWindow &&
                    isReady
                ) {
                    val point = when (config!!.zoomStartPosition) {
                        ZoomStartPosition.LEFT -> if (forward) {
                            PointF(0F, 0F)
                        } else {
                            PointF(sWidth.toFloat(), 0F)
                        }
                        ZoomStartPosition.RIGHT -> if (forward) {
                            PointF(sWidth.toFloat(), 0F)
                        } else {
                            PointF(0F, 0F)
                        }
                        ZoomStartPosition.CENTER -> center
                    }

                    val targetScale = height.toFloat() / sHeight.toFloat()
                    animateScaleAndCenter(targetScale, point)
                        ?.withDuration(500)
                        ?.withEasing(EASE_IN_OUT_QUAD)
                        ?.withInterruptible(true)
                        ?.start()
                }
            }
            landscapeZoomHandler = targetHandler
            landscapeZoomRunnable = runnable
            targetHandler.postDelayed(runnable, 500)
        }
    }

    /**
     * Returns the decoded page orientation for Spread eligibility.
     *
     * A null result means the image is not decoded yet or has no reliable intrinsic
     * dimensions. Callers must treat that state as ineligible until a later layout pass;
     * never guess from the screen bounds or the reader page index.
     */
    fun isPortraitImage(maxPortraitAspectRatio: Float? = null): Boolean? {
        val dimensions = when (val view = pageView) {
            is SubsamplingScaleImageView -> {
                if (!view.isReady) return null
                view.sWidth to view.sHeight
            }
            is AppCompatImageView -> {
                val drawable = view.drawable ?: return null
                drawable.intrinsicWidth to drawable.intrinsicHeight
            }
            else -> return null
        }
        val (imageWidth, imageHeight) = dimensions
        if (imageWidth <= 0 || imageHeight <= 0) return null
        if (maxPortraitAspectRatio != null && imageHeight.toFloat() / imageWidth > maxPortraitAspectRatio) return false
        return imageWidth < imageHeight
    }

    /** Captures user zoom and pan before a page holder is recycled. */
    fun captureZoomState(): ImageZoomState? {
        return when (val view = pageView) {
            is SubsamplingScaleImageView -> {
                if (!view.isReady || view.scale <= view.minScale) {
                    null
                } else {
                    val center = view.center ?: return null
                    // Preserve zoom relative to the fit scale so the same page remains
                    // equally zoomed when moving between full-width and half-width Spread slots.
                    ImageZoomState(view.scale / view.minScale, center.x, center.y, relativeToMinScale = true)
                }
            }
            is PhotoView -> {
                if (view.scale <= 1F) null else ImageZoomState(view.scale)
            }
            else -> null
        }
    }

    fun restoreZoomState(state: ImageZoomState) {
        // Page selection can schedule automatic landscape zoom before the image-loaded
        // callback restores the user's state. Cancel that delayed animation so it cannot
        // overwrite the restored scale or pan position half a second later.
        cancelLandscapeZoom()
        when (val view = pageView) {
            is SubsamplingScaleImageView -> {
                if (view.isReady && state.centerX != null && state.centerY != null) {
                    val targetScale = if (state.relativeToMinScale) {
                        view.minScale * state.scale
                    } else {
                        state.scale
                    }
                    view.setScaleAndCenter(
                        targetScale.coerceIn(view.minScale, view.maxScale),
                        PointF(state.centerX, state.centerY),
                    )
                }
            }
            is PhotoView -> view.setScale(state.scale.coerceAtLeast(1F), true)
        }
    }

    data class ImageZoomState(
        val scale: Float,
        val centerX: Float? = null,
        val centerY: Float? = null,
        val relativeToMinScale: Boolean = false,
    )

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
            prepareAnimatedImageView()
            setAnimatedImage(source, config)
        } else {
            prepareNonAnimatedImageView()
            setNonAnimatedImage(source, config)
        }
    }

    private fun releasePageView() {
        pageView?.let {
            when (it) {
                is SubsamplingScaleImageView -> {
                    // Image-event listeners capture this wrapper and the page request that
                    // installed them. Drop them before recycling or reusing the child view.
                    it.setOnImageEventListener(null)
                    it.recycle()
                }
                is AppCompatImageView -> {
                    // Stop animated pages before Coil clears the drawable during recycling.
                    (it.drawable as? Animatable)?.stop()
                    it.dispose()
                }
            }
            it.isVisible = false
        }
    }

    fun recycle() {
        beginImageRequest()
        releasePageView()
    }

    /**
     * Permanently release this wrapper when its owning pager holder is destroyed.
     * Unlike [recycle], this also drops the child view and callbacks that may retain
     * the wrapper or its owning viewer.
     */
    fun disposePermanently() {
        // Stop animation before recycle() releases the image view and its drawable.
        (pageView as? AppCompatImageView)?.drawable
            ?.let { it as? Animatable }
            ?.stop()
        recycle()
        pageView?.apply {
            setOnClickListener(null)
            when (this) {
                is SubsamplingScaleImageView -> {
                    setOnImageEventListener(null)
                    setOnStateChangedListener(null)
                }
                is PhotoView -> {
                    setOnScaleChangeListener(null)
                    setOnDoubleTapListener(null)
                    setImageDrawable(null)
                }
                is AppCompatImageView -> setImageDrawable(null)
            }
            removeView(this)
        }
        pageView = null
        config = null
        pageBackground = null
        background = null
        onImageLoaded = null
        onImageLoadError = null
        onScaleChanged = null
        onViewClicked = null
    }

    /**
     * Check if the image can be panned to the left
     */
    fun canPanLeft(): Boolean = canPan { it.left }

    /**
     * Check if the image can be panned to the right
     */
    fun canPanRight(): Boolean = canPan { it.right }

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
        pan { center, view -> center.also { it.x -= view.width / view.scale } }
    }

    /**
     * Pans the image to the right by a screen's width worth.
     */
    fun panRight() {
        pan { center, view -> center.also { it.x += view.width / view.scale } }
    }

    /**
     * Pans the image.
     * @param fn a function that computes the new center of the image
     */
    private fun pan(fn: (PointF, SubsamplingScaleImageView) -> PointF) {
        (pageView as? SubsamplingScaleImageView)?.let { view ->

            val target = fn(view.center ?: return, view)
            view.animateCenter(target)
                ?.withEasing(EASE_OUT_QUAD)
                ?.withDuration(250)
                ?.withInterruptible(true)
                ?.start()
        }
    }

    private fun prepareNonAnimatedImageView() {
        if (pageView is SubsamplingScaleImageView) {
            configureDoubleTapZoom(config?.doubleTapZoomEnabled != false)
            return
        }
        // Invalidate callbacks before recycling a view of the previous image type.
        beginImageRequest()
        releasePageView()
        removeView(pageView)

        pageView = if (isWebtoon) {
            WebtoonSubsamplingImageView(context)
        } else {
            SubsamplingScaleImageView(context)
        }.apply {
            setMaxTileSize(ImageUtil.hardwareBitmapThreshold)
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
        pageView?.visibility = if (imageContentVisible) View.VISIBLE else View.INVISIBLE
        configureDoubleTapZoom(config?.doubleTapZoomEnabled != false)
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

    private fun setNonAnimatedImage(
        data: Any,
        config: Config,
    ) = (pageView as? SubsamplingScaleImageView)?.apply {
        val requestGeneration = beginImageRequest()
        setDoubleTapZoomDuration(config.zoomDuration.getSystemScaledDuration())
        setMinimumScaleType(config.minimumScaleType)
        setMinimumDpi(1) // Just so that very small image will be fit for initial load
        setCropBorders(config.cropBorders)
        setOnImageEventListener(
            object : SubsamplingScaleImageView.DefaultOnImageEventListener() {
                override fun onReady() {
                    if (imageRequestGeneration == requestGeneration) {
                        setupZoom(config)
                        if (isVisibleOnScreen()) landscapeZoom(true)
                        this@ReaderPageImageView.onImageLoaded()
                    }
                }

                override fun onImageLoadError(e: Exception) {
                    if (imageRequestGeneration == requestGeneration) {
                        this@ReaderPageImageView.onImageLoadError()
                    }
                }
            },
        )

        when (data) {
            is BitmapDrawable -> {
                setImage(ImageSource.bitmap(data.bitmap))
                visibility = if (imageContentVisible) View.VISIBLE else View.INVISIBLE
            }
            is BufferedSource -> {
                if (!isWebtoon || alwaysDecodeLongStripWithSSIV) {
                    setHardwareConfig(ImageUtil.canUseHardwareBitmap(data))
                    setImage(ImageSource.inputStream(data.inputStream()))
                    visibility = if (imageContentVisible) View.VISIBLE else View.INVISIBLE
                    return@apply
                }

                ImageRequest.Builder(context)
                    .data(data)
                    .memoryCachePolicy(CachePolicy.DISABLED)
                    .diskCachePolicy(CachePolicy.DISABLED)
                    .target(
                        onSuccess = { result ->
                            if (imageRequestGeneration == requestGeneration) {
                                val image = result as BitmapImage
                                setImage(ImageSource.bitmap(image.bitmap))
                                isVisible = imageContentVisible
                            }
                        },
                        onError = {
                            if (imageRequestGeneration == requestGeneration) {
                                onImageLoadError()
                            }
                        },
                    )
                    .size(ViewSizeResolver(this@ReaderPageImageView))
                    .precision(Precision.INEXACT)
                    // The decoded bitmap is handed to SSIV, which applies cropBorders itself.
                    // Cropping in Coil as well would apply the same border crop twice and can
                    // remove real page content on images with uneven margins.
                    .cropBorders(false)
                    .customDecoder(true)
                    .crossfade(false)
                    .build()
                    .let { request ->
                        imageRequest = context.imageLoader.enqueue(request)
                    }
            }
            else -> {
                throw IllegalArgumentException("Not implemented for class ${data::class.simpleName}")
            }
        }
    }

    private fun prepareAnimatedImageView() {
        if (pageView is AppCompatImageView) return
        // Invalidate callbacks before disposing a view of the previous image type.
        beginImageRequest()
        releasePageView()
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
                            if (this@ReaderPageImageView.config?.doubleTapZoomEnabled != false) {
                                if (scale > 1F) {
                                    setScale(1F, e.x, e.y, true)
                                } else {
                                    setScale(2F, e.x, e.y, true)
                                }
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
        addView(pageView, MATCH_PARENT, MATCH_PARENT)
        pageView?.isVisible = imageContentVisible
    }

    private fun setAnimatedImage(
        data: Any,
        config: Config,
    ) = (pageView as? AppCompatImageView)?.apply {
        if (this is PhotoView) {
            setZoomTransitionDuration(config.zoomDuration.getSystemScaledDuration())
        }

        val requestGeneration = beginImageRequest()
        val request = ImageRequest.Builder(context)
            .data(data)
            .memoryCachePolicy(CachePolicy.DISABLED)
            .diskCachePolicy(CachePolicy.DISABLED)
            .target(
                onSuccess = { result ->
                    if (imageRequestGeneration == requestGeneration) {
                        val drawable = result.asDrawable(context.resources)
                        setImageDrawable(drawable)
                        if (isAttachedToWindow) (drawable as? Animatable)?.start()
                        isVisible = imageContentVisible
                        this@ReaderPageImageView.onImageLoaded()
                    }
                },
                onError = {
                    if (imageRequestGeneration == requestGeneration) {
                        this@ReaderPageImageView.onImageLoadError()
                    }
                },
            )
            .crossfade(false)
            .build()
        imageRequest = context.imageLoader.enqueue(request)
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
        val doubleTapZoomEnabled: Boolean = true,
    )

    enum class ZoomStartPosition {
        LEFT,
        CENTER,
        RIGHT,
    }
}

private const val MAX_ZOOM_SCALE = 5F

package eu.kanade.tachiyomi.ui.reader.viewer.pager

import android.annotation.SuppressLint
import android.content.Context
import android.view.LayoutInflater
import androidx.core.view.isVisible
import com.davemorrissey.labs.subscaleview.SubsamplingScaleImageView.SCALE_TYPE_CENTER_INSIDE
import eu.kanade.tachiyomi.databinding.ReaderErrorBinding
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.ui.reader.model.InsertPage
import eu.kanade.tachiyomi.ui.reader.model.ReaderPage
import eu.kanade.tachiyomi.ui.reader.setting.DualPagePresentationMode
import eu.kanade.tachiyomi.ui.reader.viewer.ReaderPageImageView
import eu.kanade.tachiyomi.ui.reader.viewer.ReaderProgressIndicator
import eu.kanade.tachiyomi.ui.webview.WebViewActivity
import eu.kanade.tachiyomi.widget.ViewPagerAdapter
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.supervisorScope
import logcat.LogPriority
import okio.Buffer
import okio.BufferedSource
import tachiyomi.core.common.util.lang.launchIO
import tachiyomi.core.common.util.lang.withIOContext
import tachiyomi.core.common.util.lang.withUIContext
import tachiyomi.core.common.util.system.ImageUtil
import tachiyomi.core.common.util.system.logcat

/**
 * View of the ViewPager that contains a page of a chapter.
 */
@SuppressLint("ViewConstructor")
class PagerPageHolder(
    readerThemedContext: Context,
    val viewer: PagerViewer,
    val page: ReaderPage,
) : ReaderPageImageView(readerThemedContext), ViewPagerAdapter.PositionableView {
    override val item
        get() = page

    /** Decoded orientation used by Spread; null means the image is not ready yet. */
    val isPortraitForSpread: Boolean?
        get() = isPortraitImage(maxPortraitAspectRatio = 2f)

    private var progressIndicator: ReaderProgressIndicator? = null
    private var errorLayout: ReaderErrorBinding? = null
    private val scope = MainScope()
    private var loadJob: Job? = null
    private var imageRequestStartedForReadyState = false
    private var preserveLoadOnNextDetach = false
    private var disposed = false

    /** Notifies the owning Spread frame when this page has finished loading. */
    private var spreadImageLoadedListener: (() -> Unit)? = null
    private var spreadImageLoadFinished = false

    internal val isImageReadyForSpread: Boolean
        get() = spreadImageLoadFinished

    internal fun setSpreadImageLoadedListener(listener: (() -> Unit)?) {
        spreadImageLoadedListener = listener
    }

    init {
        startLoading()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        traceSpreadLifecycle("HOLDER_ATTACHED")
        startLoading()
    }

    private fun startLoading() {
        if (!disposed && loadJob?.isActive != true) {
            loadJob = scope.launch { loadPageAndProcessStatus() }
        }
    }

    fun dispose() {
        if (disposed) return
        traceSpreadLifecycle("HOLDER_DISPOSED")
        disposed = true
        captureZoomState()?.let { viewer.savePageZoomState(page, it) }
        loadJob?.cancel()
        loadJob = null
        scope.cancel()
        disposePermanently()
        removeErrorLayout()
        progressIndicator?.let(::removeView)
        progressIndicator = null
    }

    /** Keep an in-flight image decode alive while a projection change reparents this cached holder. */
    internal fun preserveLoadOnNextDetach() {
        preserveLoadOnNextDetach = true
    }

    /** Clear an unused preservation request when this holder was not detached by the update. */
    internal fun clearPreservedLoadOnNextDetach() {
        preserveLoadOnNextDetach = false
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onDetachedFromWindow() {
        traceSpreadLifecycle(
            "HOLDER_DETACHED",
            "preserved=$preserveLoadOnNextDetach loadActive=${loadJob?.isActive}",
        )
        super.onDetachedFromWindow()
        if (preserveLoadOnNextDetach) {
            preserveLoadOnNextDetach = false
            return
        }
        loadJob?.cancel()
        loadJob = null
    }

    private fun traceSpreadLifecycle(event: String, detail: String = "") {
        if (viewer.config.dualPagePresentationMode != DualPagePresentationMode.SPREAD) return
        android.util.Log.w(
            "AniyomiSpreadTrace",
            "event=$event chapterId=${page.chapter.chapter.id} pageIndex=${page.index} " +
                "holder=${System.identityHashCode(this)} attached=$isAttachedToWindow " +
                "disposed=$disposed $detail",
        )
    }

    private fun initProgressIndicator() {
        if (progressIndicator == null) {
            progressIndicator = ReaderProgressIndicator(context)
            addView(progressIndicator)
        }
    }

    private suspend fun loadPageAndProcessStatus() {
        val loader = page.chapter.pageLoader ?: return
        supervisorScope {
            launchIO {
                loader.loadPage(page)
            }
            page.statusFlow.collectLatest { state ->
                when (state) {
                    Page.State.QUEUE -> {
                        imageRequestStartedForReadyState = false
                        setQueued()
                    }
                    Page.State.LOAD_PAGE -> {
                        imageRequestStartedForReadyState = false
                        setLoading()
                    }
                    Page.State.DOWNLOAD_IMAGE -> {
                        imageRequestStartedForReadyState = false
                        setDownloading()
                        page.progressFlow.collectLatest { value ->
                            progressIndicator?.setProgress(value)
                        }
                    }
                    Page.State.READY -> {
                        if (!imageRequestStartedForReadyState) {
                            imageRequestStartedForReadyState = true
                            setImage()
                        }
                    }
                    Page.State.ERROR -> {
                        imageRequestStartedForReadyState = false
                        setError()
                    }
                }
            }
        }
    }

    private fun setQueued() {
        initProgressIndicator()
        progressIndicator?.show()
        removeErrorLayout()
    }

    private fun setLoading() {
        initProgressIndicator()
        progressIndicator?.show()
        removeErrorLayout()
    }

    private fun setDownloading() {
        initProgressIndicator()
        progressIndicator?.show()
        removeErrorLayout()
    }

    private suspend fun setImage() {
        spreadImageLoadFinished = false
        progressIndicator?.setProgress(0)
        val streamFn = page.stream ?: run {
            imageRequestStartedForReadyState = false
            return
        }
        try {
            val (source, isAnimated, background) = withIOContext {
                val source = streamFn().use { process(item, Buffer().readFrom(it)) }
                val isAnimated = ImageUtil.isAnimatedAndSupported(source)
                val background = if (!isAnimated && viewer.config.automaticBackground) {
                    ImageUtil.chooseBackground(context, source.peek().inputStream())
                } else {
                    null
                }
                Triple(source, isAnimated, background)
            }
            val spreadOrientation = if (viewer.config.dualPagePresentationMode == DualPagePresentationMode.SPREAD) {
                withIOContext { ImageUtil.isPortraitPageForSpread(source) }
            } else {
                null
            }
            withUIContext {
                if (disposed) return@withUIContext
                // Resolve Spread grouping before attaching the decoded image to its holder.
                // If orientation changes the projection, ViewPager can move this cached holder
                // into its final single/pair frame before the image becomes visible. Doing this
                // after setImage() causes a visible first-load regrouping flash at chapter edges.
                traceSpreadLifecycle("IMAGE_DECODED", "portrait=$spreadOrientation")
                viewer.onSpreadPageOrientationKnown(page, spreadOrientation)
                setImage(
                    source,
                    isAnimated,
                    Config(
                        zoomDuration = viewer.config.doubleTapAnimDuration,
                        minimumScaleType = if (
                            viewer.config.dualPagePresentationMode ==
                            DualPagePresentationMode.SPREAD
                        ) {
                            SCALE_TYPE_CENTER_INSIDE
                        } else {
                            viewer.config.imageScaleType
                        },
                        cropBorders = viewer.config.imageCropBorders,
                        zoomStartPosition = viewer.config.imageZoomType,
                        landscapeZoom = viewer.config.landscapeZoom,
                        doubleTapZoomEnabled =
                        viewer.config.dualPagePresentationMode != DualPagePresentationMode.SPREAD,
                    ),
                )
                if (!isAnimated) {
                    pageBackground = background
                }
                removeErrorLayout()
            }
        } catch (e: CancellationException) {
            imageRequestStartedForReadyState = false
            throw e
        } catch (e: Throwable) {
            imageRequestStartedForReadyState = false
            logcat(LogPriority.ERROR, e)
            withUIContext {
                if (disposed) return@withUIContext
                setError()
            }
        }
    }

    private fun process(page: ReaderPage, imageSource: BufferedSource): BufferedSource {
        if (viewer.config.dualPagePresentationMode == DualPagePresentationMode.SPREAD) return imageSource
        if (viewer.config.dualPageRotateToFit) {
            return rotateDualPage(imageSource)
        }
        if (!viewer.config.dualPageSplit) {
            return imageSource
        }
        if (page is InsertPage) {
            return splitInHalf(imageSource)
        }
        val isDoublePage = ImageUtil.isWideImage(imageSource)
        if (!isDoublePage) {
            return imageSource
        }
        onPageSplit(page)
        return splitInHalf(imageSource)
    }

    private fun rotateDualPage(imageSource: BufferedSource): BufferedSource {
        val isDoublePage = ImageUtil.isWideImage(imageSource)
        return if (isDoublePage) {
            val rotation = if (viewer.config.dualPageRotateToFitInvert) -90f else 90f
            ImageUtil.rotateImage(imageSource, rotation)
        } else {
            imageSource
        }
    }

    private fun splitInHalf(imageSource: BufferedSource): BufferedSource {
        var side = when {
            viewer is L2RPagerViewer && page is InsertPage -> ImageUtil.Side.RIGHT
            viewer !is L2RPagerViewer && page is InsertPage -> ImageUtil.Side.LEFT
            viewer is L2RPagerViewer && page !is InsertPage -> ImageUtil.Side.LEFT
            viewer !is L2RPagerViewer && page !is InsertPage -> ImageUtil.Side.RIGHT
            else -> error("We should choose a side!")
        }
        if (viewer.config.dualPageInvert) {
            side = when (side) {
                ImageUtil.Side.RIGHT -> ImageUtil.Side.LEFT
                ImageUtil.Side.LEFT -> ImageUtil.Side.RIGHT
            }
        }
        return ImageUtil.splitInHalf(imageSource, side)
    }

    private fun onPageSplit(page: ReaderPage) {
        val newPage = InsertPage(page)
        viewer.onPageSplit(page, newPage)
    }

    private fun setError() {
        progressIndicator?.hide()
        showErrorLayout()
    }

    override fun onImageLoaded() {
        spreadImageLoadFinished = true
        traceSpreadLifecycle("IMAGE_VISIBLE")
        super.onImageLoaded()
        progressIndicator?.hide()
        viewer.restorePageZoomState(page, this)
        viewer.onSpreadPageOrientationReady(page)
        spreadImageLoadedListener?.invoke()
    }

    override fun onImageLoadError() {
        spreadImageLoadFinished = true
        super.onImageLoadError()
        setError()
        spreadImageLoadedListener?.invoke()
    }

    override fun onScaleChanged(newScale: Float) {
        super.onScaleChanged(newScale)
        viewer.activity.hideMenu()
    }

    private fun showErrorLayout(): ReaderErrorBinding {
        if (errorLayout == null) {
            errorLayout = ReaderErrorBinding.inflate(LayoutInflater.from(context), this, true)
            errorLayout?.actionRetry?.viewer = viewer
            errorLayout?.actionRetry?.setOnClickListener {
                page.chapter.pageLoader?.retryPage(page)
            }
        }
        val imageUrl = page.imageUrl
        errorLayout?.actionOpenInWebView?.isVisible = imageUrl != null
        if (imageUrl != null && imageUrl.startsWith("http", true)) {
            errorLayout?.actionOpenInWebView?.viewer = viewer
            errorLayout?.actionOpenInWebView?.setOnClickListener {
                val intent = WebViewActivity.newIntent(context, imageUrl)
                context.startActivity(intent)
            }
        }
        errorLayout?.root?.isVisible = true
        return errorLayout!!
    }

    private fun removeErrorLayout() {
        errorLayout?.actionRetry?.apply {
            setOnClickListener(null)
            viewer = null
        }
        errorLayout?.actionOpenInWebView?.apply {
            setOnClickListener(null)
            viewer = null
        }
        errorLayout?.root?.let(::removeView)
        errorLayout = null
    }
}

package eu.kanade.tachiyomi.ui.reader.viewer.pager

import android.annotation.SuppressLint
import android.content.Context
import android.view.LayoutInflater
import androidx.core.view.isVisible
import eu.kanade.tachiyomi.databinding.ReaderErrorBinding
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.ui.reader.model.InsertPage
import com.davemorrissey.labs.subscaleview.SubsamplingScaleImageView.SCALE_TYPE_FIT_WIDTH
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

    /**
     * Item that identifies this view. Needed by the adapter to not recreate views.
     */
    override val item
        get() = page

    /** Decoded orientation used by Spread; null means the image is not ready yet. */
    val isPortraitForSpread: Boolean?
        get() = isPortraitImage(maxPortraitAspectRatio = 2f)

    /**
     * Loading progress bar to indicate the current progress.
     */
    private var progressIndicator: ReaderProgressIndicator? = null // = ReaderProgressIndicator(readerThemedContext)

    /**
     * Error layout to show when the image fails to load.
     */
    private var errorLayout: ReaderErrorBinding? = null

    private val scope = MainScope()

    /**
     * Job for loading the page and processing changes to the page's status.
     */
    private var loadJob: Job? = null

    /**
     * READY is replayed when a pager holder is reattached. Do not stream and decode
     * the same page again if its existing image request/view is still alive.
     */
    private var imageRequestStartedForReadyState = false

    private var disposed = false

    init {
        startLoading()
    }

    /**
     * A spread container may detach and later reattach an existing holder. Restart its
     * page-state collector in that case; detaching must not permanently disable the holder.
     */
    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        startLoading()
    }

    private fun startLoading() {
        if (!disposed && loadJob?.isActive != true) {
            loadJob = scope.launch { loadPageAndProcessStatus() }
        }
    }

    /**
     * Permanently releases this holder when the pager adapter destroys its view.
     * Detachment alone is not disposal because Spread containers may reattach holders.
     */
    fun dispose() {
        if (disposed) return
        disposed = true
        captureZoomState()?.let { viewer.savePageZoomState(page, it) }
        loadJob?.cancel()
        loadJob = null
        scope.cancel()
        disposePermanently()

        // Drop transient controls that can retain the viewer/activity through click listeners
        // or custom view properties after the adapter permanently destroys this holder.
        removeErrorLayout()
        progressIndicator?.let(::removeView)
        progressIndicator = null
    }

    /**
     * Called when this view is detached from the window. Unsubscribes any active subscription.
     */
    @SuppressLint("ClickableViewAccessibility")
    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        loadJob?.cancel()
        loadJob = null
    }

    private fun initProgressIndicator() {
        if (progressIndicator == null) {
            progressIndicator = ReaderProgressIndicator(context)
            addView(progressIndicator)
        }
    }

    /**
     * Loads the page and processes changes to the page's status.
     *
     * Returns immediately if the page has no PageLoader.
     * Otherwise, this function does not return. It will continue to process status changes until
     * the Job is cancelled.
     */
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

    /**
     * Called when the page is queued.
     */
    private fun setQueued() {
        initProgressIndicator()
        progressIndicator?.show()
        removeErrorLayout()
    }

    /**
     * Called when the page is loading.
     */
    private fun setLoading() {
        initProgressIndicator()
        progressIndicator?.show()
        removeErrorLayout()
    }

    /**
     * Called when the page is downloading.
     */
    private fun setDownloading() {
        initProgressIndicator()
        progressIndicator?.show()
        removeErrorLayout()
    }

    /**
     * Called when the page is ready.
     */
    private suspend fun setImage() {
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
                // A dispatched UI continuation can race with permanent adapter disposal.
                if (disposed) return@withUIContext
                setImage(
                    source,
                    isAnimated,
                    Config(
                        zoomDuration = viewer.config.doubleTapAnimDuration,
                        minimumScaleType = if (viewer.config.dualPagePresentationMode == DualPagePresentationMode.SPREAD) {
                            SCALE_TYPE_FIT_WIDTH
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
                // The orientation callback may rebuild the projection and dispose this holder.
                // Start the image request first so regrouping cannot interrupt this bind.
                viewer.onSpreadPageOrientationKnown(page, spreadOrientation)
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
        // Spread must inspect the original page orientation rather than a legacy
        // dual-page rotate/split result.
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

    /**
     * Called when the page has an error.
     */
    private fun setError() {
        progressIndicator?.hide()
        showErrorLayout()
    }

    override fun onImageLoaded() {
        super.onImageLoaded()
        progressIndicator?.hide()
        // Restore before notifying Spread: the orientation callback may rebuild the
        // projection and dispose this holder as part of regrouping.
        viewer.restorePageZoomState(page, this)
        // Decoded dimensions are now available to a Spread projection. The listener
        // decides whether a safe, anchor-preserving projection rebuild is possible.
        viewer.onSpreadPageOrientationReady(page)
    }

    /**
     * Called when an image fails to decode.
     */
    override fun onImageLoadError() {
        super.onImageLoadError()
        setError()
    }

    /**
     * Called when an image is zoomed in/out.
     */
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
        if (imageUrl != null) {
            if (imageUrl.startsWith("http", true)) {
                errorLayout?.actionOpenInWebView?.viewer = viewer
                errorLayout?.actionOpenInWebView?.setOnClickListener {
                    val intent = WebViewActivity.newIntent(context, imageUrl)
                    context.startActivity(intent)
                }
            }
        }

        errorLayout?.root?.isVisible = true
        return errorLayout!!
    }

    /**
     * Removes the decode error layout from the holder, if found.
     */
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

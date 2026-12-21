package eu.kanade.tachiyomi.ui.reader.viewer.webtoon

import android.view.LayoutInflater
import android.view.ViewGroup
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.FrameLayout
import androidx.core.view.isVisible
import androidx.core.view.updateLayoutParams
import androidx.core.view.updateMargins
import com.davemorrissey.labs.subscaleview.SubsamplingScaleImageView
import eu.kanade.tachiyomi.databinding.ReaderErrorBinding
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.ui.reader.model.ReaderPage
import eu.kanade.tachiyomi.ui.reader.setting.DualPagePresentationMode
import eu.kanade.tachiyomi.ui.reader.viewer.ReaderPageImageView
import eu.kanade.tachiyomi.ui.reader.viewer.ReaderProgressIndicator
import eu.kanade.tachiyomi.ui.webview.WebViewActivity
import eu.kanade.tachiyomi.util.system.dpToPx
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainScope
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
 * Holder of the webtoon reader for a single page of a chapter.
 *
 * @param frame the root view for this holder.
 * @param viewer the webtoon viewer.
 * @constructor creates a new webtoon holder.
 */
class WebtoonPageHolder(
    private val frame: ReaderPageImageView,
    viewer: WebtoonViewer,
    private val hostRecycler: WebtoonRecyclerView = viewer.recycler,
    private val isSpreadHost: Boolean = false,
) : WebtoonBaseHolder(frame, viewer) {

    /**
     * Loading progress bar to indicate the current progress.
     */
    private val progressIndicator = createProgressIndicator()

    /**
     * Progress bar container. Needed to keep a minimum height size of the holder, otherwise the
     * adapter would create more views to fill the screen, which is not wanted.
     */
    private lateinit var progressContainer: ViewGroup

    /**
     * Error layout to show when the image fails to load.
     */
    private var errorLayout: ReaderErrorBinding? = null

    /**
     * Getter to retrieve the height of the recycler view.
     */
    private val parentHeight
        get() = hostRecycler.height

    /**
     * Page of a chapter.
     */
    private var page: ReaderPage? = null

    /** True when this page occupies one half of a Spread row. */
    private var spreadColumn = false
    private var spreadColumnIsLeft = false
    private var spreadPending = false
    private var spreadImageDecoded = false
    private var spreadImageDimensions: Pair<Int, Int>? = null

    /** Orientation is known from the source header, but pairing waits until pixels are decoded. */
    private var spreadImageOrientation: Boolean? = null
    internal var spreadLayoutHeight: Int = WRAP_CONTENT
        private set

    private val scope = MainScope()

    /**
     * Normal Webtoon pages use the full recycler width for side padding. A Spread
     * column must calculate that padding from its own half-width slot instead.
     */
    internal fun setSpreadColumn(value: Boolean, isLeftColumn: Boolean = false) {
        spreadColumn = value
        spreadColumnIsLeft = isLeftColumn
        refreshLayoutParams()
        updateSpreadLayoutHeight()
    }

    /** Keep provisional pages behind the loading indicator until their pair is resolved. */
    internal fun setSpreadPending(value: Boolean) {
        spreadPending = value
        frame.setImageContentVisible(!value)
        progressContainer.isVisible = value || !spreadImageDecoded
    }

    /** Apply the common height of a two-page Spread row without changing image fit. */
    internal fun setSpreadRowHeight(height: Int) {
        if (height <= 0) return
        val params = itemView.layoutParams ?: return
        if (params.height != height) {
            params.height = height
            itemView.layoutParams = params
            itemView.requestLayout()
            (itemView.parent as? ViewGroup)?.requestLayout()
        }
    }

    /** Update this row cell's measured height from the image's intrinsic aspect ratio. */
    internal fun setSpreadImageDimensions(width: Int, height: Int) {
        if (width <= 0 || height <= 0) return
        spreadImageDimensions = width to height
        updateSpreadLayoutHeight()
    }

    private fun updateSpreadLayoutHeight() {
        if (viewer.config.dualPagePresentationMode != DualPagePresentationMode.SPREAD) return
        val dimensions = spreadImageDimensions ?: return
        val recyclerWidth = hostRecycler.width
        if (recyclerWidth <= 0) return
        val slotWidth = recyclerWidth / if (spreadColumn) 2 else 1
        val sideMargin = (slotWidth * (viewer.config.sidePadding / 100f)).toInt()
        val horizontalMargins = if (spreadColumn) sideMargin else sideMargin * 2
        val contentWidth = (slotWidth - horizontalMargins).coerceAtLeast(1)
        val imageHeight = (contentWidth.toFloat() * dimensions.second / dimensions.first)
            .toInt()
            .coerceAtLeast(1)
        spreadLayoutHeight = imageHeight
        val params = itemView.layoutParams ?: return
        if (params.height != imageHeight) {
            params.height = imageHeight
            itemView.layoutParams = params
            itemView.requestLayout()
            (itemView.parent as? ViewGroup)?.requestLayout()
        }
        page?.let(viewer::synchronizeSpreadPairHeight)
    }

    /**
     * Job for loading the page.
     */
    private var loadJob: Job? = null

    init {
        refreshLayoutParams()

        frame.onImageLoaded = { onImageDecoded() }
        frame.onImageLoadError = { setError() }
        frame.onScaleChanged = { viewer.activity.hideMenu() }
    }

    /**
     * Binds the given [page] with this view holder, subscribing to its state.
     */
    fun bind(page: ReaderPage) {
        // A holder can be rebound while still attached, without passing through recycle().
        // Release the previous page's image and controls before exposing the new identity.
        this.page?.takeIf { it !== page }?.let { previousPage ->
            frame.captureZoomState()?.let { viewer.savePageZoomState(previousPage, it) }
            loadJob?.cancel()
            loadJob = null
            removeErrorLayout()
            frame.recycle()
            progressIndicator.setProgress(0)
            progressContainer.isVisible = true
        }

        // Stop the previous page before publishing the new identity. Otherwise an old
        // collector can briefly observe this.page as the newly bound page.
        loadJob?.cancel()
        loadJob = null
        this.page = page
        spreadImageDecoded = false
        spreadImageOrientation = null
        frame.setImageContentVisible(!spreadPending)
        loadJob = scope.launch { loadPageAndProcessStatus() }
        refreshLayoutParams()
    }

    private fun refreshLayoutParams() {
        if (!isSpreadHost) {
            // Keep the original full-width RecyclerView item layout for normal Long Strip
            // and Split Scroll pages. Do not preserve row-specific params from a previous
            // parent: RecyclerView may recycle holders after the host has been recreated.
            frame.layoutParams = FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
                if (!viewer.isContinuous) {
                    bottomMargin = 15.dpToPx
                }
                val width = hostRecycler.width.takeIf { it > 0 }
                    ?: frame.context.resources.displayMetrics.widthPixels
                val margin = width * (viewer.config.sidePadding / 100f)
                marginStart = margin.toInt()
                marginEnd = margin.toInt()
            }
            return
        }

        // Spread rows own LinearLayout.LayoutParams and must preserve their weights.
        val params = frame.layoutParams as? ViewGroup.MarginLayoutParams ?: return
        val slotWidth = if (spreadColumn) hostRecycler.width / 2 else hostRecycler.width
        val margin = slotWidth * (viewer.config.sidePadding / 100f)
        params.setMarginStart(0)
        params.setMarginEnd(0)
        if (spreadColumn) {
            params.leftMargin = if (spreadColumnIsLeft) margin.toInt() else 0
            params.rightMargin = if (spreadColumnIsLeft) 0 else margin.toInt()
        } else {
            params.width = MATCH_PARENT
            params.leftMargin = margin.toInt()
            params.rightMargin = margin.toInt()
        }
        frame.layoutParams = params
    }

    /**
     * Called when the view is recycled and added to the view pool.
     */
    override fun recycle() {
        // Capture before clearing identity and recycling the image view.
        page?.let { current -> frame.captureZoomState()?.let { viewer.savePageZoomState(current, it) } }
        // Clear the page identity before cancellation so stale retry actions cannot target it.
        page = null
        loadJob?.cancel()
        loadJob = null

        removeErrorLayout()
        frame.recycle()
        progressIndicator.setProgress(0)
        spreadImageDecoded = false
        spreadImageOrientation = null
        spreadPending = false
        frame.setImageContentVisible(true)
        progressContainer.isVisible = true
    }

    /**
     * Loads the page and processes changes to the page's status.
     *
     * Returns immediately if there is no page or the page has no PageLoader.
     * Otherwise, this function does not return. It will continue to process status changes until
     * the Job is cancelled.
     */
    private suspend fun loadPageAndProcessStatus() {
        val page = page ?: return
        val loader = page.chapter.pageLoader ?: return
        supervisorScope {
            launchIO {
                loader.loadPage(page)
            }
            page.statusFlow.collectLatest { state ->
                // Ignore any status emission from a page that no longer owns this holder.
                if (this@WebtoonPageHolder.page !== page) return@collectLatest
                when (state) {
                    Page.State.QUEUE -> setQueued()
                    Page.State.LOAD_PAGE -> setLoading()
                    Page.State.DOWNLOAD_IMAGE -> {
                        setDownloading()
                        page.progressFlow.collectLatest { value ->
                            if (this@WebtoonPageHolder.page === page) progressIndicator.setProgress(value)
                        }
                    }
                    Page.State.READY -> setImage(page)
                    Page.State.ERROR -> setError()
                }
            }
        }
    }

    /**
     * Called when the page is queued.
     */
    private fun setQueued() {
        progressContainer.isVisible = true
        progressIndicator.show()
        removeErrorLayout()
    }

    /**
     * Called when the page is loading.
     */
    private fun setLoading() {
        progressContainer.isVisible = true
        progressIndicator.show()
        removeErrorLayout()
    }

    /**
     * Called when the page is downloading
     */
    private fun setDownloading() {
        progressContainer.isVisible = true
        progressIndicator.show()
        removeErrorLayout()
    }

    /**
     * Called when the page is ready.
     */
    private suspend fun setImage(expectedPage: ReaderPage) {
        progressIndicator.setProgress(0)

        val streamFn = expectedPage.stream ?: return

        try {
            val (source, isAnimated) = withIOContext {
                val source = streamFn().use { process(Buffer().readFrom(it)) }
                val isAnimated = ImageUtil.isAnimatedAndSupported(source)
                Pair(source, isAnimated)
            }
            val spreadDimensions = if (viewer.config.dualPagePresentationMode == DualPagePresentationMode.SPREAD) {
                withIOContext { ImageUtil.getImageDimensions(source) }
            } else {
                null
            }
            val spreadOrientation = spreadDimensions?.let { (width, height) ->
                height > width && height.toFloat() / width <= 2f
            }
            withUIContext {
                // A holder may be recycled and rebound while image processing is running
                // off the UI thread. Never let an old page replace the newly bound image.
                if (this@WebtoonPageHolder.page !== expectedPage) return@withUIContext
                spreadDimensions?.let { (width, height) -> setSpreadImageDimensions(width, height) }
                spreadImageOrientation = spreadOrientation
                frame.setImageContentVisible(!spreadPending)
                frame.setImage(
                    source,
                    isAnimated,
                    ReaderPageImageView.Config(
                        zoomDuration = viewer.config.doubleTapAnimDuration,
                        minimumScaleType = SubsamplingScaleImageView.SCALE_TYPE_FIT_WIDTH,
                        cropBorders = viewer.config.imageCropBorders,
                        doubleTapZoomEnabled =
                        viewer.config.dualPagePresentationMode != DualPagePresentationMode.SPREAD,
                    ),
                )
                removeErrorLayout()
            }
        } catch (e: CancellationException) {
            // Recycling or rebinding cancels this load; cancellation is not an image failure.
            throw e
        } catch (e: Throwable) {
            logcat(LogPriority.ERROR, e)
            withUIContext {
                if (this@WebtoonPageHolder.page === expectedPage) setError()
            }
        }
    }

    internal fun restoreZoomState(state: ReaderPageImageView.ImageZoomState) {
        frame.restoreZoomState(state)
    }

    private fun process(imageSource: BufferedSource): BufferedSource {
        // Spread classifies the original page geometry; legacy rotate/split transforms
        // would turn wide pages into portrait images and corrupt pairing decisions.
        if (viewer.config.dualPagePresentationMode == DualPagePresentationMode.SPREAD) return imageSource

        if (viewer.config.dualPageRotateToFit) {
            return rotateDualPage(imageSource)
        }

        if (viewer.config.dualPageSplit) {
            val isDoublePage = ImageUtil.isWideImage(imageSource)
            if (isDoublePage) {
                val upperSide = if (viewer.config.dualPageInvert) ImageUtil.Side.LEFT else ImageUtil.Side.RIGHT
                return ImageUtil.splitAndMerge(imageSource, upperSide)
            }
        }

        return imageSource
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

    /**
     * Called when the page has an error.
     */
    private fun setError() {
        progressContainer.isVisible = false
        page?.let { current ->
            if (
                spreadPending &&
                viewer.config.dualPagePresentationMode == DualPagePresentationMode.SPREAD
            ) {
                viewer.onSpreadPageOrientationReady(current, false)
            }
        }
        initErrorLayout()
    }

    /**
     * Called when the image is decoded and going to be displayed.
     */
    private fun onImageDecoded() {
        spreadImageDecoded = true
        progressContainer.isVisible = spreadPending
        removeErrorLayout()
        page?.let { current ->
            viewer.restorePageZoomState(current, this)
            // Do not rebuild the projection as soon as dimensions are read from the file
            // header. Wait until this image is actually decoded so a Pending row can become
            // a Pair only when both page images are ready to appear together.
            if (viewer.config.dualPagePresentationMode == DualPagePresentationMode.SPREAD) {
                val orientation = spreadImageOrientation
                    ?: frame.isPortraitImage(maxPortraitAspectRatio = 2f)
                viewer.onSpreadPageOrientationReady(current, orientation)
            }
        }
    }

    /**
     * Creates a new progress bar.
     */
    private fun createProgressIndicator(): ReaderProgressIndicator {
        progressContainer = FrameLayout(context)
        frame.addView(progressContainer, MATCH_PARENT, parentHeight)

        val progress = ReaderProgressIndicator(context).apply {
            updateLayoutParams<FrameLayout.LayoutParams> {
                updateMargins(top = parentHeight / 4)
            }
        }
        progressContainer.addView(progress)
        return progress
    }

    /**
     * Initializes a button to retry pages.
     */
    private fun initErrorLayout(): ReaderErrorBinding {
        if (errorLayout == null) {
            errorLayout = ReaderErrorBinding.inflate(LayoutInflater.from(context), frame, true)
            errorLayout?.root?.layoutParams = FrameLayout.LayoutParams(
                MATCH_PARENT,
                (parentHeight * 0.8).toInt(),
            )
            errorLayout?.actionRetry?.setOnClickListener {
                page?.let { it.chapter.pageLoader?.retryPage(it) }
            }
        }

        val imageUrl = page?.imageUrl
        errorLayout?.actionOpenInWebView?.setOnClickListener(null)
        errorLayout?.actionOpenInWebView?.isVisible = imageUrl != null
        if (imageUrl?.startsWith("http", true) == true) {
            errorLayout?.actionOpenInWebView?.setOnClickListener {
                val intent = WebViewActivity.newIntent(context, imageUrl)
                context.startActivity(intent)
            }
        }

        return errorLayout!!
    }

    /**
     * Removes the decode error layout from the holder, if found.
     */
    private fun removeErrorLayout() {
        errorLayout?.let {
            frame.removeView(it.root)
            errorLayout = null
        }
    }
}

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

    private val scope = MainScope()

    /**
     * Job for loading the page.
     */
    private var loadJob: Job? = null

    /** Prevent repeated READY emissions from restarting the same image stream/decode. */
    private var imageRequestStartedForReadyState = false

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
        logcat(LogPriority.DEBUG) {
            "LongStrip bind page=${page.number} same=${this.page === page} jobActive=${loadJob?.isActive}"
        }
        // RecyclerView may issue a redundant bind for the same still-active page. Keep its
        // existing status collector and decoded image instead of cancelling and loading it again.
        if (this.page === page && loadJob?.isActive == true) {
            refreshLayoutParams()
            return
        }

        // This is a new binding (the redundant same-page/active-job case returned above).
        imageRequestStartedForReadyState = false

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
        loadJob = scope.launch { loadPageAndProcessStatus() }
        refreshLayoutParams()
    }

    private fun refreshLayoutParams() {
        frame.layoutParams = FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
            if (!viewer.isContinuous) {
                bottomMargin = 15.dpToPx
            }

            val margin = hostRecycler.width * (viewer.config.sidePadding / 100f)
            marginEnd = margin.toInt()
            marginStart = margin.toInt()
        }
    }

    /**
     * Called when the view is recycled and added to the view pool.
     */
    override fun recycle() {
        // Capture before clearing identity and recycling the image view.
        page?.let { current -> frame.captureZoomState()?.let { viewer.savePageZoomState(current, it) } }
        // Clear the page identity before cancellation so stale retry actions cannot target it.
        page = null
        imageRequestStartedForReadyState = false
        loadJob?.cancel()
        loadJob = null

        removeErrorLayout()
        frame.recycle()
        progressIndicator.setProgress(0)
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
                logcat(LogPriority.DEBUG) {
                    "LongStrip loader start page=${page.number}"
                }
                try {
                    loader.loadPage(page)
                    logcat(LogPriority.DEBUG) {
                        "LongStrip loader finished page=${page.number} status=${page.status}"
                    }
                } catch (e: Throwable) {
                    logcat(LogPriority.ERROR, e) {
                        "LongStrip loader failed page=${page.number}"
                    }
                    throw e
                }
            }
            page.statusFlow.collectLatest { state ->
                logcat(LogPriority.DEBUG) {
                    "LongStrip status page=${page.number} state=$state ownsHolder=${this@WebtoonPageHolder.page === page}"
                }
                // Ignore any status emission from a page that no longer owns this holder.
                if (this@WebtoonPageHolder.page !== page) return@collectLatest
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
                            if (this@WebtoonPageHolder.page === page) progressIndicator.setProgress(value)
                        }
                    }
                    Page.State.READY -> {
                        if (!imageRequestStartedForReadyState) {
                            imageRequestStartedForReadyState = true
                            setImage(page)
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
        logcat(LogPriority.DEBUG) {
            "LongStrip setImage begin page=${expectedPage.number} ownsHolder=${this.page === expectedPage}"
        }
        progressIndicator.setProgress(0)

        val streamFn = expectedPage.stream
        if (streamFn == null) {
            logcat(LogPriority.ERROR) {
                "LongStrip READY page=${expectedPage.number} has null stream"
            }
            // READY without a stream must not leave the page's loading indicator spinning forever.
            logcat(LogPriority.ERROR) {
                "Page ${expectedPage.number} reached READY without an image stream"
            }
            withUIContext {
                if (this@WebtoonPageHolder.page === expectedPage) {
                    imageRequestStartedForReadyState = false
                    setError()
                }
            }
            return
        }

        try {
            val (source, isAnimated) = withIOContext {
                val source = streamFn().use { process(Buffer().readFrom(it)) }
                val isAnimated = ImageUtil.isAnimatedAndSupported(source)
                logcat(LogPriority.DEBUG) {
                    "LongStrip stream processed page=${expectedPage.number} animated=$isAnimated"
                }
                Pair(source, isAnimated)
            }
            withUIContext {
                logcat(LogPriority.DEBUG) {
                    "LongStrip applying image page=${expectedPage.number} ownsHolder=${this@WebtoonPageHolder.page === expectedPage}"
                }
                // A holder may be recycled and rebound while image processing is running
                // off the UI thread. Never let an old page replace the newly bound image.
                if (this@WebtoonPageHolder.page !== expectedPage) return@withUIContext
                frame.setImage(
                    source,
                    isAnimated,
                    ReaderPageImageView.Config(
                        zoomDuration = viewer.config.doubleTapAnimDuration,
                        minimumScaleType = SubsamplingScaleImageView.SCALE_TYPE_FIT_WIDTH,
                        cropBorders = viewer.config.imageCropBorders,
                    ),
                )
                removeErrorLayout()
            }
        } catch (e: CancellationException) {
            // Only the page that started this operation may reset its READY request flag.
            if (this@WebtoonPageHolder.page === expectedPage) {
                imageRequestStartedForReadyState = false
            }
            throw e
        } catch (e: Throwable) {
            logcat(LogPriority.ERROR, e)
            withUIContext {
                if (this@WebtoonPageHolder.page === expectedPage) {
                    imageRequestStartedForReadyState = false
                    setError()
                }
            }
        }
    }

    internal fun restoreZoomState(state: ReaderPageImageView.ImageZoomState) {
        frame.restoreZoomState(state)
    }

    private fun process(imageSource: BufferedSource): BufferedSource {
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
        initErrorLayout()
    }

    /**
     * Called when the image is decoded and going to be displayed.
     */
    private fun onImageDecoded() {
        progressContainer.isVisible = false
        removeErrorLayout()
        page?.let { current ->
            viewer.restorePageZoomState(current, this)
            viewer.onSpreadPageOrientationReady(current, frame.isPortraitImage())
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

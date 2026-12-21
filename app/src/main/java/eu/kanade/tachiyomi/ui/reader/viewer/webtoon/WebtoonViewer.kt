package eu.kanade.tachiyomi.ui.reader.viewer.webtoon

import android.graphics.PointF
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.widget.FrameLayout
import androidx.core.app.ActivityCompat
import androidx.core.view.isGone
import androidx.core.view.isVisible
import androidx.recyclerview.widget.RecyclerView
import androidx.recyclerview.widget.WebtoonLayoutManager
import eu.kanade.tachiyomi.data.download.manga.MangaDownloadManager
import eu.kanade.tachiyomi.ui.reader.ReaderActivity
import eu.kanade.tachiyomi.ui.reader.model.ChapterTransition
import eu.kanade.tachiyomi.ui.reader.model.InsertPage
import eu.kanade.tachiyomi.ui.reader.model.ReaderChapter
import eu.kanade.tachiyomi.ui.reader.model.ReaderPage
import eu.kanade.tachiyomi.ui.reader.model.ViewerChapters
import eu.kanade.tachiyomi.ui.reader.setting.DualPagePresentationMode
import eu.kanade.tachiyomi.ui.reader.setting.ReaderPreferences
import eu.kanade.tachiyomi.ui.reader.viewer.ReaderPageImageView
import eu.kanade.tachiyomi.ui.reader.viewer.ReaderPageViewportAnchor
import eu.kanade.tachiyomi.ui.reader.viewer.ReaderPageViewportState
import eu.kanade.tachiyomi.ui.reader.viewer.ReaderPageViewportStateOwner
import eu.kanade.tachiyomi.ui.reader.viewer.ReaderPageZoomStateOwner
import eu.kanade.tachiyomi.ui.reader.viewer.ReaderTransitionView
import eu.kanade.tachiyomi.ui.reader.viewer.Viewer
import eu.kanade.tachiyomi.ui.reader.viewer.ViewerNavigation.NavigationRegion
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import tachiyomi.core.common.util.system.logcat
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import uy.kohesive.injekt.injectLazy
import java.util.IdentityHashMap
import kotlin.math.max
import kotlin.math.min

/**
 * Implementation of a [Viewer] to display pages with a [RecyclerView].
 */
class WebtoonViewer(
    val activity: ReaderActivity,
    val isContinuous: Boolean = true,
) : Viewer, ReaderPageZoomStateOwner, ReaderPageViewportStateOwner {

    val downloadManager: MangaDownloadManager by injectLazy()

    private val scope = MainScope()

    /**
     * Recycler view used by this viewer.
     */
    val recycler = WebtoonRecyclerView(activity)

    /**
     * Frame containing the recycler view.
     */
    private val frame = WebtoonFrame(activity)

    /** Stable root lets the viewer swap its internal presentation after setChapters(). */
    private val root = FrameLayout(activity)

    /**
     * Distance to scroll when the user taps on one side of the recycler view.
     */
    private val scrollDistance = activity.resources.displayMetrics.heightPixels * 3 / 4

    /**
     * Layout manager of the recycler view.
     */
    private val layoutManager = WebtoonLayoutManager(activity, scrollDistance)

    /**
     * Configuration used by this viewer, like allow taps, or crop image borders.
     */
    val config = WebtoonConfig(scope)

    /**
     * Adapter of the recycler view.
     */
    internal val adapter = WebtoonAdapter(this)

    /** Experimental Spread projection; adapter.items remains the source of truth. */
    private var spreadRecycler: WebtoonRecyclerView? = null
    private var spreadLayoutManager: WebtoonLayoutManager? = null
    private var spreadAdapter: WebtoonSpreadAdapter? = null
    private var spreadPlan: WebtoonSpreadPlan<Any>? = null
    private val spreadOrientations = IdentityHashMap<ReaderPage, Boolean?>()
    private var spreadPreferredSourceIndex: Int? = null

    /** Structural regrouping waits until a fast continuous scroll has settled. */
    private var spreadProjectionRefreshPending = false

    /** Adjacent-chapter preload refreshes are applied only after a Spread fling settles. */
    private var pendingSpreadChapterRefresh: ViewerChapters? = null

    /** Changes only when the user starts a new Spread drag gesture. */
    private var spreadUserScrollGeneration = 0L
    private var spreadScrollDirection = 0
    private var spreadTraceGestureId = 0L
    private var spreadTraceSequence = 0L
    private var spreadTraceLastDisplayPosition = RecyclerView.NO_POSITION

    private fun traceSpread(event: String, details: String) {
        spreadTraceSequence++
        WebtoonSpreadTrace.log(
            event,
            "gesture=$spreadTraceGestureId seq=$spreadTraceSequence dir=$spreadScrollDirection $details",
        )
    }

    private fun traceChapter(chapter: ReaderChapter?): String = chapter?.let {
        "manga=${it.chapter.manga_id} chapterHash=${it.urlForSpreadTrace().hashCode().toUInt().toString(16)}"
    } ?: "chapter=null"

    private fun ReaderChapter.urlForSpreadTrace(): String = chapter.url

    private fun tracePage(page: ReaderPage?): String = page?.let {
        "${traceChapter(it.chapter)} pageIndex=${it.index} pageNo=${it.number}"
    } ?: "page=null"

    /**
     * Last real page accepted from the Spread viewport. Unlike currentPage, this is not
     * replaced by a ChapterTransition while the destination chapter is loading.
     */
    private var spreadLastAcceptedPageIdentity: WebtoonSpreadPageIdentity? = null

    /** Invalidates orientation/layout work queued by an older Spread host. */
    private var spreadGeneration = 0L

    /** Experimental two-column host; the normal reader remains the fallback. */
    private var splitScrollHost: WebtoonSplitScrollHostView? = null
    private var splitScrollController: WebtoonSplitScrollSegmentController? = null
    private var pendingSplitScrollViewportState: ReaderPageViewportState? = null
    private var activeSplitRecycler: WebtoonRecyclerView? = null

    /**
     * Currently active item. It can be a chapter page or a chapter transition.
     */
    private var currentPage: Any? = null

    /** Page requested while the ViewModel has changed chapters but this adapter has not yet refreshed. */
    private var pendingChapterPageSelection: ReaderPage? = null

    private data class SplitScrollViewportAnchor(val page: ReaderPage, val topOffset: Int)

    private data class SplitScrollViewportSnapshot(
        val left: SplitScrollViewportAnchor?,
        val right: SplitScrollViewportAnchor?,
    )

    /** Preserve page zoom when RecyclerView recycles a holder or a presentation is rebuilt. */
    private val pageZoomStates = IdentityHashMap<ReaderPage, ReaderPageImageView.ImageZoomState>()

    private val threshold: Int =
        Injekt.get<ReaderPreferences>()
            .readerHideThreshold()
            .get()
            .threshold

    init {
        recycler.setItemViewCacheSize(RECYCLER_VIEW_CACHE_SIZE)
        recycler.isVisible = false // Don't let the recycler layout yet
        recycler.layoutParams = ViewGroup.LayoutParams(MATCH_PARENT, MATCH_PARENT)
        recycler.isFocusable = false
        recycler.itemAnimator = null
        recycler.layoutManager = layoutManager
        recycler.adapter = adapter
        recycler.addOnScrollListener(
            object : RecyclerView.OnScrollListener() {
                override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) {
                    onScrolled()

                    if ((dy > threshold || dy < -threshold) && activity.viewModel.state.value.menuVisible) {
                        activity.hideMenu()
                    }

                    if (dy < 0) {
                        val firstIndex = layoutManager.findFirstVisibleItemPosition()
                        val firstItem = adapter.items.getOrNull(firstIndex)
                        if (firstItem is ChapterTransition.Prev && firstItem.to != null) {
                            activity.requestPreloadChapter(firstItem.to)
                        }
                    }

                    val lastIndex = layoutManager.findLastEndVisibleItemPosition()
                    val lastItem = adapter.items.getOrNull(lastIndex)
                    if (lastItem is ChapterTransition.Next && lastItem.to == null) {
                        activity.showMenu()
                    }
                }
            },
        )
        recycler.tapListener = { event ->
            val viewPosition = IntArray(2)
            recycler.getLocationOnScreen(viewPosition)
            val viewPositionRelativeToWindow = IntArray(2)
            recycler.getLocationInWindow(viewPositionRelativeToWindow)
            val pos = PointF(
                (event.rawX - viewPosition[0] + viewPositionRelativeToWindow[0]) / recycler.width,
                (event.rawY - viewPosition[1] + viewPositionRelativeToWindow[1]) / recycler.originalHeight,
            )
            when (config.navigator.getAction(pos)) {
                NavigationRegion.MENU -> activity.toggleMenu()
                NavigationRegion.NEXT, NavigationRegion.RIGHT -> scrollDown()
                NavigationRegion.PREV, NavigationRegion.LEFT -> scrollUp()
            }
        }
        recycler.longTapListener = f@{ event ->
            if (activity.viewModel.state.value.menuVisible || config.longTapEnabled) {
                val child = recycler.findChildViewUnder(event.x, event.y)
                if (child != null) {
                    val position = recycler.getChildAdapterPosition(child)
                    val item = adapter.items.getOrNull(position)
                    if (item is ReaderPage) {
                        activity.onPageLongTap(item)
                        return@f true
                    }
                }
            }
            false
        }

        config.imagePropertyChangedListener = {
            when (config.dualPagePresentationMode) {
                DualPagePresentationMode.SPLIT_SCROLL -> {
                    if (adapter.items.isNotEmpty()) {
                        installSplitScrollHost(adapter.items.indexOfFirst { it === currentPage }.takeIf { it >= 0 })
                    }
                }
                DualPagePresentationMode.SPREAD -> {
                    if (adapter.items.isNotEmpty()) {
                        spreadOrientations.keys.removeAll { cachedPage -> adapter.items.none { it === cachedPage } }
                        installSpreadHost(adapter.items.indexOfFirst { it === currentPage }.takeIf { it >= 0 })
                    }
                }
                DualPagePresentationMode.NONE -> refreshAdapter()
            }
        }

        config.themeChangedListener = {
            ActivityCompat.recreate(activity)
        }

        config.doubleTapZoomChangedListener = {
            frame.doubleTapZoom = it
            // Spread zoom is handled by each page image view, never by its RecyclerView.
            splitScrollHost?.setDoubleTapZoomEnabled(it)
        }

        config.zoomPropertyChangedListener = {
            frame.zoomOutDisabled = it
            spreadRecycler?.zoomOutDisabled = it
            splitScrollHost?.setZoomOutDisabled(it)
        }

        config.navigationModeChangedListener = {
            val showOnStart = config.navigationOverlayOnStart || config.forceNavigationOverlay
            activity.binding.navigationOverlay.setNavigation(config.navigator, showOnStart)
        }

        // Recreate the active viewer so ReaderActivity obtains the correct root view
        // when the user changes between the standard and experimental presentation.
        config.dualPagePresentationModeChangedListener = {
            ActivityCompat.recreate(activity)
        }

        frame.layoutParams = FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT)
        frame.addView(recycler)
        root.addView(frame, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
    }

    internal fun savePageZoomState(page: ReaderPage, state: ReaderPageImageView.ImageZoomState) {
        if (adapter.items.any { it === page }) pageZoomStates[page] = state
    }

    override fun exportPageViewportState(): ReaderPageViewportState? {
        if (config.dualPagePresentationMode != DualPagePresentationMode.SPLIT_SCROLL) return null
        val snapshot = captureSplitScrollViewport() ?: return null
        return ReaderPageViewportState(
            left = snapshot.left?.let { ReaderPageViewportAnchor(it.page, it.topOffset) },
            right = snapshot.right?.let { ReaderPageViewportAnchor(it.page, it.topOffset) },
        )
    }

    override fun importPageViewportState(state: ReaderPageViewportState?) {
        pendingSplitScrollViewportState = state
    }

    internal fun restorePageZoomState(page: ReaderPage, holder: WebtoonPageHolder) {
        pageZoomStates.remove(page)?.let(holder::restoreZoomState)
    }

    override fun exportPageZoomStates(): IdentityHashMap<ReaderPage, ReaderPageImageView.ImageZoomState> =
        IdentityHashMap(pageZoomStates).also { pageZoomStates.clear() }

    override fun importPageZoomStates(
        states: IdentityHashMap<ReaderPage, ReaderPageImageView.ImageZoomState>,
    ) {
        pageZoomStates.putAll(states)
    }

    /** Create a page holder using the reader theme and the active Spread RecyclerView. */
    internal fun createSpreadPageHolder(): WebtoonPageHolder =
        adapter.createPageHolder(requireNotNull(spreadRecycler), isWebtoon = false, isSpreadHost = true)

    private fun installSpreadHost(initialSourceIndex: Int?) {
        spreadGeneration++
        // Keep the active gesture direction across a chapter handoff. The same host is
        // reprojected while RecyclerView may still dispatch callbacks from its old rows;
        // resetting here would let one of those callbacks select the previous chapter.
        // A chapter handoff replaces the source sequence and its projection. Do not
        // carry a deferred regroup request from the previous chapter into the new one:
        // its eventual idle callback could otherwise re-anchor the new chapter using
        // a stale projection-refresh request from the previous chapter's final pages.
        spreadProjectionRefreshPending = false
        val host = spreadRecycler ?: WebtoonRecyclerView(activity).also { spreadRecycler = it }
        val manager = spreadLayoutManager
            ?: WebtoonLayoutManager(activity, scrollDistance).also { spreadLayoutManager = it }
        host.setItemViewCacheSize(RECYCLER_VIEW_CACHE_SIZE)
        host.itemAnimator = null
        host.isFocusable = false
        // Scale the continuous Spread viewport as one surface so both pages zoom
        // together, including single wide pages and other standalone page types.
        host.doubleTapZoom = false
        host.pinchZoomEnabled = true
        host.zoomOutDisabled = config.zoomOutDisabled
        host.layoutParams = FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT)
        host.layoutManager = manager
        spreadOrientations.keys.removeAll { cachedPage -> adapter.items.none { it === cachedPage } }
        spreadPlan = createSpreadPlan()
        val projection = spreadAdapter ?: WebtoonSpreadAdapter(
            viewer = this,
            sourceItems = { adapter.items },
            plan = { requireNotNull(spreadPlan) },
        ).also { spreadAdapter = it }
        projection.retainSourcePages(adapter.items)
        host.adapter = projection
        host.clearOnScrollListeners()
        host.addOnScrollListener(
            object : RecyclerView.OnScrollListener() {
                override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) {
                    // Lock the direction for the whole gesture/fling. RecyclerView can
                    // emit zero-delta or stale callbacks during settling; those must not
                    // erase the direction and allow an older page to become active.
                    if (dy != 0 && spreadScrollDirection == 0) spreadScrollDirection = dy.compareTo(0)
                    val visibleDisplay = manager.findLastEndVisibleItemPosition()
                    if (dy != 0 && visibleDisplay != spreadTraceLastDisplayPosition) {
                        spreadTraceLastDisplayPosition = visibleDisplay
                        val source = projection.lastSourceIndexAt(visibleDisplay)
                        val candidate = source?.let { adapter.items.getOrNull(it) }
                        traceSpread(
                            "SCROLL_ROW",
                            "dy=$dy display=$visibleDisplay source=$source item=${candidate?.javaClass?.simpleName} " +
                                "page=${tracePage(candidate as? ReaderPage)}",
                        )
                    }
                    onSpreadScrolled()
                    if ((dy > threshold || dy < -threshold) && activity.viewModel.state.value.menuVisible) {
                        activity.hideMenu()
                    }
                    if (dy < 0) {
                        val first = manager.findFirstVisibleItemPosition()
                        val item = projection.sourceItemAt(first) as? ChapterTransition.Prev
                        item?.to?.let(activity::requestPreloadChapter)
                    }
                    val last = manager.findLastEndVisibleItemPosition()
                    val item = projection.sourceItemAt(last)
                    if (item is ChapterTransition.Next && item.to == null) activity.showMenu()
                }

                override fun onScrollStateChanged(recyclerView: RecyclerView, newState: Int) {
                    if (newState == RecyclerView.SCROLL_STATE_DRAGGING) {
                        // Invalidate any pending projection anchor when the user takes control.
                        spreadUserScrollGeneration++
                        // A new user gesture may legitimately reverse the previous direction.
                        spreadScrollDirection = 0
                        spreadTraceGestureId++
                        spreadTraceLastDisplayPosition = RecyclerView.NO_POSITION
                    }
                    traceSpread(
                        "SCROLL_STATE",
                        "state=$newState first=${manager.findFirstVisibleItemPosition()} " +
                            "last=${manager.findLastEndVisibleItemPosition()} " +
                            "pendingProjection=$spreadProjectionRefreshPending " +
                            "pendingChapterRefresh=${pendingSpreadChapterRefresh != null}",
                    )
                    if (newState == RecyclerView.SCROLL_STATE_IDLE) {
                        val pendingChapters = pendingSpreadChapterRefresh
                        if (pendingChapters != null) {
                            pendingSpreadChapterRefresh = null
                            setChapters(pendingChapters)
                        } else if (spreadProjectionRefreshPending) {
                            spreadProjectionRefreshPending = false
                            applySpreadProjectionRefresh(host, spreadGeneration)
                        }
                    }
                }
            },
        )
        host.tapListener = { event ->
            val position = PointF(
                event.x / host.width.coerceAtLeast(1),
                event.y / host.originalHeight.coerceAtLeast(host.height).coerceAtLeast(1),
            )
            when (config.navigator.getAction(position)) {
                NavigationRegion.MENU -> activity.toggleMenu()
                NavigationRegion.NEXT, NavigationRegion.RIGHT -> host.scrollBy(0, scrollDistance)
                NavigationRegion.PREV, NavigationRegion.LEFT -> host.scrollBy(0, -scrollDistance)
            }
        }
        host.longTapListener = { event ->
            if (activity.viewModel.state.value.menuVisible || config.longTapEnabled) {
                val child = host.findChildViewUnder(event.x, event.y)
                val displayIndex = child?.let(host::getChildAdapterPosition) ?: RecyclerView.NO_POSITION
                val secondHalf = child != null && event.x - child.left >= child.width / 2f
                val sourceIndex = projection.sourceIndexAtHorizontalPosition(
                    displayIndex,
                    secondHalf,
                )
                val page = sourceIndex?.let { adapter.items.getOrNull(it) as? ReaderPage }
                if (page != null) {
                    activity.onPageLongTap(page)
                    true
                } else {
                    false
                }
            } else {
                false
            }
        }
        frame.isVisible = false
        recycler.isVisible = false
        splitScrollHost?.let(root::removeView)
        splitScrollHost = null
        if (host.parent !== root) root.addView(host, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        host.isVisible = true
        initialSourceIndex?.let { source ->
            val display = projection.displayIndexForSource(source)
            if (display >= 0) {
                spreadPreferredSourceIndex = source
                manager.scrollToPositionWithOffset(display, 0)
                onSpreadScrolled(display, source)
            }
        }
    }

    private fun createSpreadPlan(): WebtoonSpreadPlan<Any> {
        val firstPage = adapter.currentChapter?.pages?.firstOrNull()
        val firstPageIndex = firstPage?.let { page -> adapter.items.indexOfFirst { it === page } } ?: -1
        return WebtoonSpreadPlan.create(
            items = adapter.items,
            isBoundary = { it is ChapterTransition },
            isPortrait = { item -> (item as? ReaderPage)?.let { spreadOrientations[it] } },
            canPair = { it is ReaderPage && it !is InsertPage },
            canPairWithNext = { first, second ->
                first is ReaderPage && second is ReaderPage && first.chapter === second.chapter
            },
            firstPageSingle = config.firstPageSingle,
            firstPageIndex = firstPageIndex,
        )
    }

    /** Keep the two cells in a Spread row aligned to the taller decoded image. */
    internal fun synchronizeSpreadPairHeight(page: ReaderPage) {
        if (config.dualPagePresentationMode != DualPagePresentationMode.SPREAD) return
        spreadAdapter?.synchronizePairHeight(page)
    }

    /** Called after a page image decodes; update only the affected projection row when possible. */
    internal fun onSpreadPageOrientationReady(page: ReaderPage, isPortrait: Boolean?) {
        if (config.dualPagePresentationMode != DualPagePresentationMode.SPREAD) return
        if (adapter.items.none { it === page }) return
        if (spreadOrientations[page] == isPortrait) return
        spreadOrientations[page] = isPortrait
        val host = spreadRecycler ?: return
        val expectedGeneration = spreadGeneration
        host.post {
            if (expectedGeneration != spreadGeneration || host !== spreadRecycler) return@post
            if (config.dualPagePresentationMode != DualPagePresentationMode.SPREAD) return@post
            if (adapter.items.none { it === page } || spreadOrientations[page] != isPortrait) return@post
            val projection = spreadAdapter ?: return@post
            val previousPlan = spreadPlan ?: return@post
            val nextPlan = createSpreadPlan()
            if (nextPlan == previousPlan) return@post

            val sourceIndex = adapter.items.indexOfFirst { it === page }
            val previousDisplay = previousPlan.unitIndexForSourceIndex(sourceIndex)
            val nextDisplay = nextPlan.unitIndexForSourceIndex(sourceIndex)
            val previousUnit = previousPlan.units.getOrNull(previousDisplay)
            val nextUnit = nextPlan.units.getOrNull(nextDisplay)

            // A provisional row already owns both page holders. Reveal both together
            // only after both images have decoded; do not rebind or recreate the row.
            if (
                previousUnit is WebtoonSpreadPlan.Unit.Pending &&
                nextUnit is WebtoonSpreadPlan.Unit.Pair &&
                previousUnit.sourceIndices == nextUnit.sourceIndices
            ) {
                spreadPlan = nextPlan
                projection.resolvePendingPair(
                    previousUnit.item as ReaderPage,
                    previousUnit.partner as ReaderPage,
                )
                return@post
            }

            // Wide-page classification changes row count. Defer that structural
            // update during active scrolling so a late image callback cannot pull the
            // RecyclerView back to an obsolete anchor or cross a chapter boundary.
            if (host.scrollState != RecyclerView.SCROLL_STATE_IDLE) {
                spreadProjectionRefreshPending = true
                traceSpread(
                    "PROJECTION_DEFERRED",
                    "page=${tracePage(page)} state=${host.scrollState} generation=$expectedGeneration",
                )
                return@post
            }
            applySpreadProjectionRefresh(host, expectedGeneration)
        }
    }

    /**
     * Apply all queued orientation changes as one anchored projection update.
     * The anchor is captured at the moment scrolling has settled, not when an image
     * callback was first queued.
     */
    private fun applySpreadProjectionRefresh(host: WebtoonRecyclerView, expectedGeneration: Long) {
        if (expectedGeneration != spreadGeneration || host !== spreadRecycler) return
        if (config.dualPagePresentationMode != DualPagePresentationMode.SPREAD) return
        val manager = spreadLayoutManager ?: return
        val projection = spreadAdapter ?: return
        val previousPlan = spreadPlan ?: return
        val nextPlan = createSpreadPlan()
        if (nextPlan == previousPlan) return

        val firstVisible = manager.findFirstVisibleItemPosition()
        val anchorView = manager.findViewByPosition(firstVisible)
        val sourceAnchor = projection.sourceIndexAt(firstVisible)
            ?: (currentPage as? ReaderPage)?.let { page ->
                adapter.items.indexOfFirst { it === page }.takeIf { it >= 0 }
            }
        val offset = anchorView?.top ?: 0
        val userScrollGenerationAtRefresh = spreadUserScrollGeneration

        traceSpread(
            "PROJECTION_REFRESH",
            "generation=$expectedGeneration firstVisible=$firstVisible sourceAnchor=$sourceAnchor offset=$offset " +
                "oldUnits=${previousPlan.units.size} newUnits=${nextPlan.units.size}",
        )
        spreadPlan = nextPlan
        projection.beginProjectionRefresh()
        projection.notifyDataSetChanged()
        host.post {
            if (expectedGeneration != spreadGeneration || host !== spreadRecycler || projection !== spreadAdapter) {
                projection.endProjectionRefreshAndPrune()
                return@post
            }
            val newDisplay = sourceAnchor?.let(projection::displayIndexForSource)
                ?: firstVisible.takeIf { it >= 0 }
            // The adapter update is asynchronous. If the user resumes scrolling before
            // this posted correction runs, the captured anchor is already stale. Applying
            // it would snap the reader back to a previously loaded page (sometimes across
            // a chapter boundary). Only restore the anchor when the viewport has remained
            // completely still since the refresh began.
            val userHasNotMoved =
                host.scrollState == RecyclerView.SCROLL_STATE_IDLE &&
                    spreadUserScrollGeneration == userScrollGenerationAtRefresh
            // Always restore by source-page identity, even when the numeric display
            // position happens to be unchanged. A regroup can put a different source
            // page at that same row index, which is exactly when RecyclerView's default
            // positional anchoring produces a sudden jump or magnetic snap.
            traceSpread(
                "PROJECTION_ANCHOR",
                "sourceAnchor=$sourceAnchor newDisplay=$newDisplay offset=$offset " +
                    "idle=${host.scrollState == RecyclerView.SCROLL_STATE_IDLE} " +
                    "generationUnchanged=${spreadUserScrollGeneration == userScrollGenerationAtRefresh} " +
                    "applied=${userHasNotMoved && newDisplay != null && newDisplay >= 0 && sourceAnchor != null}",
            )
            if (userHasNotMoved && newDisplay != null && newDisplay >= 0 && sourceAnchor != null) {
                manager.scrollToPositionWithOffset(newDisplay, offset)
            }
            projection.endProjectionRefreshAndPrune()
        }
    }

    private fun onSpreadScrolled(displayPosition: Int? = null, preferredSourceIndex: Int? = null) {
        val manager = spreadLayoutManager ?: return
        val host = spreadRecycler ?: return
        val projection = spreadAdapter ?: return
        val position = displayPosition ?: manager.findLastEndVisibleItemPosition()
        val preferred = preferredSourceIndex ?: spreadPreferredSourceIndex
            ?.takeIf { projection.displayIndexForSource(it) == position }
        val sourceIndex = preferred ?: projection.lastSourceIndexAt(position)
        spreadPreferredSourceIndex = null

        val candidateItem = sourceIndex?.let { adapter.items.getOrNull(it) }
        val candidatePage = candidateItem as? ReaderPage
        val candidateIdentity = candidatePage?.spreadIdentity()
        traceSpread(
            "SELECTION_CANDIDATE",
            "display=$position explicit=${displayPosition != null} source=$sourceIndex " +
                "type=${candidateItem?.javaClass?.simpleName} page=${tracePage(candidatePage)} " +
                "currentType=${currentPage?.javaClass?.simpleName} currentPage=${tracePage(
                    currentPage as? ReaderPage,
                )} " +
                "watermark=${spreadLastAcceptedPageIdentity?.let {
                    "${it.chapter.mangaId}:${it.chapter.chapterUrl.hashCode().toUInt().toString(16)}:${it.pageIndex}"
                }} " +
                "active=${traceChapter(adapter.currentChapter)}",
        )
        if (
            displayPosition == null &&
            sourceIndex != null &&
            candidatePage != null &&
            spreadScrollDirection != 0
        ) {
            // Resolve the previous watermark against the refreshed adapter by stable
            // chapter/page identity. ReaderPage object references and source indices can
            // both change when chapters are reloaded.
            val watermarkIdentity = spreadLastAcceptedPageIdentity
            val currentSourceIndex = watermarkIdentity?.let(::sourceIndexForSpreadIdentity) ?: -1
            val activeChapterIdentity = adapter.currentChapter?.spreadChapterIdentity()
            if (
                !WebtoonSpreadScrollGuard.shouldAcceptSelection(
                    currentSourceIndex = currentSourceIndex,
                    candidateSourceIndex = sourceIndex,
                    scrollDirection = spreadScrollDirection,
                    currentIdentity = watermarkIdentity,
                    candidateIdentity = candidateIdentity,
                    candidateIsActiveChapter = candidateIdentity?.chapter == activeChapterIdentity,
                )
            ) {
                traceSpread(
                    "GUARD_REJECT_PAGE",
                    "source=$sourceIndex candidate=${tracePage(
                        candidatePage,
                    )} watermark=$watermarkIdentity resolvedWatermarkSource=$currentSourceIndex",
                )
                return
            }
        }

        val item = if (displayPosition == null) {
            // RecyclerView may deliver a delayed scroll callback after the source projection
            // has changed. A numeric row position alone is not a stable page identity: verify
            // that the attached holder still represents the exact source pages at that row.
            val rowView = manager.findViewByPosition(position) ?: run {
                traceSpread("GUARD_REJECT_NO_ROW", "display=$position source=$sourceIndex")
                return
            }
            val rowHolder =
                host.getChildViewHolder(rowView) as? WebtoonSpreadAdapter.RowHolder ?: run {
                    traceSpread("GUARD_REJECT_NO_HOLDER", "display=$position source=$sourceIndex")
                    return
                }
            projection.sourceItemAtBoundRow(position, rowHolder, sourceIndex) ?: run {
                traceSpread("GUARD_REJECT_STALE_ROW", "display=$position source=$sourceIndex")
                return
            }
        } else {
            projection.sourceItemAt(position, sourceIndex) ?: return
        }
        if (
            displayPosition == null &&
            item is ChapterTransition &&
            spreadScrollDirection != 0 &&
            !WebtoonSpreadScrollGuard.shouldAcceptTransition(
                scrollDirection = spreadScrollDirection,
                isForwardTransition = item is ChapterTransition.Next,
            )
        ) {
            // A stale transition row from the opposite chapter boundary can be selected
            // during adapter refresh. It must never reverse an active continuous scroll.
            traceSpread(
                "GUARD_REJECT_TRANSITION",
                "display=$position source=$sourceIndex transition=$item",
            )
            return
        }
        if (currentPage === item) return
        traceSpread(
            if (item is ChapterTransition) "TRANSITION_ACCEPTED" else "PAGE_ACCEPTED",
            "display=$position source=$sourceIndex type=${item.javaClass.simpleName} " +
                "page=${tracePage(item as? ReaderPage)} transition=${item as? ChapterTransition}",
        )
        if (item is ReaderPage) spreadLastAcceptedPageIdentity = item.spreadIdentity()
        if (item is ReaderPage && item.chapter !== adapter.currentChapter) {
            // Preserve the exact page crossed into while its chapter is being activated.
            // A preload refresh can arrive first with the old current chapter; do not
            // replace this viewport target with that chapter's saved requestedPage.
            pendingChapterPageSelection = item
        }
        val allowPreload = checkAllowPreload(item as? ReaderPage)
        currentPage = item
        when (item) {
            is ReaderPage -> onPageSelected(item, allowPreload)
            is ChapterTransition -> onTransitionSelected(item)
        }
    }

    private fun sourceIndexForSpreadIdentity(identity: WebtoonSpreadPageIdentity): Int {
        val exactPageIndex = adapter.items.indexOfFirst { item ->
            item is ReaderPage && item.spreadIdentity() == identity
        }
        if (exactPageIndex >= 0) return exactPageIndex

        // The same chapter may have been rebuilt with a different page object or a
        // different page list. Its chapter position still gives us a valid ordering
        // anchor relative to pages from adjacent chapters.
        return adapter.items.indexOfFirst { item ->
            item is ReaderPage && item.spreadIdentity().chapter == identity.chapter
        }
    }

    private fun ReaderPage.spreadIdentity(): WebtoonSpreadPageIdentity =
        WebtoonSpreadPageIdentity(chapter.spreadChapterIdentity(), index)

    private fun ReaderChapter.spreadChapterIdentity(): WebtoonSpreadChapterIdentity =
        WebtoonSpreadChapterIdentity(chapter.manga_id.toString(), chapter.url)

    private fun disposeSpreadHost() {
        spreadGeneration++
        pendingSpreadChapterRefresh = null
        spreadRecycler?.apply {
            tapListener = null
            longTapListener = null
            adapter = null
            clearOnScrollListeners()
        }
        spreadAdapter?.clear()
        spreadRecycler?.let(root::removeView)
        spreadAdapter = null
        spreadPlan = null
        spreadOrientations.clear()
        spreadRecycler = null
        spreadLayoutManager = null
        spreadScrollDirection = 0
        spreadLastAcceptedPageIdentity = null
    }

    private fun disposeSplitScrollHost() {
        splitScrollController?.dispose()
        splitScrollController = null
        splitScrollHost?.leftRecycler?.apply {
            tapListener = null
            longTapListener = null
        }
        splitScrollHost?.rightRecycler?.apply {
            tapListener = null
            longTapListener = null
        }
        splitScrollHost?.setColumnAdapters(null, null)
        splitScrollHost?.let(root::removeView)
        splitScrollHost = null
        activeSplitRecycler = null
    }

    /**
     * Install the experimental Split Scroll projection over the authoritative
     * WebtoonAdapter sequence. The standard RecyclerView and adapter are retained
     * untouched so switching back is a safe fallback.
     */
    private fun installSplitScrollHost(
        initialSourceIndex: Int?,
        restoreViewport: Boolean = true,
    ) {
        val previousViewport = (if (restoreViewport) captureSplitScrollViewport() else null)
            ?: pendingSplitScrollViewportState?.let { state ->
                SplitScrollViewportSnapshot(
                    left = state.left?.let { SplitScrollViewportAnchor(it.page, it.topOffsetPx) },
                    right = state.right?.let { SplitScrollViewportAnchor(it.page, it.topOffsetPx) },
                )
            }
        // Remove the old column adapters before dropping the host. Detaching only
        // the host view leaves its RecyclerViews holding page holders and collectors.
        disposeSplitScrollHost()
        val splitWidthPreference = Injekt.get<ReaderPreferences>().dualPageSplitLeftWidth()
        val host = WebtoonSplitScrollHostView(activity).apply {
            layoutParams = ViewGroup.LayoutParams(MATCH_PARENT, MATCH_PARENT)
            setLeftWidthPercent(splitWidthPreference.get())
            onLeftWidthChanged = { splitWidthPreference.set(it) }
            setDoubleTapZoomEnabled(config.doubleTapZoom)
            setZoomOutDisabled(config.zoomOutDisabled)
        }
        splitScrollHost = host
        frame.isVisible = false
        root.addView(host, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))

        val plan = WebtoonSplitScrollPlan.create(
            items = adapter.items,
            isBoundary = { it is ChapterTransition },
            firstColumn = WebtoonSplitScrollPlan.Column.LEFT,
        )
        splitScrollController = WebtoonSplitScrollSegmentController(
            viewer = this,
            host = host,
            plan = plan,
            onSelection = ::onSplitScrollSelection,
            onBoundaryReady = { placement ->
                val transition = placement?.item as? ChapterTransition
                if (transition != null) {
                    val transitionView = ReaderTransitionView(activity).apply {
                        bind(transition, downloadManager, activity.viewModel.manga)
                    }
                    host.showBoundary(transitionView) {
                        // The trailing "no next chapter" transition is terminal. Advancing
                        // would enter the deliberately retained empty trailing segment and
                        // leave the reader blank; keep the final transition visible instead.
                        if (transition is ChapterTransition.Next && transition.to == null) {
                            activity.showMenu()
                        } else {
                            splitScrollController?.advancePastBoundary()
                        }
                    }
                }
            },
        )
        bindSplitScrollInteractions(host)
        val leftIndex = previousViewport?.left?.let { anchor ->
            adapter.items.indexOfFirst { it === anchor.page }.takeIf { it >= 0 }
        }
        val rightIndex = previousViewport?.right?.let { anchor ->
            adapter.items.indexOfFirst { it === anchor.page }.takeIf { it >= 0 }
        }
        val controller = splitScrollController
        val anchorsShareSegment = leftIndex == null ||
            rightIndex == null ||
            controller?.segmentIndexForSourceIndex(leftIndex) == controller?.segmentIndexForSourceIndex(rightIndex)
        val restoredViewport = if (anchorsShareSegment) {
            val restoredLeft = leftIndex?.let { index ->
                previousViewport?.left?.let { splitScrollController?.moveToSourceIndex(index, it.topOffset) }
            } == true
            val restoredRight = rightIndex?.let { index ->
                previousViewport?.right?.let { splitScrollController?.moveToSourceIndex(index, it.topOffset) }
            } == true
            restoredLeft || restoredRight
        } else {
            false
        }
        if (restoredViewport) {
            // Restoring the two anchors must not make the last-restored column the
            // active progress page; restore the actual selected page without scrolling.
            initialSourceIndex?.let { splitScrollController?.selectSourceIndex(it) }
        } else {
            initialSourceIndex?.let { splitScrollController?.moveToSourceIndex(it) }
        }
        pendingSplitScrollViewportState = null
    }

    /** Capture independent first-visible page anchors before rebuilding the two-column host. */
    private fun captureSplitScrollViewport(): SplitScrollViewportSnapshot? {
        val host = splitScrollHost ?: return null
        val controller = splitScrollController ?: return null

        fun capture(
            recycler: WebtoonRecyclerView,
            column: WebtoonSplitScrollHostState.Column,
        ): SplitScrollViewportAnchor? {
            val manager = recycler.layoutManager as? WebtoonLayoutManager ?: return null
            val position = manager.findFirstVisibleItemPosition()
            if (position == RecyclerView.NO_POSITION) return null
            val page = controller.pageAt(column, position) ?: return null
            val offset = manager.findViewByPosition(position)?.top ?: 0
            return SplitScrollViewportAnchor(page, offset)
        }

        return SplitScrollViewportSnapshot(
            left = capture(host.leftRecycler, WebtoonSplitScrollHostState.Column.LEFT),
            right = capture(host.rightRecycler, WebtoonSplitScrollHostState.Column.RIGHT),
        ).takeIf { it.left != null || it.right != null }
    }

    /**
     * Install the same tap/long-press navigation semantics as the standard
     * continuous reader, scoped to whichever independent column was touched.
     */
    private fun bindSplitScrollInteractions(host: WebtoonSplitScrollHostView) {
        fun bindColumn(
            recycler: WebtoonRecyclerView,
            column: WebtoonSplitScrollHostState.Column,
        ) {
            recycler.tapListener = { event ->
                activeSplitRecycler = recycler
                val width = recycler.width.coerceAtLeast(1)
                val height = recycler.originalHeight.coerceAtLeast(recycler.height).coerceAtLeast(1)
                val point = PointF(event.x / width, event.y / height)
                when (config.navigator.getAction(point)) {
                    NavigationRegion.MENU -> activity.toggleMenu()
                    NavigationRegion.NEXT, NavigationRegion.RIGHT -> recycler.scrollBy(0, scrollDistance)
                    NavigationRegion.PREV, NavigationRegion.LEFT -> recycler.scrollBy(0, -scrollDistance)
                }
            }
            recycler.longTapListener = { event ->
                if (activity.viewModel.state.value.menuVisible || config.longTapEnabled) {
                    val child = recycler.findChildViewUnder(event.x, event.y)
                    val position = child?.let(recycler::getChildAdapterPosition)
                        ?: RecyclerView.NO_POSITION
                    val page = splitScrollController?.pageAt(column, position)
                    if (page != null) {
                        activeSplitRecycler = recycler
                        activity.onPageLongTap(page)
                        true
                    } else {
                        false
                    }
                } else {
                    false
                }
            }
            recycler.addOnScrollListener(
                object : RecyclerView.OnScrollListener() {
                    override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) {
                        if ((dy > threshold || dy < -threshold) && activity.viewModel.state.value.menuVisible) {
                            activity.hideMenu()
                        }
                        if (dy < 0) {
                            val first = (recyclerView.layoutManager as? WebtoonLayoutManager)
                                ?.findFirstVisibleItemPosition() ?: RecyclerView.NO_POSITION
                            val page = splitScrollController?.pageAt(column, first)
                            if (page != null && page.number <= 2) {
                                val previous = adapter.items.firstOrNull() as? ChapterTransition.Prev
                                previous?.to?.let(activity::requestPreloadChapter)
                            }
                        }
                        val manager = recyclerView.layoutManager as? WebtoonLayoutManager
                        val last = manager?.findLastEndVisibleItemPosition() ?: RecyclerView.NO_POSITION
                        val page = splitScrollController?.pageAt(column, last)
                        if (page != null && page.chapter == adapter.currentChapter) {
                            val pages = page.chapter.pages.orEmpty()
                            if (pages.size - page.number < 5) {
                                val next = adapter.items.lastOrNull()
                                val chapter = (next as? ChapterTransition.Next)?.to
                                    ?: (next as? ReaderPage)?.chapter
                                chapter?.let(activity::requestPreloadChapter)
                            }
                        }
                    }
                },
            )
        }
        bindColumn(host.leftRecycler, WebtoonSplitScrollHostState.Column.LEFT)
        bindColumn(host.rightRecycler, WebtoonSplitScrollHostState.Column.RIGHT)
    }

    private fun checkAllowPreload(page: ReaderPage?): Boolean {
        // Page is transition page - preload allowed
        page ?: return true

        // Initial opening - preload allowed
        currentPage ?: return true

        val nextItem = adapter.items.getOrNull(adapter.items.size - 1)
        val nextChapter = (nextItem as? ChapterTransition.Next)?.to ?: (nextItem as? ReaderPage)?.chapter

        // Allow preload for
        // 1. Going between pages of same chapter
        // 2. Next chapter page
        return when (page.chapter) {
            (currentPage as? ReaderPage)?.chapter -> true
            nextChapter -> true
            else -> false
        }
    }

    /**
     * Returns the view this viewer uses.
     */
    override fun getView(): View {
        return root
    }

    /**
     * Destroys this viewer. Called when leaving the reader or swapping viewers.
     */
    override fun destroy() {
        // Gesture callbacks are stored on the RecyclerView independently of the viewer scope.
        // Clear them before teardown so a detached reader cannot retain this viewer/activity.
        recycler.tapListener = null
        recycler.longTapListener = null

        // Preference callbacks also hold viewer references and are not coroutine-scoped.
        config.imagePropertyChangedListener = null
        config.themeChangedListener = null
        config.doubleTapZoomChangedListener = null
        config.zoomPropertyChangedListener = null
        config.navigationModeChangedListener = null
        config.dualPagePresentationModeChangedListener = null

        splitScrollController?.dispose()
        splitScrollController = null
        splitScrollHost?.leftRecycler?.apply {
            tapListener = null
            longTapListener = null
        }
        splitScrollHost?.rightRecycler?.apply {
            tapListener = null
            longTapListener = null
        }
        splitScrollHost?.setColumnAdapters(null, null)
        splitScrollHost?.let(root::removeView)
        activeSplitRecycler = null
        splitScrollHost = null
        disposeSpreadHost()

        // Detach first so RecyclerView recycles its holders while the adapter is still valid.
        recycler.adapter = null
        adapter.clear()
        super.destroy()
        scope.cancel()
    }

    /**
     * Called from the RecyclerView listener when a [page] is marked as active. It notifies the
     * activity of the change and requests the preload of the next chapter if this is the last page.
     */
    private fun onPageSelected(page: ReaderPage, allowPreload: Boolean) {
        traceSpread(
            "VIEWER_PAGE_SELECTED",
            "page=${tracePage(page)} active=${traceChapter(adapter.currentChapter)} allowPreload=$allowPreload",
        )
        val pages = page.chapter.pages ?: return
        logcat { "onPageSelected: ${page.number}/${pages.size}" }
        activity.onPageSelected(page)

        // Preload next chapter once we're within the last 5 pages of the current chapter
        val inPreloadRange = pages.size - page.number < 5
        if (inPreloadRange && allowPreload && page.chapter == adapter.currentChapter) {
            logcat { "Request preload next chapter because we're at page ${page.number} of ${pages.size}" }
            val nextItem = adapter.items.getOrNull(adapter.items.size - 1)
            val transitionChapter =
                (nextItem as? ChapterTransition.Next)?.to ?: (nextItem as? ReaderPage)?.chapter
            if (transitionChapter != null) {
                logcat { "Requesting to preload chapter ${transitionChapter.chapter.chapter_number}" }
                activity.requestPreloadChapter(transitionChapter)
            }
        }
    }

    /**
     * Called from the RecyclerView listener when a [transition] is marked as active. It request the
     * preload of the destination chapter of the transition.
     */
    private fun onTransitionSelected(transition: ChapterTransition) {
        traceSpread(
            "TRANSITION_SELECTED",
            "type=${transition.javaClass.simpleName} " +
                "from=${traceChapter(transition.from)} to=${traceChapter(transition.to)}",
        )
        logcat { "onTransitionSelected: $transition" }
        val toChapter = transition.to
        if (toChapter != null) {
            logcat { "Request preload destination chapter because we're on the transition" }
            activity.requestPreloadChapter(toChapter)
        }
    }

    /**
     * Tells this viewer to set the given [chapters] as active.
     */
    override fun setChapters(chapters: ViewerChapters) {
        val sameCurrentChapter = adapter.currentChapter === chapters.currChapter
        val activeSpreadHost = spreadRecycler
        traceSpread(
            "SET_CHAPTERS",
            "sameCurrent=$sameCurrentChapter incoming=${traceChapter(chapters.currChapter)} " +
                "active=${traceChapter(adapter.currentChapter)} state=${activeSpreadHost?.scrollState} " +
                "currentType=${currentPage?.javaClass?.simpleName} " +
                "currentPage=${tracePage(currentPage as? ReaderPage)}",
        )
        if (
            config.dualPagePresentationMode == DualPagePresentationMode.SPREAD &&
            sameCurrentChapter &&
            activeSpreadHost != null &&
            activeSpreadHost.scrollState != RecyclerView.SCROLL_STATE_IDLE
        ) {
            // Preloading an adjacent chapter emits ReloadViewerChapters. Rebuilding the
            // source sequence during a fling invalidates visible adapter positions and can
            // make a stale row select an earlier chapter. Keep the latest refresh until idle.
            pendingSpreadChapterRefresh = chapters
            traceSpread("CHAPTER_REFRESH_QUEUED", "incoming=${traceChapter(chapters.currChapter)}")
            return
        }
        if (!sameCurrentChapter) pendingSpreadChapterRefresh = null

        val spreadViewportAnchor = if (
            config.dualPagePresentationMode == DualPagePresentationMode.SPREAD && sameCurrentChapter
        ) {
            val displayPosition =
                spreadLayoutManager?.findLastEndVisibleItemPosition() ?: RecyclerView.NO_POSITION
            val visibleItem = spreadAdapter?.sourceItemAt(displayPosition)
            when (visibleItem) {
                is ReaderPage -> visibleItem
                is ChapterTransition.Next -> visibleItem.to?.pages?.firstOrNull()
                    ?: visibleItem.from.pages?.lastOrNull()
                is ChapterTransition.Prev -> visibleItem.to?.pages?.lastOrNull()
                    ?: visibleItem.from.pages?.firstOrNull()
                else -> (currentPage as? ReaderPage)
            }
        } else {
            null
        }

        val firstLayout = recycler.isGone
        // Preserve only the transition that is currently being crossed. A Next transition
        // from the active chapter must not force the previous chapter's transition back
        // into the refreshed source list (and vice versa).
        val activeTransition = currentPage as? ChapterTransition
        val forcePrevTransition = config.alwaysShowChapterTransition ||
            (activeTransition is ChapterTransition.Prev && activeTransition.from === chapters.currChapter)
        val forceNextTransition = config.alwaysShowChapterTransition ||
            (activeTransition is ChapterTransition.Next && activeTransition.from === chapters.currChapter)
        // While crossing one boundary, do not let an unloaded chapter on the opposite
        // side reintroduce its transition during a viewer refresh.
        val suppressPrevTransition = !config.alwaysShowChapterTransition &&
            activeTransition is ChapterTransition.Next &&
            (
                activeTransition.from === chapters.currChapter ||
                    activeTransition.to === chapters.currChapter
                )
        val suppressNextTransition = !config.alwaysShowChapterTransition &&
            activeTransition is ChapterTransition.Prev &&
            (
                activeTransition.from === chapters.currChapter ||
                    activeTransition.to === chapters.currChapter
                )
        adapter.setChapters(
            chapters,
            forcePrevTransition,
            forceNextTransition,
            suppressPrevTransition,
            suppressNextTransition,
        )
        pageZoomStates.keys.removeAll { cachedPage -> adapter.items.none { it === cachedPage } }

        val pendingPageCandidate = pendingChapterPageSelection
        val pendingPage = pendingPageCandidate?.takeIf { it.chapter === chapters.currChapter }
        if (
            pendingPageCandidate != null &&
            pendingPage == null &&
            adapter.items.none { it === pendingPageCandidate }
        ) {
            pendingChapterPageSelection = null
        }
        val requestedPage = pendingPage ?: spreadViewportAnchor?.takeIf { page ->
            adapter.items.any { it === page }
        } ?: chapters.currChapter.pages?.let { pages ->
            pages.getOrNull(chapters.currChapter.requestedPage.coerceAtLeast(0)) ?: pages.lastOrNull()
        }
        val requestedSourceIndex = requestedPage?.let { page -> adapter.items.indexOfFirst { it === page } }?.takeIf {
            it >=
                0
        }
        if (pendingPage != null) pendingChapterPageSelection = null
        when (config.dualPagePresentationMode) {
            DualPagePresentationMode.SPLIT_SCROLL -> {
                disposeSpreadHost()
                installSplitScrollHost(requestedSourceIndex, restoreViewport = false)
                recycler.isVisible = false
                return
            }
            DualPagePresentationMode.SPREAD -> {
                disposeSplitScrollHost()
                installSpreadHost(requestedSourceIndex)
                recycler.isVisible = false
                return
            }
            DualPagePresentationMode.NONE -> {
                disposeSplitScrollHost()
                disposeSpreadHost()
                frame.isVisible = true
                recycler.isVisible = true
            }
        }

        if (pendingPage != null && config.dualPagePresentationMode == DualPagePresentationMode.NONE) {
            moveToPage(pendingPage)
            recycler.isVisible = true
        } else if (firstLayout) {
            logcat { "Recycler first layout" }
            val pages = chapters.currChapter.pages ?: return
            val requestedPage = chapters.currChapter.requestedPage.coerceAtLeast(0)
            val page = pages.getOrNull(requestedPage) ?: pages.lastOrNull() ?: return
            moveToPage(page)
            recycler.isVisible = true
        }
    }

    /**
     * Tells this viewer to move to the given [page].
     */
    override fun moveToPage(page: ReaderPage) {
        // Explicit navigation starts a new position target; do not inherit a prior fling's
        // directional selection guard.
        spreadScrollDirection = 0
        val position = adapter.items.indexOfFirst { it === page }
        if (position == -1 && page.chapter === activity.viewModel.state.value.currentChapter) {
            // Toolbar navigation can request page zero before the StateFlow collector has
            // delivered the new chapter to this viewer. Keep that exact page until setChapters.
            pendingChapterPageSelection = page
            return
        }
        if (position != -1 && config.dualPagePresentationMode == DualPagePresentationMode.SPLIT_SCROLL) {
            splitScrollController?.moveToSourceIndex(position)
            return
        }
        if (position != -1 && config.dualPagePresentationMode == DualPagePresentationMode.SPREAD) {
            val displayPosition = spreadAdapter?.displayIndexForSource(position) ?: -1
            if (displayPosition >= 0) {
                spreadPreferredSourceIndex = position
                spreadLayoutManager?.scrollToPositionWithOffset(displayPosition, 0)
                onSpreadScrolled(displayPosition, position)
            }
            return
        }
        if (position != -1) {
            layoutManager.scrollToPositionWithOffset(position, 0)
            if (layoutManager.findLastEndVisibleItemPosition() == -1) {
                onScrolled(pos = position)
            }
        } else {
            logcat { "Page $page not found in adapter" }
        }
    }

    fun onScrolled(pos: Int? = null) {
        val position = pos ?: layoutManager.findLastEndVisibleItemPosition()
        val item = adapter.items.getOrNull(position)
        val allowPreload = checkAllowPreload(item as? ReaderPage)
        if (item != null && currentPage !== item) {
            currentPage = item
            when (item) {
                is ReaderPage -> onPageSelected(item, allowPreload)
                is ChapterTransition -> onTransitionSelected(item)
            }
        }
    }

    /**
     * Forward a source-index-resolved Split Scroll selection through the same
     * activity callbacks used by the standard Webtoon viewer.
     *
     * The experimental host reports original source indices through the coordinator.
     * This method validates the authoritative item identity before dispatching the
     * same page/progress/preload callbacks as the standard Webtoon viewer.
     */
    internal fun onSplitScrollSelection(
        result: WebtoonSplitScrollSelectionCoordinator.Result,
    ) {
        if (!result.accepted) return
        val selection = result.selection ?: return

        // A segment plan is only a projection. Before forwarding progress or preload,
        // verify that its original index still resolves to the same authoritative item.
        // This rejects callbacks made stale by chapter replacement or inserted split pages.
        val item = adapter.items.getOrNull(selection.sourceIndex) ?: return
        if (item !== selection.item) return
        if (currentPage === item) return

        val allowPreload = checkAllowPreload(item as? ReaderPage)
        currentPage = item
        when (item) {
            is ReaderPage -> onPageSelected(item, allowPreload)
            is ChapterTransition -> onTransitionSelected(item)
        }
    }

    /**
     * Scrolls up by [scrollDistance].
     */
    private fun scrollUp() {
        val target = activeSplitRecycler
        if (target != null && config.dualPagePresentationMode == DualPagePresentationMode.SPLIT_SCROLL) {
            target.scrollBy(0, -scrollDistance)
            return
        }
        if (config.usePageTransitions) {
            recycler.smoothScrollBy(0, -scrollDistance)
        } else {
            recycler.scrollBy(0, -scrollDistance)
        }
    }

    /**
     * Scrolls down by [scrollDistance].
     */
    private fun scrollDown() {
        val target = activeSplitRecycler
        if (target != null && config.dualPagePresentationMode == DualPagePresentationMode.SPLIT_SCROLL) {
            target.scrollBy(0, scrollDistance)
            return
        }
        if (config.usePageTransitions) {
            recycler.smoothScrollBy(0, scrollDistance)
        } else {
            recycler.scrollBy(0, scrollDistance)
        }
    }

    /**
     * Called from the containing activity when a key [event] is received. It should return true
     * if the event was handled, false otherwise.
     */
    override fun handleKeyEvent(event: KeyEvent): Boolean {
        val isUp = event.action == KeyEvent.ACTION_UP

        when (event.keyCode) {
            KeyEvent.KEYCODE_VOLUME_DOWN -> {
                if (!config.volumeKeysEnabled || activity.viewModel.state.value.menuVisible) {
                    return false
                } else if (isUp) {
                    if (!config.volumeKeysInverted) scrollDown() else scrollUp()
                }
            }
            KeyEvent.KEYCODE_VOLUME_UP -> {
                if (!config.volumeKeysEnabled || activity.viewModel.state.value.menuVisible) {
                    return false
                } else if (isUp) {
                    if (!config.volumeKeysInverted) scrollUp() else scrollDown()
                }
            }
            KeyEvent.KEYCODE_MENU -> if (isUp) activity.toggleMenu()

            KeyEvent.KEYCODE_DPAD_LEFT,
            KeyEvent.KEYCODE_DPAD_UP,
            KeyEvent.KEYCODE_PAGE_UP,
            -> if (isUp) scrollUp()

            KeyEvent.KEYCODE_DPAD_RIGHT,
            KeyEvent.KEYCODE_DPAD_DOWN,
            KeyEvent.KEYCODE_PAGE_DOWN,
            -> if (isUp) scrollDown()
            else -> return false
        }
        return true
    }

    /**
     * Called from the containing activity when a generic motion [event] is received. It should
     * return true if the event was handled, false otherwise.
     */
    override fun handleGenericMotionEvent(event: MotionEvent): Boolean {
        return false
    }

    /**
     * Notifies adapter of changes around the current page to trigger a relayout in the recycler.
     * Used when an image configuration is changed.
     */
    private fun refreshAdapter() {
        val position = layoutManager.findLastEndVisibleItemPosition()
        adapter.refresh()
        adapter.notifyItemRangeChanged(
            max(0, position - 3),
            min(position + 3, adapter.itemCount - 1),
        )
    }
}

// Double the cache size to reduce rebinds/recycles incurred by the extra layout space on scroll direction changes
private const val RECYCLER_VIEW_CACHE_SIZE = 4

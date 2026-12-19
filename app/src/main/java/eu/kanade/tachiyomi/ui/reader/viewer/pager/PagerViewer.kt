package eu.kanade.tachiyomi.ui.reader.viewer.pager

import android.graphics.PointF
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup.LayoutParams
import android.widget.FrameLayout
import androidx.core.view.children
import androidx.core.view.isGone
import androidx.core.view.isVisible
import androidx.recyclerview.widget.RecyclerView
import androidx.viewpager.widget.ViewPager
import eu.kanade.tachiyomi.R
import eu.kanade.tachiyomi.data.download.manga.MangaDownloadManager
import eu.kanade.tachiyomi.ui.reader.ReaderActivity
import eu.kanade.tachiyomi.ui.reader.model.ChapterTransition
import eu.kanade.tachiyomi.ui.reader.model.InsertPage
import eu.kanade.tachiyomi.ui.reader.model.ReaderPage
import eu.kanade.tachiyomi.ui.reader.model.ViewerChapters
import eu.kanade.tachiyomi.ui.reader.setting.DualPagePresentationMode
import eu.kanade.tachiyomi.ui.reader.setting.ReaderPreferences
import eu.kanade.tachiyomi.ui.reader.viewer.ReaderPageImageView
import eu.kanade.tachiyomi.ui.reader.viewer.ReaderPageViewportAnchor
import eu.kanade.tachiyomi.ui.reader.viewer.ReaderPageViewportState
import eu.kanade.tachiyomi.ui.reader.viewer.ReaderPageViewportStateOwner
import eu.kanade.tachiyomi.ui.reader.viewer.ReaderPageZoomStateOwner
import eu.kanade.tachiyomi.ui.reader.viewer.Viewer
import eu.kanade.tachiyomi.ui.reader.viewer.ViewerNavigation.NavigationRegion
import eu.kanade.tachiyomi.util.system.createReaderThemeContext
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import tachiyomi.core.common.util.system.logcat
import uy.kohesive.injekt.injectLazy
import kotlin.math.min

/**
 * Implementation of a [Viewer] to display pages with a [ViewPager].
 */
@Suppress("LeakingThis")
abstract class PagerViewer(
    val activity: ReaderActivity,
) : Viewer, ReaderPageZoomStateOwner, ReaderPageViewportStateOwner {

    val downloadManager: MangaDownloadManager by injectLazy()

    private val readerPreferences: ReaderPreferences by injectLazy()

    private val scope = MainScope()

    /**
     * View pager used by this viewer. It's abstract to implement L2R, R2L and vertical pagers on
     * top of this class.
     */
    val pager = createPager()

    /**
     * Stored separately so it can be detached during viewer teardown. The listener captures
     * this viewer and its activity through onPageChange and is otherwise retained by ViewPager.
     */
    private val pageChangeListener = object : ViewPager.SimpleOnPageChangeListener() {
        override fun onPageSelected(position: Int) {
            if (!activity.isScrollingThroughPages) {
                activity.hideMenu()
            }
            if (!suppressPagerSelectionCallbacks) {
                onPageChange(position)
            }
        }

        override fun onPageScrollStateChanged(state: Int) {
            isIdle = state == ViewPager.SCROLL_STATE_IDLE
            if (state == ViewPager.SCROLL_STATE_IDLE && spreadProjectionRebuildPending) {
                spreadProjectionRebuildPending = false
                rebuildSpreadProjection()
            }
        }
    }

    /**
     * Configuration used by the pager, like allow taps, scale mode on images, page transitions...
     */
    val config = PagerConfig(this, scope)

    /**
     * Adapter of the pager.
     */
    private val adapter = PagerViewerAdapter(this)

    /** Stable root allows the paged reader to swap between ViewPager and Split Scroll. */
    private val root = FrameLayout(activity)
    private var splitScrollHost: PagerSplitScrollHostView? = null
    private var splitScrollController: PagerSplitScrollSegmentController? = null
    private var pendingSplitScrollViewportState: ReaderPageViewportState? = null
    private var activeBoundaryHolder: PagerTransitionHolder? = null

    /** Immutable Spread projection currently installed in the pager adapter. */
    private var activeSpreadProjection: SpreadAdapterProjection<Any>? = null

    /**
     * Currently active item. It can be a chapter page or a chapter transition.
     */
    private var currentPage: Any? = null
    private var currentPageForward = true

    /** Zoom state survives holder disposal while switching reader presentations. */
    private val pageZoomStates = java.util.IdentityHashMap<ReaderPage, ReaderPageImageView.ImageZoomState>()

    /** Decoded image orientation survives holder replacement during Spread regrouping. */
    private val spreadPageOrientations = java.util.IdentityHashMap<ReaderPage, Boolean>()

    /** Original source index requested by moveToPage while the pager changes display units. */
    private var pendingSourceSelectionIndex: Int? = null

    /** Page requested before a deferred chapter update reaches the pager adapter. */
    private var pendingChapterPageSelection: ReaderPage? = null

    /**
     * Adapter projection changes can synchronously dispatch onPageSelected with an index
     * from the old presentation. Ignore those transient callbacks and resolve the retained
     * source-page identity once the new projection and current item are both installed.
     */
    private var suppressPagerSelectionCallbacks = false

    /** Defer orientation-driven regrouping until an active swipe has fully settled. */
    private var spreadProjectionRebuildPending = false

    /**
     * Viewer chapters to set when the pager enters idle mode. Otherwise, if the view was settling
     * or dragging, there'd be a noticeable and annoying jump.
     */
    private var awaitingIdleViewerChapters: ViewerChapters? = null

    /**
     * Whether the view pager is currently in idle mode. It sets the awaiting chapters if setting
     * this field to true.
     */
    private var isIdle = true
        set(value) {
            field = value
            if (value) {
                awaitingIdleViewerChapters?.let { viewerChapters ->
                    setChaptersInternal(viewerChapters)
                    awaitingIdleViewerChapters = null
                    if (viewerChapters.currChapter.pages?.size == 1) {
                        adapter.nextTransition?.to?.let(activity::requestPreloadChapter)
                    }
                }
            }
        }

    init {
        pager.isVisible = false // Don't layout the pager yet
        pager.layoutParams = FrameLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT)
        root.addView(pager)
        pager.isFocusable = false
        pager.offscreenPageLimit = 1
        pager.id = R.id.reader_pager
        pager.adapter = adapter
        pager.addOnPageChangeListener(pageChangeListener)
        pager.tapListener = { event -> handleTap(event, pager) }
        pager.longTapListener = f@{ event ->
            if (activity.viewModel.state.value.menuVisible || config.longTapEnabled) {
                // In Spread mode the long-pressed page may not be the selected page.
                val item = pager.findPageHolderAt(event.rawX, event.rawY)?.item as? ReaderPage
                    ?: adapter.sourceItemAtDisplay(pager.currentItem) as? ReaderPage
                if (item != null) {
                    activity.onPageLongTap(item)
                    return@f true
                }
            }
            false
        }

        config.dualPageSplitChangedListener = { enabled ->
            if (!enabled) {
                cleanupPageSplit()
            }
        }

        config.imagePropertyChangedListener = {
            refreshAdapter()
        }

        config.spreadLayoutChangedListener = {
            rebuildSpreadProjection()
        }

        config.dualPagePresentationModeChangedListener = { mode ->
            when (mode) {
                DualPagePresentationMode.SPLIT_SCROLL -> {
                    clearSpreadPresentation()
                    installSplitScrollPresentation()
                }
                DualPagePresentationMode.SPREAD -> {
                    leaveSplitScrollPresentation()
                    rebuildSpreadProjection()
                }
                DualPagePresentationMode.NONE -> {
                    leaveSplitScrollPresentation()
                    clearSpreadPresentation()
                }
            }
        }

        setSpreadPageOrientationChangedListener {
            rebuildSpreadProjection()
        }

        config.navigationModeChangedListener = {
            val showOnStart = config.navigationOverlayOnStart || config.forceNavigationOverlay
            activity.binding.navigationOverlay.setNavigation(config.navigator, showOnStart)
        }
    }

    override fun destroy() {
        // Dispose the alternate host before releasing the authoritative source adapter.
        leaveSplitScrollPresentation()
        // Stop selection callbacks before adapter detachment can trigger pager updates.
        pager.removeOnPageChangeListener(pageChangeListener)
        // Detach the adapter while the pager is still alive. ViewPager destroys its
        // instantiated items here, allowing PagerViewerAdapter to permanently dispose
        // both direct holders and holders nested inside presentation containers.
        pager.adapter = null
        // Pager's gesture detector owns these callbacks independently of its adapter.
        // Clear them so a detached pager cannot retain this viewer and its activity.
        pager.tapListener = null
        pager.longTapListener = null

        // The adapter has now disposed instantiated holders; release its remaining page models.
        adapter.clear()
        currentPage = null
        awaitingIdleViewerChapters = null

        // Preference observers are scoped, while these callbacks are explicit viewer references.
        config.dualPageSplitChangedListener = null
        config.dualPagePresentationModeChangedListener = null
        config.spreadLayoutChangedListener = null
        spreadPageOrientationChangedListener = null
        activeSpreadProjection = null
        spreadPageOrientations.clear()
        config.imagePropertyChangedListener = null
        config.navigationModeChangedListener = null

        super.destroy()
        scope.cancel()
    }

    /**
     * Creates a new ViewPager.
     */
    abstract fun createPager(): Pager

    /**
     * Returns the view this viewer uses.
     */
    override fun getView(): View {
        return root
    }

    /** Route confirmed taps from either the pager or Split Scroll host through one navigator. */
    private fun handleTap(event: MotionEvent, target: View) {
        val viewPosition = IntArray(2)
        target.getLocationOnScreen(viewPosition)
        val viewPositionRelativeToWindow = IntArray(2)
        target.getLocationInWindow(viewPositionRelativeToWindow)
        if (target.width <= 0 || target.height <= 0) return
        val position = PointF(
            (event.rawX - viewPosition[0] + viewPositionRelativeToWindow[0]) / target.width,
            (event.rawY - viewPosition[1] + viewPositionRelativeToWindow[1]) / target.height,
        )
        when (config.navigator.getAction(position)) {
            NavigationRegion.MENU -> activity.toggleMenu()
            NavigationRegion.NEXT -> moveToNext()
            NavigationRegion.PREV -> moveToPrevious()
            NavigationRegion.RIGHT -> moveRightAt(event.rawX, event.rawY)
            NavigationRegion.LEFT -> moveLeftAt(event.rawX, event.rawY)
        }
    }

    /**
     * Returns the PagerPageHolder for the provided page
     */
    private fun getPageHolder(page: ReaderPage): PagerPageHolder? =
        splitScrollController?.holderFor(page) ?: pager.findPageHolder(page)

    /**
     * Signal used by the live Spread projection. Orientation is only reliable
     * after the holder reports a successfully decoded image; consumers must preserve the
     * current source-page anchor before rebuilding display units.
     */
    internal var spreadPageOrientationChangedListener: ((ReaderPage) -> Unit)? = null
        private set

    internal fun onSpreadPageOrientationKnown(page: ReaderPage, orientation: Boolean?) {
        if (config.dualPagePresentationMode != DualPagePresentationMode.SPREAD || orientation == null) return
        if (adapter.items.none { it === page } || spreadPageOrientations[page] == orientation) return
        spreadPageOrientations[page] = orientation
        spreadPageOrientationChangedListener?.invoke(page)
    }

    internal fun onSpreadPageOrientationReady(page: ReaderPage) {
        onSpreadPageOrientationKnown(page, getPageHolder(page)?.isPortraitForSpread)
    }

    internal fun setSpreadPageOrientationChangedListener(listener: ((ReaderPage) -> Unit)?) {
        spreadPageOrientationChangedListener = listener
    }

    /**
     * Returns decoded orientation only for an instantiated page holder.
     * Pages not currently decoded remain ineligible for Spread pairing.
     */
    internal fun isPortraitPageForSpread(page: ReaderPage): Boolean? =
        spreadPageOrientations[page] ?: getPageHolder(page)?.isPortraitForSpread?.also {
            spreadPageOrientations[page] = it
        }

    /**
     * Spread presentation nests the original page holders inside a frame. Search the
     * pager's view tree so selection and pan navigation keep resolving the same holder.
     */
    private fun android.view.ViewGroup.findPageHolder(page: ReaderPage): PagerPageHolder? =
        children.firstNotNullOfOrNull { child ->
            when {
                child is PagerPageHolder && child.item === page -> child
                child is android.view.ViewGroup -> child.findPageHolder(page)
                else -> null
            }
        }

    /**
     * Called when a new page (either a [ReaderPage] or [ChapterTransition]) is marked as active
     */
    private fun onPageChange(position: Int) {
        val projection = activeSpreadProjection
        val pendingIndex = pendingSourceSelectionIndex?.let { requestedIndex ->
            pendingSourceSelectionIndex = null
            requestedIndex.takeIf { adapter.displayIndexForSource(it) == position }
        }
        val sourceIndex = if (projection != null) {
            SpreadAdapterNavigationMap.adapterIndexForDisplay(
                projection.units,
                position,
                pendingIndex ?: adapter.items.indexOfFirst { it === currentPage }.takeIf { it >= 0 },
            )
        } else {
            position
        }
        onSourceIndexSelected(sourceIndex)
    }

    /** Shared source-index selection path for pager and independent Split Scroll columns. */
    private fun onSourceIndexSelected(sourceIndex: Int?) {
        val page = sourceIndex?.let(adapter.items::getOrNull) ?: return
        if (currentPage === page) return
        val allowPreload = checkAllowPreload(page as? ReaderPage)
        val forward = when {
            currentPage is ReaderPage && page is ReaderPage -> {
                PagerSelectionDirection.isForwardBetweenPages(
                    currentPageNumber = (currentPage as ReaderPage).number,
                    nextPageNumber = page.number,
                    isRightToLeft = this is R2LPagerViewer,
                    nextIsInsertPage = page is InsertPage,
                )
            }
            currentPage is ChapterTransition && page is ReaderPage -> {
                val transition = currentPage as ChapterTransition
                PagerSelectionDirection.isForwardFromTransition(
                    isPreviousTransition = transition is ChapterTransition.Prev,
                    pageMatchesFromChapter = page.chapter == transition.from,
                    pageMatchesToChapter = page.chapter == transition.to,
                )
            }
            else -> true
        }
        currentPage = page
        currentPageForward = forward
        when (page) {
            is ReaderPage -> onReaderPageSelected(page, allowPreload, forward)
            is ChapterTransition -> onTransitionSelected(page)
        }
    }

    private fun checkAllowPreload(page: ReaderPage?): Boolean {
        // Page is transition page - preload allowed
        page ?: return true

        // Initial opening - preload allowed
        currentPage ?: return true

        // Allow preload for
        // 1. Going to next chapter from chapter transition
        // 2. Going between pages of same chapter
        // 3. Next chapter page
        return when (page.chapter) {
            (currentPage as? ChapterTransition.Next)?.to -> true
            (currentPage as? ReaderPage)?.chapter -> true
            adapter.nextTransition?.to -> true
            else -> false
        }
    }

    /**
     * Called when a [ReaderPage] is marked as active. It notifies the
     * activity of the change and requests the preload of the next chapter if this is the last page.
     */

    /** A Split Scroll row can bind after its source page was already selected. */
    internal fun savePageZoomState(page: ReaderPage, state: ReaderPageImageView.ImageZoomState) {
        pageZoomStates[page] = state
    }

    override fun exportPageViewportState(): ReaderPageViewportState? {
        if (config.dualPagePresentationMode != DualPagePresentationMode.SPLIT_SCROLL) return null
        val snapshot = splitScrollController?.captureViewportSnapshot() ?: return null
        return ReaderPageViewportState(
            left = snapshot.left?.let { ReaderPageViewportAnchor(it.page, it.offsetPx) },
            right = snapshot.right?.let { ReaderPageViewportAnchor(it.page, it.offsetPx) },
        )
    }

    override fun importPageViewportState(state: ReaderPageViewportState?) {
        pendingSplitScrollViewportState = state
    }

    internal fun restorePageZoomState(page: ReaderPage, holder: PagerPageHolder) {
        pageZoomStates.remove(page)?.let(holder::restoreZoomState)
    }

    override fun exportPageZoomStates(): java.util.IdentityHashMap<ReaderPage, ReaderPageImageView.ImageZoomState> =
        java.util.IdentityHashMap(pageZoomStates).also { pageZoomStates.clear() }

    override fun importPageZoomStates(
        states: java.util.IdentityHashMap<ReaderPage, ReaderPageImageView.ImageZoomState>,
    ) {
        pageZoomStates.putAll(states)
    }

    internal fun onSplitScrollPageHolderBound(page: ReaderPage, holder: PagerPageHolder) {
        if (currentPage === page) holder.onPageSelected(currentPageForward)
    }

    /**
     * Returns the source page-number range represented by the active Spread pair.
     * Single-page units and non-Spread presentations keep the ordinary page counter.
     */
    private fun spreadPageRangeFor(page: ReaderPage): Pair<Int, Int>? {
        if (config.dualPagePresentationMode != DualPagePresentationMode.SPREAD) return null
        val pair = activeSpreadProjection?.units?.firstOrNull { unit ->
            unit is SpreadAdapterItemMapper.Unit.Pair<*> &&
                (unit.first === page || unit.second === page)
        } as? SpreadAdapterItemMapper.Unit.Pair<*> ?: return null
        val first = pair.first as? ReaderPage ?: return null
        val second = pair.second as? ReaderPage ?: return null
        return minOf(first.number, second.number) to maxOf(first.number, second.number)
    }

    private fun onReaderPageSelected(page: ReaderPage, allowPreload: Boolean, forward: Boolean) {
        val pages = page.chapter.pages ?: return
        logcat { "onReaderPageSelected: ${page.number}/${pages.size}" }
        activity.onPageSelected(page, spreadPageRangeFor(page))

        // Notify holder of page change
        getPageHolder(page)?.onPageSelected(forward)

        // Skip preload on inserts it causes unwanted page jumping
        if (page is InsertPage) {
            return
        }

        // Preload next chapter once we're within the last 5 pages of the current chapter
        val inPreloadRange = pages.size - page.number < 5
        if (inPreloadRange && allowPreload && page.chapter == adapter.currentChapter) {
            logcat { "Request preload next chapter because we're at page ${page.number} of ${pages.size}" }
            adapter.nextTransition?.to?.let(activity::requestPreloadChapter)
        }
    }

    /**
     * Called when a [ChapterTransition] is marked as active. It request the
     * preload of the destination chapter of the transition.
     */
    private fun onTransitionSelected(transition: ChapterTransition) {
        logcat { "onTransitionSelected: $transition" }
        val toChapter = transition.to
        if (toChapter != null) {
            logcat { "Request preload destination chapter because we're on the transition" }
            activity.requestPreloadChapter(toChapter)
        } else if (transition is ChapterTransition.Next) {
            // No more chapters, show menu because the user is probably going to close the reader
            activity.showMenu()
        }
    }

    /**
     * Rebuild the display projection from the authoritative effective adapter sequence.
     * Only decoded portrait pages can pair; unknown pages remain single until their own
     * orientation callback arrives. The active ReaderPage is retained by identity.
     */
    private fun rebuildSpreadProjection() {
        if (config.dualPagePresentationMode != DualPagePresentationMode.SPREAD) {
            spreadProjectionRebuildPending = false
            return
        }
        if (adapter.items.isEmpty()) return

        // Replacing the ViewPager adapter projection during a drag changes the page
        // indices underneath the gesture. ViewPager then settles back to the old
        // selected item, making forward swipes feel as if the next page is pulled back.
        // Keep the latest requested rebuild and apply it only after the gesture settles.
        if (!isIdle) {
            spreadProjectionRebuildPending = true
            return
        }

        val activeChapter = adapter.currentChapter
        val currentChapterPages = activeChapter?.pages
        val pendingActivePage = pendingChapterPageSelection?.takeIf { page ->
            page.chapter === activeChapter && adapter.items.any { it === page }
        }
        val retainedActivePage = (currentPage as? ReaderPage)?.takeIf { page ->
            page.chapter === activeChapter && adapter.items.any { it === page }
        }
        val retainedActiveTransition = when (val transition = currentPage as? ChapterTransition) {
            is ChapterTransition.Next -> {
                adapter.nextTransition?.takeIf { it.from === activeChapter }
            }
            is ChapterTransition.Prev -> {
                adapter.items.filterIsInstance<ChapterTransition.Prev>()
                    .firstOrNull { it.from === activeChapter && it.to === transition.to }
            }
            else -> null
        }
        // A page from the previous chapter can remain in the adapter as a transition
        // neighbor after the ViewModel activates the next chapter. It must not remain
        // the Spread anchor: that would preserve the old chapter's page position and
        // allow a stale ViewPager callback to reactivate it. Keep a page only when it
        // belongs to the active chapter; otherwise anchor to the active transition or
        // the active chapter's requested page.
        val requestedActivePage = activeChapter?.let { chapter ->
            chapter.pages?.let { pages ->
                pages.getOrNull(chapter.requestedPage.coerceAtLeast(0)) ?: pages.lastOrNull()
            }
        }?.takeIf { page -> adapter.items.any { it === page } }
        val selectedItem = pendingActivePage
            ?: retainedActivePage
            ?: retainedActiveTransition
            ?: requestedActivePage
            ?: currentPage?.takeIf { selected -> adapter.items.any { it === selected } }
            ?: adapter.sourceItemAtDisplay(pager.currentItem)
        val coverPage = if (this is R2LPagerViewer) {
            currentChapterPages?.lastOrNull()
        } else {
            currentChapterPages?.firstOrNull()
        }
        val coverPageIndex = coverPage?.let { page ->
            adapter.items.indexOfFirst { it === page }.takeIf { it >= 0 }
        }
        val projection = SpreadAdapterProjection.buildReaderPagesAnchoredToItem(
            adapterItems = adapter.items,
            selectedItem = selectedItem,
            isPortraitPage = ::isPortraitPageForSpread,
            firstPageSingle = config.firstPageSingle,
            firstPageIndex = coverPageIndex,
        )
        if (projection.units.isEmpty()) return
        if (activeSpreadProjection?.let { sameSpreadUnits(it.units, projection.units) } == true) return

        val selectedSourceIndex = adapter.items.indexOfFirst { it === selectedItem }
            .takeIf { it >= 0 }
            ?: projection.units.firstOrNull()?.let {
                when (it) {
                    is SpreadAdapterItemMapper.Unit.Single -> it.adapterIndex
                    is SpreadAdapterItemMapper.Unit.Pair -> it.firstAdapterIndex
                }
            }
        val displayIndex = selectedSourceIndex?.let {
            SpreadAdapterNavigationMap.displayIndexForAdapter(projection.units, it)
        } ?: -1

        suppressPagerSelectionCallbacks = true
        try {
            if (!adapter.setSpreadProjection(projection, this is R2LPagerViewer)) return
            activeSpreadProjection = projection
            if (displayIndex >= 0 && displayIndex != pager.currentItem) {
                // Projection regrouping is a structural index correction, not a user swipe.
                pager.setCurrentItem(displayIndex, false)
            }
        } finally {
            suppressPagerSelectionCallbacks = false
        }
        // Resolve selection only after the adapter and ViewPager agree on the new display index.
        if (displayIndex >= 0) onPageChange(displayIndex)
    }

    private fun sameSpreadUnits(
        first: List<SpreadAdapterItemMapper.Unit<Any>>,
        second: List<SpreadAdapterItemMapper.Unit<Any>>,
    ): Boolean {
        if (first.size != second.size) return false
        return first.indices.all { index ->
            when (val left = first[index]) {
                is SpreadAdapterItemMapper.Unit.Single -> {
                    val right = second[index] as? SpreadAdapterItemMapper.Unit.Single<Any>
                    right != null && left.adapterIndex == right.adapterIndex && left.item === right.item
                }
                is SpreadAdapterItemMapper.Unit.Pair -> {
                    val right = second[index] as? SpreadAdapterItemMapper.Unit.Pair<Any>
                    right != null &&
                        left.firstAdapterIndex == right.firstAdapterIndex &&
                        left.secondAdapterIndex == right.secondAdapterIndex &&
                        left.first === right.first &&
                        left.second === right.second
                }
            }
        }
    }

    /** Return to one adapter item per page without changing the active source-page identity. */
    private fun clearSpreadPresentation() {
        val selectedSourceIndex = currentPage?.let { selected ->
            adapter.items.indexOfFirst { it === selected }
        } ?: -1
        suppressPagerSelectionCallbacks = true
        try {
            activeSpreadProjection = null
            adapter.clearSpreadProjection()
            if (selectedSourceIndex >= 0 && selectedSourceIndex < adapter.items.size) {
                if (pager.currentItem != selectedSourceIndex) {
                    pager.setCurrentItem(selectedSourceIndex, false)
                }
            }
        } finally {
            suppressPagerSelectionCallbacks = false
        }
        // Do not let an intermediate adapter notification redefine the active source page.
        if (selectedSourceIndex >= 0) onSourceIndexSelected(selectedSourceIndex)
    }

    /**
     * Tells this viewer to set the given [chapters] as active. If the pager is currently idle,
     * it sets the chapters immediately, otherwise they are saved and set when it becomes idle.
     */
    override fun setChapters(chapters: ViewerChapters) {
        if (isIdle) {
            setChaptersInternal(chapters)
        } else {
            awaitingIdleViewerChapters = chapters
        }
    }

    /**
     * Sets the active [chapters] on this pager.
     */
    private fun setChaptersInternal(chapters: ViewerChapters) {
        val forceTransition = config.alwaysShowChapterTransition ||
            currentPage is ChapterTransition
        // Invalidate column placements before the authoritative source list is mutated.
        if (splitScrollHost != null) {
            splitScrollController?.dispose()
            splitScrollController = null
        }
        activeSpreadProjection = null
        // setChapters() replaces the authoritative source list and calls notifyDataSetChanged().
        // ViewPager can synchronously report its old display position during that notification.
        // In Spread mode that position belongs to the previous projection; interpreting it
        // against the new source list can select page zero of the previous chapter and activate
        // that chapter again. Suppress only this transient callback, then let the rebuilt
        // projection resolve the retained currentPage identity.
        val wasSuppressingCallbacks = suppressPagerSelectionCallbacks
        suppressPagerSelectionCallbacks = true
        val insertPageToSelect = try {
            adapter.setChapters(chapters, forceTransition)
        } finally {
            suppressPagerSelectionCallbacks = wasSuppressingCallbacks
        }
        // Keep cached zoom only for exact page instances in the new source sequence.
        pageZoomStates.keys.removeAll { cachedPage -> adapter.items.none { it === cachedPage } }
        spreadPageOrientations.keys.removeAll { cachedPage -> adapter.items.none { it === cachedPage } }

        // Layout the active presentation once a chapter is being set
        if (config.dualPagePresentationMode == DualPagePresentationMode.SPLIT_SCROLL) {
            val requestedPage = chapters.currChapter.pages?.let { pages ->
                pages.getOrNull(chapters.currChapter.requestedPage.coerceAtLeast(0)) ?: pages.lastOrNull()
            }
            val requestedIndex = requestedPage?.let { page -> adapter.items.indexOfFirst { it === page } }
                ?.takeIf { it >= 0 }
            if (splitScrollHost == null) {
                installSplitScrollPresentation(requestedIndex)
            } else {
                rebuildSplitScrollPresentation(requestedIndex)
            }
        } else {
            rebuildSpreadProjection()
        }

        if (pager.isGone && splitScrollHost == null) {
            logcat { "Pager first layout" }
            val pages = chapters.currChapter.pages ?: return
            val requestedPage = chapters.currChapter.requestedPage.coerceAtLeast(0)
            val page = pages.getOrNull(requestedPage) ?: pages.lastOrNull() ?: return
            moveToPage(page)
            pager.isVisible = true
        } else if (splitScrollHost != null && currentPage == null) {
            chapters.currChapter.pages?.let { pages ->
                (pages.getOrNull(chapters.currChapter.requestedPage.coerceAtLeast(0)) ?: pages.lastOrNull())
                    ?.let(::moveToPage)
            }
        }

        // Toolbar navigation may request page zero before the chapter update reaches this
        // adapter, or while a swipe is still settling. Resolve that request only after the
        // new source sequence and its presentation have both been installed.
        val pendingPageCandidate = pendingChapterPageSelection
        val pendingPage = pendingPageCandidate?.takeIf { page ->
            page.chapter === chapters.currChapter && adapter.items.any { it === page }
        }
        if (pendingPageCandidate != null && pendingPage == null) pendingChapterPageSelection = null
        if (pendingPage != null) {
            pendingChapterPageSelection = null
            moveToPage(pendingPage)
            if (splitScrollHost == null) pager.isVisible = true
        }

        // Select a preprocessed split page only after the new pager/column projection exists.
        // This preserves the adapter's historical landing-page behavior in every presentation.
        insertPageToSelect?.let(::moveToPage)
    }

    /**
     * Tells this viewer to move to the given [page].
     */
    override fun moveToPage(page: ReaderPage) {
        val sourceIndex = adapter.items.indexOfFirst { it === page }
        if (sourceIndex < 0 && page.chapter === activity.viewModel.state.value.currentChapter) {
            // The chapter state can update before its StateFlow collector refreshes this adapter.
            // Retain the exact requested page so toolbar navigation cannot race that refresh.
            pendingChapterPageSelection = page
            return
        }
        if (sourceIndex >= 0 && splitScrollHost != null) {
            if (splitScrollController != null) {
                splitScrollController?.moveToSourceIndex(sourceIndex)
            } else {
                pendingSourceSelectionIndex = sourceIndex
            }
            return
        }
        val position = if (sourceIndex >= 0) adapter.displayIndexForSource(sourceIndex) else -1
        if (position != -1) {
            val currentPosition = pager.currentItem
            pendingSourceSelectionIndex = sourceIndex
            pager.setCurrentItem(position, true)
            // Manually call onPageChange since ViewPager listener is not triggered in this case.
            if (currentPosition == position) {
                onPageChange(position)
            }
        } else {
            logcat { "Page $page not found in adapter" }
        }
    }

    /**
     * Moves to the next page.
     */
    open fun moveToNext() {
        moveRight()
    }

    /**
     * Moves to the previous page.
     */
    open fun moveToPrevious() {
        moveLeft()
    }

    /**
     * For tap-based pan navigation, use the page actually under the tap. This matters
     * when a Spread item contains two independent page holders.
     */
    private fun moveRightAt(rawX: Float, rawY: Float) {
        val holder = root.findPageHolderAt(rawX, rawY)
            ?: (currentPage as? ReaderPage)?.let(::getPageHolder)
        if (config.navigateToPan && holder?.canPanRight() == true) {
            holder.panRight()
        } else {
            moveRight()
        }
    }

    private fun moveLeftAt(rawX: Float, rawY: Float) {
        val holder = root.findPageHolderAt(rawX, rawY)
            ?: (currentPage as? ReaderPage)?.let(::getPageHolder)
        if (config.navigateToPan && holder?.canPanLeft() == true) {
            holder.panLeft()
        } else {
            moveLeft()
        }
    }

    private fun android.view.ViewGroup.findPageHolderAt(rawX: Float, rawY: Float): PagerPageHolder? {
        for (child in children) {
            val location = IntArray(2)
            child.getLocationOnScreen(location)
            val x = rawX - location[0]
            val y = rawY - location[1]
            if (x < 0 || y < 0 || x >= child.width || y >= child.height) continue
            if (child is PagerPageHolder) return child
            if (child is android.view.ViewGroup) {
                child.findPageHolderAt(rawX, rawY)?.let { return it }
            }
        }
        return null
    }

    /**
     * Moves to the page at the right.
     */
    protected open fun moveRight() {
        if (splitScrollController != null) {
            moveSplitScrollSource(1)
            return
        }
        if (pager.currentItem != adapter.count - 1) {
            val holder = (currentPage as? ReaderPage)?.let(::getPageHolder)
            if (holder != null && config.navigateToPan && holder.canPanRight()) {
                holder.panRight()
            } else {
                pager.setCurrentItem(pager.currentItem + 1, config.usePageTransitions)
            }
        }
    }

    /**
     * Moves to the page at the left.
     */
    protected open fun moveLeft() {
        if (splitScrollController != null) {
            moveSplitScrollSource(-1)
            return
        }
        if (pager.currentItem != 0) {
            val holder = (currentPage as? ReaderPage)?.let(::getPageHolder)
            if (holder != null && config.navigateToPan && holder.canPanLeft()) {
                holder.panLeft()
            } else {
                pager.setCurrentItem(pager.currentItem - 1, config.usePageTransitions)
            }
        }
    }

    /**
     * Moves to the page at the top (or previous).
     */
    protected open fun moveUp() {
        moveToPrevious()
    }

    /**
     * Moves to the page at the bottom (or next).
     */
    protected open fun moveDown() {
        moveToNext()
    }

    /**
     * Resets the adapter in order to recreate all the views. Used when a image configuration is
     * changed.
     */
    private fun refreshAdapter() {
        val currentPage = this.currentPage
        adapter.refresh()
        if (splitScrollController != null) {
            rebuildSplitScrollPresentation()
            return
        }
        pager.adapter = adapter
        if (currentPage is ReaderPage) {
            moveToPage(currentPage)
        } else {
            pager.setCurrentItem(pager.currentItem.coerceIn(0, (adapter.count - 1).coerceAtLeast(0)), false)
        }
    }

    /** Build the independent columns from the pager adapter's exact effective source order. */
    private fun installSplitScrollPresentation(preferredSourceIndex: Int? = null) {
        if (adapter.items.isEmpty() || splitScrollHost != null) return
        val selectedIndex = preferredSourceIndex ?: currentPage?.let { selected ->
            adapter.items.indexOfFirst { it === selected }
        }?.takeIf { it >= 0 } ?: pager.currentItem.coerceIn(0, adapter.items.lastIndex.coerceAtLeast(0))

        // Detaching ViewPager destroys its instantiated holders before the column adapters
        // create their own holders, preventing two active loaders for the same ReaderPage.
        activeSpreadProjection = null
        adapter.clearSpreadProjection()
        pager.adapter = null

        val splitWidthPreference = readerPreferences.dualPageSplitLeftWidth()
        val host = PagerSplitScrollHostView(activity).apply {
            setLeftWidthPercent(splitWidthPreference.get())
            onLeftWidthChanged = { splitWidthPreference.set(it) }
        }
        host.onTap = { event -> handleTap(event, host) }
        host.onLongTap = { recycler, event ->
            if (activity.viewModel.state.value.menuVisible || config.longTapEnabled) {
                val child = recycler.findChildViewUnder(event.x, event.y)
                val position = child?.let(recycler::getChildAdapterPosition) ?: RecyclerView.NO_POSITION
                val column = if (recycler === host.leftRecycler) {
                    PagerSplitScrollPlan.Column.LEFT
                } else {
                    PagerSplitScrollPlan.Column.RIGHT
                }
                val page = splitScrollController?.pageAt(column, position)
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
        splitScrollHost = host
        root.removeView(pager)
        root.addView(host, FrameLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        rebuildSplitScrollPresentation(selectedIndex)
    }

    /** Recreate the column projection; PagerViewerAdapter.items remains authoritative. */
    private fun rebuildSplitScrollPresentation(preferredSourceIndex: Int? = null) {
        val host = splitScrollHost ?: return
        val selectedIndex = preferredSourceIndex
            ?: pendingSourceSelectionIndex?.takeIf { it in adapter.items.indices }
            ?: currentPage?.let { selected -> adapter.items.indexOfFirst { it === selected } }?.takeIf { it >= 0 }
        val viewportSnapshot = splitScrollController?.captureViewportSnapshot()
            ?: pendingSplitScrollViewportState?.let { state ->
                PagerSplitScrollSegmentController.ViewportSnapshot(
                    left = state.left?.let {
                        PagerSplitScrollSegmentController.ViewportAnchor(it.page, it.topOffsetPx)
                    },
                    right = state.right?.let {
                        PagerSplitScrollSegmentController.ViewportAnchor(it.page, it.topOffsetPx)
                    },
                )
            }
        splitScrollController?.dispose()
        splitScrollController = null
        activeBoundaryHolder?.dispose()
        activeBoundaryHolder = null
        host.hideBoundary()

        val plan = PagerSplitScrollPlan.create(
            source = adapter.items.toList(),
            isBoundary = { it is ChapterTransition },
            firstColumn = if (this is R2LPagerViewer) {
                PagerSplitScrollPlan.Column.RIGHT
            } else {
                PagerSplitScrollPlan.Column.LEFT
            },
        )
        if (!plan.matchesSource(adapter.items)) return
        splitScrollController = PagerSplitScrollSegmentController(
            viewer = this,
            host = host,
            plan = plan,
            onSelection = ::onSourceIndexSelected,
            onBoundaryReady = { placement ->
                val transition = placement?.item as? ChapterTransition
                if (transition != null) {
                    activeBoundaryHolder?.dispose()
                    val holder = PagerTransitionHolder(activity.createReaderThemeContext(), this, transition)
                    activeBoundaryHolder = holder
                    host.showBoundary(holder) {
                        if (transition is ChapterTransition.Next && transition.to == null) {
                            // The terminal transition has no following segment. Keep its
                            // view alive and return to the reader menu instead of advancing
                            // into the deliberately empty trailing segment.
                            activity.showMenu()
                        } else {
                            activeBoundaryHolder?.dispose()
                            activeBoundaryHolder = null
                            splitScrollController?.advancePastBoundary()
                        }
                    }
                }
            },
            deferInitialViewportChecks = viewportSnapshot != null,
            initialSelectionSourceIndex = selectedIndex,
        )
        pendingSourceSelectionIndex = null
        val restoredViewport = viewportSnapshot?.let {
            splitScrollController?.restoreViewportSnapshot(it, selectedIndex)
        } == true
        if (restoredViewport) {
            // bindSegment may select its first page; restore the real active page
            // without changing either column's independently restored scroll offset.
            selectedIndex?.let { splitScrollController?.selectSourceIndex(it) }
        } else {
            selectedIndex?.let { splitScrollController?.moveToSourceIndex(it) }
        }
        pendingSplitScrollViewportState = null
    }

    /** Restore the ordinary pager before changing to Spread or normal single-page mode. */
    private fun leaveSplitScrollPresentation() {
        val host = splitScrollHost ?: return
        splitScrollController?.dispose()
        splitScrollController = null
        activeBoundaryHolder?.dispose()
        activeBoundaryHolder = null
        host.clearAdapters()
        root.removeView(host)
        splitScrollHost = null
        pager.adapter = adapter
        root.addView(pager)
        val selectedIndex = currentPage?.let { selected ->
            adapter.items.indexOfFirst { it === selected }
        }?.takeIf { it >= 0 } ?: 0
        val displayIndex = adapter.displayIndexForSource(selectedIndex)
        if (displayIndex >= 0 && adapter.count > 0) {
            pager.setCurrentItem(displayIndex.coerceIn(0, adapter.count - 1), false)
        }
        pager.isVisible = adapter.count > 0
    }

    /** Move through the authoritative source sequence while preserving its reading direction. */
    private fun moveSplitScrollSource(delta: Int) {
        val controller = splitScrollController ?: return
        var index = currentPage?.let { selected -> adapter.items.indexOfFirst { it === selected } } ?: -1
        if (index < 0) index = 0
        val target = index + delta
        if (target in adapter.items.indices) controller.moveToSourceIndex(target)
    }

    /**
     * Called from the containing activity when a key [event] is received. It should return true
     * if the event was handled, false otherwise.
     */
    override fun handleKeyEvent(event: KeyEvent): Boolean {
        val isUp = event.action == KeyEvent.ACTION_UP
        val ctrlPressed = event.metaState.and(KeyEvent.META_CTRL_ON) > 0

        when (event.keyCode) {
            KeyEvent.KEYCODE_VOLUME_DOWN -> {
                if (!config.volumeKeysEnabled || activity.viewModel.state.value.menuVisible) {
                    return false
                } else if (isUp) {
                    if (!config.volumeKeysInverted) moveDown() else moveUp()
                }
            }
            KeyEvent.KEYCODE_VOLUME_UP -> {
                if (!config.volumeKeysEnabled || activity.viewModel.state.value.menuVisible) {
                    return false
                } else if (isUp) {
                    if (!config.volumeKeysInverted) moveUp() else moveDown()
                }
            }
            KeyEvent.KEYCODE_DPAD_RIGHT -> {
                if (isUp) {
                    if (ctrlPressed) moveToNext() else moveRight()
                }
            }
            KeyEvent.KEYCODE_DPAD_LEFT -> {
                if (isUp) {
                    if (ctrlPressed) moveToPrevious() else moveLeft()
                }
            }
            KeyEvent.KEYCODE_DPAD_DOWN -> if (isUp) moveDown()
            KeyEvent.KEYCODE_DPAD_UP -> if (isUp) moveUp()
            KeyEvent.KEYCODE_PAGE_DOWN -> if (isUp) moveDown()
            KeyEvent.KEYCODE_PAGE_UP -> if (isUp) moveUp()
            KeyEvent.KEYCODE_MENU -> if (isUp) activity.toggleMenu()
            else -> return false
        }
        return true
    }

    /**
     * Called from the containing activity when a generic motion [event] is received. It should
     * return true if the event was handled, false otherwise.
     */
    override fun handleGenericMotionEvent(event: MotionEvent): Boolean {
        if (event.source and InputDevice.SOURCE_CLASS_POINTER != 0) {
            when (event.action) {
                MotionEvent.ACTION_SCROLL -> {
                    if (event.getAxisValue(MotionEvent.AXIS_VSCROLL) < 0.0f) {
                        moveDown()
                    } else {
                        moveUp()
                    }
                    return true
                }
            }
        }
        return false
    }

    fun onPageSplit(currentPage: ReaderPage, newPage: InsertPage) {
        activity.runOnUiThread {
            // Need to insert on UI thread else images will go blank
            activeSpreadProjection = null
            adapter.onPageSplit(currentPage, newPage)
            if (splitScrollHost != null) {
                rebuildSplitScrollPresentation()
            } else {
                rebuildSpreadProjection()
            }
        }
    }

    private fun cleanupPageSplit() {
        activeSpreadProjection = null
        adapter.cleanupPageSplit()
        if (splitScrollHost != null) {
            rebuildSplitScrollPresentation()
        } else {
            rebuildSpreadProjection()
        }
    }
}

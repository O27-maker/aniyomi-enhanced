package eu.kanade.tachiyomi.ui.reader.viewer.webtoon

import android.view.View
import android.view.ViewGroup
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.LinearLayout
import androidx.recyclerview.widget.RecyclerView
import eu.kanade.tachiyomi.ui.reader.model.ChapterTransition
import eu.kanade.tachiyomi.ui.reader.model.ReaderPage
import java.util.IdentityHashMap
import kotlin.math.roundToInt

/**
 * RecyclerView projection adapter for continuous-reader Spread.
 *
 * The original WebtoonAdapter remains authoritative. Page holders are cached by
 * ReaderPage identity during regrouping so decoded images, zoom, pan, gestures,
 * and in-flight page state survive orientation-driven projection refreshes.
 */
/** Check membership by object identity, matching the Spread holder cache semantics. */
internal fun containsSpreadSourceIdentity(items: List<Any>, target: Any): Boolean =
    items.any { it === target }

internal class WebtoonSpreadAdapter(
    private val viewer: WebtoonViewer,
    private val sourceItems: () -> List<Any>,
    private val plan: () -> WebtoonSpreadPlan<Any>,
) : RecyclerView.Adapter<WebtoonSpreadAdapter.RowHolder>() {

    private val pageHolderCache = IdentityHashMap<ReaderPage, WebtoonPageHolder>()
    private var preservingHoldersForProjectionRefresh = false

    internal class RowHolder(
        val container: LinearLayout,
        private val adapter: WebtoonSpreadAdapter,
    ) : RecyclerView.ViewHolder(container) {
        private var transitionHolder: WebtoonTransitionHolder? = null
        private val boundPages = mutableListOf<ReaderPage>()
        private var boundSourceItems: List<Any> = emptyList()

        fun bind(unit: WebtoonSpreadPlan.Unit<Any>) {
            if (!adapter.isPreservingHolders()) releaseCachedPages()
            clearRow()
            boundSourceItems = unit.sourceIndices.mapNotNull { adapter.sourceItems().getOrNull(it) }
            // Column margins are assigned by physical left/right position. Keep the
            // row itself LTR even in RTL locales; page order is handled explicitly below.
            container.layoutDirection = View.LAYOUT_DIRECTION_LTR
            container.orientation = LinearLayout.HORIZONTAL
            when (unit) {
                is WebtoonSpreadPlan.Unit.Single -> addPage(unit.item as ReaderPage, paired = false)
                is WebtoonSpreadPlan.Unit.Pending -> {
                    // Match Mangayomi's stable spread row: both pages are real, visible
                    // children from the first bind. Each holder shows its own loading state
                    // while decoding, so the reader never flashes from one page to two.
                    val ordered = if (adapter.viewer.config.dualPageInvert) {
                        listOf(unit.partner, unit.item)
                    } else {
                        listOf(unit.item, unit.partner)
                    }
                    ordered.forEachIndexed { index, page ->
                        // Keep both provisional cells hidden behind their own loading
                        // indicators until both images are decoded and the pair is final.
                        if (index == 1) addSpreadGutter()
                        addPage(page as ReaderPage, paired = true, pending = true, leftColumn = index == 0)
                    }
                }
                is WebtoonSpreadPlan.Unit.Pair -> {
                    val ordered = if (adapter.viewer.config.dualPageInvert) {
                        listOf(unit.second, unit.first)
                    } else {
                        listOf(unit.first, unit.second)
                    }
                    ordered.forEachIndexed { index, page ->
                        if (index == 1) addSpreadGutter()
                        addPage(page as ReaderPage, paired = true, leftColumn = index == 0)
                    }
                }
                is WebtoonSpreadPlan.Unit.Stack -> {
                    // A wide page makes this reserved source pair a vertical row. Keeping
                    // both pages inside the same adapter item prevents downstream row
                    // indices from shifting while the reader is moving through the chapter.
                    container.orientation = LinearLayout.VERTICAL
                    addPage(unit.first as ReaderPage, paired = false)
                    addPage(unit.second as ReaderPage, paired = false)
                }
                is WebtoonSpreadPlan.Unit.Boundary -> {
                    container.orientation = LinearLayout.VERTICAL
                    val transition = LinearLayout(container.context)
                    transition.layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT)
                    val holder = WebtoonTransitionHolder(transition, adapter.viewer)
                    holder.bind(unit.item as ChapterTransition)
                    transitionHolder = holder
                    container.addView(transition)
                }
            }
        }

        /** Match the pager reader's subtle 1dp reader-background seam. */
        private fun addSpreadGutter() {
            val width = container.resources.displayMetrics.density.roundToInt().coerceAtLeast(1)
            container.addView(
                View(container.context),
                LinearLayout.LayoutParams(width, MATCH_PARENT),
            )
        }

        private fun addPage(
            page: ReaderPage,
            paired: Boolean,
            pending: Boolean = false,
            leftColumn: Boolean = false,
        ) {
            val holder = adapter.obtainPageHolder(page, paired, leftColumn)
            boundPages += page
            holder.setSpreadPending(pending)
            (holder.itemView.parent as? ViewGroup)?.removeView(holder.itemView)
            holder.itemView.visibility = android.view.View.VISIBLE
            holder.itemView.layoutParams = LinearLayout.LayoutParams(
                if (paired) 0 else MATCH_PARENT,
                holder.spreadLayoutHeight,
                if (paired) 1f else 0f,
            )
            // Reapply column margins after assigning LinearLayout.LayoutParams; otherwise
            // the holder's earlier parent-specific margins are overwritten here.
            holder.setSpreadColumn(paired, leftColumn)
            container.addView(holder.itemView)
        }

        private fun clearRow() {
            transitionHolder?.recycle()
            transitionHolder = null
            container.removeAllViews()
            boundPages.clear()
            boundSourceItems = emptyList()
        }

        fun matchesCurrentSourceRow(displayIndex: Int): Boolean =
            adapter.sourceRowMatches(displayIndex, boundSourceItems)

        fun releaseCachedPages() {
            boundPages.forEach(adapter::releasePageHolder)
            boundPages.clear()
        }

        fun recycleChildren() = clearRow()
    }

    private fun obtainPageHolder(
        page: ReaderPage,
        paired: Boolean,
        leftColumn: Boolean = false,
    ): WebtoonPageHolder {
        val holder = pageHolderCache[page] ?: viewer.createSpreadPageHolder().also {
            pageHolderCache[page] = it
            it.bind(page)
        }
        holder.setSpreadColumn(paired, leftColumn)
        return holder
    }

    private fun releasePageHolder(page: ReaderPage) {
        pageHolderCache.remove(page)?.recycle()
    }

    /**
     * Reveal a provisional row only after both pages have decoded. This updates the
     * existing holders in place; notifying/rebinding the row here would restart image
     * loading and recreate the single-to-pair flash.
     */
    fun resolvePendingPair(first: ReaderPage, second: ReaderPage) {
        pageHolderCache[first]?.setSpreadPending(false)
        pageHolderCache[second]?.setSpreadPending(false)
    }

    /**
     * A Spread row has one vertical extent. Match both cells to the taller image so
     * the shorter column cannot expose a black band below its page.
     */
    fun synchronizePairHeight(page: ReaderPage) {
        val unit = plan().units.firstOrNull { candidate ->
            candidate.sourceIndices.any { index -> sourceItems().getOrNull(index) === page }
        } ?: return
        val pair = when (unit) {
            is WebtoonSpreadPlan.Unit.Pair -> unit.first to unit.second
            is WebtoonSpreadPlan.Unit.Pending -> unit.item as? ReaderPage to unit.partner as? ReaderPage
            else -> return
        }
        val first = pair.first ?: return
        val second = pair.second ?: return
        val firstHeight = pageHolderCache[first]?.spreadLayoutHeight ?: return
        val secondHeight = pageHolderCache[second]?.spreadLayoutHeight ?: return
        if (firstHeight <= 0 || secondHeight <= 0) return
        val rowHeight = maxOf(firstHeight, secondHeight)
        pageHolderCache[first]?.setSpreadRowHeight(rowHeight)
        pageHolderCache[second]?.setSpreadRowHeight(rowHeight)
    }

    fun isPreservingHolders(): Boolean = preservingHoldersForProjectionRefresh

    fun beginProjectionRefresh() {
        preservingHoldersForProjectionRefresh = true
    }

    fun endProjectionRefreshAndPrune() {
        preservingHoldersForProjectionRefresh = false
        val iterator = pageHolderCache.entries.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next()
            if (entry.value.itemView.parent == null) {
                entry.value.recycle()
                iterator.remove()
            }
        }
    }

    /** Release holders for pages that left the authoritative source sequence. */
    fun retainSourcePages(items: List<Any>) {
        val iterator = pageHolderCache.entries.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next()
            if (!containsSpreadSourceIdentity(items, entry.key)) {
                entry.value.recycle()
                iterator.remove()
            }
        }
    }

    fun clear() {
        pageHolderCache.values.forEach(WebtoonPageHolder::recycle)
        pageHolderCache.clear()
    }

    override fun getItemCount(): Int = plan().units.size

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RowHolder {
        val row = LinearLayout(parent.context).apply {
            layoutParams = ViewGroup.LayoutParams(MATCH_PARENT, WRAP_CONTENT)
            layoutDirection = View.LAYOUT_DIRECTION_LTR
            orientation = LinearLayout.HORIZONTAL
        }
        return RowHolder(row, this)
    }

    override fun onBindViewHolder(holder: RowHolder, position: Int) {
        holder.bind(plan().units[position])
    }

    override fun onViewRecycled(holder: RowHolder) {
        if (!preservingHoldersForProjectionRefresh) holder.releaseCachedPages()
        holder.recycleChildren()
    }

    fun sourceIndexAt(displayIndex: Int): Int? =
        plan().units.getOrNull(displayIndex)?.sourceIndices?.firstOrNull()

    /** Resolve the visible half of a spread row, respecting the configured page inversion. */
    fun sourceIndexAtHorizontalPosition(displayIndex: Int, secondHalf: Boolean): Int? =
        plan().sourceIndexAtHorizontalPosition(displayIndex, secondHalf, viewer.config.dualPageInvert)

    /** Last source page in a visible row, used for continuous reading progress. */
    fun lastSourceIndexAt(displayIndex: Int): Int? =
        plan().units.getOrNull(displayIndex)?.sourceIndices?.lastOrNull()

    fun displayIndexForSource(sourceIndex: Int): Int =
        plan().unitIndexForSourceIndex(sourceIndex)

    fun sourceItemAt(displayIndex: Int, preferredSourceIndex: Int? = null): Any? =
        plan().sourceItemAt(displayIndex, preferredSourceIndex)

    /**
     * A RecyclerView callback can arrive after its adapter positions have been invalidated.
     * Resolve the row only if the holder still represents the exact source identities now
     * assigned to that position; never reinterpret an old holder using a new row index.
     */
    private fun sourceRowMatches(displayIndex: Int, boundItems: List<Any>): Boolean {
        val currentUnit = plan().units.getOrNull(displayIndex) ?: return false
        val currentItems = currentUnit.sourceIndices.mapNotNull { sourceItems().getOrNull(it) }
        return boundItems.size == currentItems.size &&
            boundItems.indices.all { boundItems[it] === currentItems[it] }
    }

    fun sourceItemAtBoundRow(
        displayIndex: Int,
        holder: RowHolder,
        preferredSourceIndex: Int? = null,
    ): Any? {
        if (!holder.matchesCurrentSourceRow(displayIndex)) return null
        return plan().sourceItemAt(displayIndex, preferredSourceIndex)
    }

    fun sourceSnapshotMatches(): Boolean = plan().matchesSource(sourceItems())
}

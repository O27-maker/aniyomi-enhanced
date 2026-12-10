package eu.kanade.tachiyomi.ui.reader.viewer.webtoon

import android.view.ViewGroup
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.LinearLayout
import androidx.recyclerview.widget.RecyclerView
import eu.kanade.tachiyomi.ui.reader.model.ChapterTransition
import eu.kanade.tachiyomi.ui.reader.model.ReaderPage
import java.util.IdentityHashMap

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

        fun bind(unit: WebtoonSpreadPlan.Unit<Any>) {
            if (!adapter.isPreservingHolders()) releaseCachedPages()
            clearRow()
            container.orientation = LinearLayout.HORIZONTAL
            when (unit) {
                is WebtoonSpreadPlan.Unit.Single -> addPage(unit.item as ReaderPage, paired = false)
                is WebtoonSpreadPlan.Unit.Pending -> {
                    // Reserve the final two-column geometry while intrinsic dimensions load.
                    // A full-width pending row would visibly jump when it becomes a Pair.
                    addPage(unit.item as ReaderPage, paired = true, pending = true, leftColumn = true)
                    addProbePage(unit.partner as ReaderPage)
                }
                is WebtoonSpreadPlan.Unit.Pair -> {
                    val ordered = if (adapter.viewer.config.dualPageInvert) {
                        listOf(unit.second, unit.first)
                    } else {
                        listOf(unit.first, unit.second)
                    }
                    ordered.forEachIndexed { index, page ->
                        addPage(page as ReaderPage, paired = true, leftColumn = index == 0)
                    }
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

        /** Load a pending partner's intrinsic dimensions without showing a premature row. */
        private fun addProbePage(page: ReaderPage) {
            val holder = adapter.obtainPageHolder(page, paired = true, leftColumn = false)
            boundPages += page
            holder.setSpreadPending(false)
            (holder.itemView.parent as? ViewGroup)?.removeView(holder.itemView)
            // INVISIBLE preserves the partner's half-column slot during classification.
            // GONE collapses it and makes the pending row look like a single full-width page.
            holder.itemView.visibility = android.view.View.INVISIBLE
            holder.itemView.layoutParams = LinearLayout.LayoutParams(
                0,
                holder.spreadLayoutHeight,
                1f,
            )
            holder.setSpreadColumn(paired = true, isLeftColumn = false)
            container.addView(holder.itemView)
        }

        /**
         * Turn an already-loaded provisional row into a real spread without asking
         * RecyclerView to rebuild the row. Both images are decoded before either is
         * made visible, so the reader never presents one half as a temporary page.
         */
        fun resolvePendingPair(unit: WebtoonSpreadPlan.Unit.Pair<Any>) {
            val ordered = if (adapter.viewer.config.dualPageInvert) {
                listOf(unit.second, unit.first)
            } else {
                listOf(unit.first, unit.second)
            }
            container.removeAllViews()
            boundPages.clear()
            ordered.forEachIndexed { index, item ->
                val page = item as ReaderPage
                val pageHolder = adapter.obtainPageHolder(page, paired = true, leftColumn = index == 0)
                boundPages += page
                pageHolder.setSpreadPending(false)
                pageHolder.itemView.visibility = android.view.View.VISIBLE
                pageHolder.itemView.layoutParams = LinearLayout.LayoutParams(
                    0,
                    pageHolder.spreadLayoutHeight,
                    1f,
                )
                pageHolder.setSpreadColumn(paired = true, isLeftColumn = index == 0)
                container.addView(pageHolder.itemView)
            }
        }

        private fun clearRow() {
            transitionHolder?.recycle()
            transitionHolder = null
            container.removeAllViews()
            boundPages.clear()
        }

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

    fun sourceSnapshotMatches(): Boolean = plan().matchesSource(sourceItems())
}

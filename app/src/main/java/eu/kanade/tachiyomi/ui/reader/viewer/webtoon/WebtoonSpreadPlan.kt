package eu.kanade.tachiyomi.ui.reader.viewer.webtoon

import android.os.SystemClock
import android.util.Log

/**
 * Source-preserving Spread projection for continuous readers.
 *
 * The plan groups only adjacent eligible portrait pages and never pairs across a
 * chapter transition or special/ineligible page. It does not own or reorder the
 * authoritative WebtoonAdapter.items sequence.
 */
internal data class WebtoonSpreadPlan<T>(
    val units: List<Unit<T>>,
    val sourceSize: Int,
) {
    internal sealed interface Unit<out T> {
        val sourceIndices: List<Int>

        data class Single<T>(
            val sourceIndex: Int,
            val item: T,
        ) : Unit<T> {
            override val sourceIndices: List<Int> = listOf(sourceIndex)
        }

        data class Pair<T>(
            val firstSourceIndex: Int,
            val first: T,
            val secondSourceIndex: Int,
            val second: T,
        ) : Unit<T> {
            override val sourceIndices: List<Int> = listOf(firstSourceIndex, secondSourceIndex)
        }

        data class Pending<T>(
            val sourceIndex: Int,
            val item: T,
            val partnerSourceIndex: Int,
            val partner: T,
        ) : Unit<T> {
            override val sourceIndices: List<Int> = listOf(sourceIndex, partnerSourceIndex)
        }

        /** A fixed two-page source row rendered vertically when either page is wide. */
        data class Stack<T>(
            val firstSourceIndex: Int,
            val first: T,
            val secondSourceIndex: Int,
            val second: T,
        ) : Unit<T> {
            override val sourceIndices: List<Int> = listOf(firstSourceIndex, secondSourceIndex)
        }

        data class Boundary<T>(
            val sourceIndex: Int,
            val item: T,
        ) : Unit<T> {
            override val sourceIndices: List<Int> = listOf(sourceIndex)
        }
    }

    fun unitIndexForSourceIndex(sourceIndex: Int): Int =
        units.indexOfFirst { sourceIndex in it.sourceIndices }

    /** Resolve the page under a horizontal touch within a displayed spread row. */
    fun sourceIndexAtHorizontalPosition(unitIndex: Int, secondHalf: Boolean, invert: Boolean = false): Int? {
        val unit = units.getOrNull(unitIndex) ?: return null
        val sourceSecondHalf = if (invert) !secondHalf else secondHalf
        return when (unit) {
            is Unit.Single -> unit.sourceIndex
            is Unit.Pending -> if (sourceSecondHalf) unit.partnerSourceIndex else unit.sourceIndex
            is Unit.Stack -> if (sourceSecondHalf) unit.secondSourceIndex else unit.firstSourceIndex
            is Unit.Boundary -> unit.sourceIndex
            is Unit.Pair -> if (sourceSecondHalf) unit.secondSourceIndex else unit.firstSourceIndex
        }
    }

    fun sourceItemAt(unitIndex: Int, preferredSourceIndex: Int? = null): T? {
        val unit = units.getOrNull(unitIndex) ?: return null
        return when (unit) {
            is Unit.Single -> unit.item
            is Unit.Pending -> if (preferredSourceIndex == unit.partnerSourceIndex) unit.partner else unit.item
            is Unit.Pair -> when (preferredSourceIndex) {
                unit.secondSourceIndex -> unit.second
                else -> unit.first
            }
            is Unit.Stack -> when (preferredSourceIndex) {
                unit.secondSourceIndex -> unit.second
                else -> unit.first
            }
            is Unit.Boundary -> unit.item
        }
    }

    /** Validate exact item identity and complete, ordered source coverage. */
    fun matchesSource(items: List<T>): Boolean {
        if (items.size != sourceSize || units.isEmpty() != items.isEmpty()) return false
        var nextIndex = 0
        for (unit in units) {
            when (unit) {
                is Unit.Single -> {
                    if (unit.sourceIndex != nextIndex || items.getOrNull(nextIndex) !== unit.item) return false
                    nextIndex++
                }
                is Unit.Pending -> {
                    if (unit.sourceIndex != nextIndex || unit.partnerSourceIndex != nextIndex + 1) return false
                    if (
                        items.getOrNull(nextIndex) !== unit.item ||
                        items.getOrNull(nextIndex + 1) !== unit.partner
                    ) {
                        return false
                    }
                    nextIndex += 2
                }
                is Unit.Pair, is Unit.Stack -> {
                    val firstIndex = unit.sourceIndices[0]
                    val secondIndex = unit.sourceIndices[1]
                    val firstItem: T
                    val secondItem: T
                    when (unit) {
                        is Unit.Pair -> {
                            firstItem = unit.first
                            secondItem = unit.second
                        }
                        is Unit.Stack -> {
                            firstItem = unit.first
                            secondItem = unit.second
                        }
                        else -> error("Unreachable spread unit")
                    }
                    if (firstIndex != nextIndex || secondIndex != nextIndex + 1) return false
                    if (
                        items.getOrNull(nextIndex) !== firstItem ||
                        items.getOrNull(nextIndex + 1) !== secondItem
                    ) {
                        return false
                    }
                    nextIndex += 2
                }
                is Unit.Boundary -> {
                    if (unit.sourceIndex != nextIndex || items.getOrNull(nextIndex) !== unit.item) return false
                    nextIndex++
                }
            }
        }
        return nextIndex == items.size
    }

    companion object {
        fun <T> create(
            items: List<T>,
            isBoundary: (T) -> Boolean,
            isPortrait: (T) -> Boolean?,
            canPair: (T) -> Boolean = { true },
            canPairWithNext: (T, T) -> Boolean = { _, _ -> true },
            firstPageSingle: Boolean = false,
            firstPageIndex: Int = 0,
        ): WebtoonSpreadPlan<T> {
            val units = mutableListOf<Unit<T>>()
            var index = 0
            while (index < items.size) {
                val item = items[index]
                if (isBoundary(item)) {
                    units += Unit.Boundary(index, item)
                    index++
                    continue
                }
                if (firstPageSingle && index == firstPageIndex) {
                    units += Unit.Single(index, item)
                    index++
                    continue
                }
                val next = items.getOrNull(index + 1)
                val adjacentCanPair = next != null &&
                    !isBoundary(next) &&
                    canPair(item) &&
                    canPair(next) &&
                    canPairWithNext(item, next)
                val currentOrientation = if (canPair(item)) isPortrait(item) else false
                val nextOrientation = if (adjacentCanPair) isPortrait(next!!) else false
                if (currentOrientation == true && nextOrientation == true) {
                    units += Unit.Pair(index, item, index + 1, next!!)
                    index += 2
                } else if (
                    adjacentCanPair &&
                    currentOrientation != false &&
                    nextOrientation != false &&
                    (currentOrientation == null || nextOrientation == null)
                ) {
                    // Reserve this source pair as one row while dimensions are unknown.
                    units += Unit.Pending(index, item, index + 1, next!!)
                    index += 2
                } else if (adjacentCanPair && (currentOrientation == false || nextOrientation == false)) {
                    // Keep row indices stable after a wide page is identified. Reflow the
                    // same two source pages vertically instead of splitting the pair and
                    // shifting every later RecyclerView position.
                    units += Unit.Stack(index, item, index + 1, next!!)
                    index += 2
                } else {
                    units += Unit.Single(index, item)
                    index++
                }
            }
            return WebtoonSpreadPlan(units, items.size)
        }
    }
}

/** Stable chapter identity; chapter URLs are scoped to their manga. */
internal data class WebtoonSpreadChapterIdentity(
    val mangaId: String,
    val chapterUrl: String,
)

/** Stable identity for a page, independent of ReaderPage instances and adapter positions. */
internal data class WebtoonSpreadPageIdentity(
    val chapter: WebtoonSpreadChapterIdentity,
    val pageIndex: Int,
)

/** Rejects stale viewport selections that move opposite to an active continuous scroll. */
internal object WebtoonSpreadScrollGuard {
    /** Chapter boundary rows must agree with the active gesture direction. */
    fun shouldAcceptTransition(scrollDirection: Int, isForwardTransition: Boolean): Boolean =
        scrollDirection == 0 || (scrollDirection > 0) == isForwardTransition

    fun shouldAcceptSelection(
        currentSourceIndex: Int,
        candidateSourceIndex: Int,
        scrollDirection: Int,
        currentIdentity: WebtoonSpreadPageIdentity?,
        candidateIdentity: WebtoonSpreadPageIdentity?,
        candidateIsActiveChapter: Boolean,
    ): Boolean {
        if (scrollDirection == 0) return true

        if (
            currentIdentity != null &&
            candidateIdentity != null &&
            currentIdentity.chapter == candidateIdentity.chapter
        ) {
            return if (scrollDirection > 0) {
                candidateIdentity.pageIndex >= currentIdentity.pageIndex
            } else {
                candidateIdentity.pageIndex <= currentIdentity.pageIndex
            }
        }

        if (currentSourceIndex >= 0) {
            return if (scrollDirection > 0) {
                candidateSourceIndex >= currentSourceIndex
            } else {
                candidateSourceIndex <= currentSourceIndex
            }
        }

        // If the old chapter is no longer represented in the adapter, only a page
        // belonging to the now-active chapter may establish a new chapter watermark.
        // Unknown pages from any other chapter are stale and must not erase direction.
        return candidateIsActiveChapter
    }
}


/** Temporary structured tracing for diagnosing continuous Spread navigation regressions. */
internal object WebtoonSpreadTrace {
    private const val TAG = "AniyomiSpreadTrace"

    fun log(event: String, details: String) {
        Log.d(TAG, "t=${SystemClock.elapsedRealtime()} event=$event $details")
    }
}

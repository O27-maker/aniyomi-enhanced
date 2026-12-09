package eu.kanade.tachiyomi.ui.reader.viewer.pager

/**
 * Builds display units from an already assembled adapter sequence without mutating
 * that sequence. Boundary items (chapter transitions, inserted pages, or other
 * special adapter entries) remain single units and prevent pairing across them.
 *
 * The caller supplies eligibility and boundary policy so this mapping stays
 * independent of reader item types and rendering lifecycle.
 */
internal object SpreadAdapterItemMapper {

    internal sealed interface Unit<out T> {
        data class Single<T>(val item: T, val adapterIndex: Int) : Unit<T>
        data class Pair<T>(
            val first: T,
            val firstAdapterIndex: Int,
            val second: T,
            val secondAdapterIndex: Int,
        ) : Unit<T>
    }

    /** Match a rebuilt display unit by source-item identity, not temporary unit identity. */
    fun sameSourceIdentity(first: Unit<*>, second: Unit<*>): Boolean = when (first) {
        is Unit.Single -> {
            val other = second as? Unit.Single<*>
            other != null && first.adapterIndex == other.adapterIndex && first.item === other.item
        }
        is Unit.Pair -> {
            val other = second as? Unit.Pair<*>
            other != null &&
                first.firstAdapterIndex == other.firstAdapterIndex &&
                first.secondAdapterIndex == other.secondAdapterIndex &&
                first.first === other.first &&
                first.second === other.second
        }
    }

    fun <T> map(
        items: List<T>,
        isBoundary: (T) -> Boolean = { false },
        canPair: (T) -> Boolean = { true },
        canPairTogether: (T, T) -> Boolean = { _, _ -> true },
        firstPageSingle: Boolean = false,
        firstPageIndex: Int? = null,
    ): List<Unit<T>> {
        val result = mutableListOf<Unit<T>>()
        var index = 0
        val coverIndex = if (firstPageSingle) firstPageIndex ?: 0 else -1
        while (index < items.size) {
            if (index == coverIndex) {
                result += Unit.Single(items[index], index)
                index++
                continue
            }
            val current = items[index]
            if (isBoundary(current) || !canPair(current)) {
                result += Unit.Single(current, index)
                index++
                continue
            }

            val nextIndex = index + 1
            val next = items.getOrNull(nextIndex)
            if (next != null && !isBoundary(next) && canPair(next) && canPairTogether(current, next)) {
                result += Unit.Pair(current, index, next, nextIndex)
                index += 2
            } else {
                result += Unit.Single(current, index)
                index++
            }
        }
        return result
    }
}

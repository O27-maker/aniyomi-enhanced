package eu.kanade.tachiyomi.ui.reader.viewer.webtoon

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WebtoonSpreadPlanTest {

    @Test
    fun `pairs adjacent portrait pages and preserves source indices`() {
        val items = listOf("a", "b", "c", "d")
        val plan = WebtoonSpreadPlan.create(
            items = items,
            isBoundary = { false },
            isPortrait = { true },
        )

        assertEquals(listOf(listOf(0, 1), listOf(2, 3)), plan.units.map { it.sourceIndices })
        assertTrue(plan.matchesSource(items))
        assertEquals("b", plan.sourceItemAt(0, 1))
    }

    @Test
    fun `landscape pages stay single while uncertain portrait candidates wait`() {
        val items = listOf("portrait-a", "landscape", "portrait-b", "unknown", "portrait-c")
        val orientations = mapOf("landscape" to false, "unknown" to null)
        val plan = WebtoonSpreadPlan.create(
            items = items,
            isBoundary = { false },
            isPortrait = { orientations[it] ?: if (it == "unknown") null else true },
        )

        assertEquals(
            listOf(listOf(0), listOf(1), listOf(2, 3), listOf(4)),
            plan.units.map { it.sourceIndices },
        )
        assertTrue(plan.units[0] is WebtoonSpreadPlan.Unit.Single)
        assertTrue(plan.units[1] is WebtoonSpreadPlan.Unit.Single)
        assertTrue(plan.units[2] is WebtoonSpreadPlan.Unit.Pending)
    }

    @Test
    fun `chapter boundaries and ineligible pages prevent cross-pairing`() {
        val items = listOf("p0", "p1", "transition", "insert", "p2", "p3")
        val plan = WebtoonSpreadPlan.create(
            items = items,
            isBoundary = { it == "transition" },
            isPortrait = { true },
            canPair = { it != "insert" },
        )

        assertEquals(
            listOf(listOf(0, 1), listOf(2), listOf(3), listOf(4, 5)),
            plan.units.map { it.sourceIndices },
        )
        assertTrue(plan.units[2] is WebtoonSpreadPlan.Unit.Single)
        assertTrue(plan.matchesSource(items))
    }

    @Test
    fun `pages from different chapters never form a spread pair`() {
        val items = listOf("previous-last", "current-first", "current-second")
        val chapters = mapOf(
            "previous-last" to "previous",
            "current-first" to "current",
            "current-second" to "current",
        )
        val plan = WebtoonSpreadPlan.create(
            items = items,
            isBoundary = { false },
            isPortrait = { true },
            canPairWithNext = { first, second -> chapters[first] == chapters[second] },
        )

        assertEquals(
            listOf(listOf(0), listOf(1, 2)),
            plan.units.map { it.sourceIndices },
        )
        assertTrue(plan.matchesSource(items))
    }

    @Test
    fun `first page can remain alone without changing following pairs`() {
        val items = listOf("cover", "p1", "p2", "p3")
        val plan = WebtoonSpreadPlan.create(
            items = items,
            isBoundary = { false },
            isPortrait = { true },
            firstPageSingle = true,
        )

        assertEquals(listOf(listOf(0), listOf(1, 2), listOf(3)), plan.units.map { it.sourceIndices })
    }

    @Test
    fun `first page alone targets current chapter page after leading transition items`() {
        val items = listOf("previous-page", "transition", "cover", "p1", "p2")
        val plan = WebtoonSpreadPlan.create(
            items = items,
            isBoundary = { it == "transition" },
            isPortrait = { true },
            firstPageSingle = true,
            firstPageIndex = 2,
        )

        assertEquals(
            listOf(listOf(0), listOf(1), listOf(2), listOf(3, 4)),
            plan.units.map { it.sourceIndices },
        )
        assertTrue(plan.matchesSource(items))
    }

    @Test
    fun `horizontal touch resolves the corresponding page in a spread`() {
        val plan = WebtoonSpreadPlan.create(
            items = listOf("left", "right"),
            isBoundary = { false },
            isPortrait = { true },
        )

        assertEquals(0, plan.sourceIndexAtHorizontalPosition(0, secondHalf = false))
        assertEquals(1, plan.sourceIndexAtHorizontalPosition(0, secondHalf = true))
        assertEquals(1, plan.sourceIndexAtHorizontalPosition(0, secondHalf = false, invert = true))
        assertEquals(0, plan.sourceIndexAtHorizontalPosition(0, secondHalf = true, invert = true))
    }

    @Test
    fun `horizontal touch resolves single pages and boundaries to themselves`() {
        val plan = WebtoonSpreadPlan.create(
            items = listOf("single", "boundary", "left", "right"),
            isBoundary = { it == "boundary" },
            isPortrait = { true },
            canPair = { it != "single" && it != "boundary" },
        )

        assertEquals(0, plan.sourceIndexAtHorizontalPosition(0, secondHalf = true))
        assertEquals(1, plan.sourceIndexAtHorizontalPosition(1, secondHalf = true))
    }

    @Test
    fun `unknown current orientation keeps a possible pair pending`() {
        val items = listOf("unknown", "portrait")
        val plan = WebtoonSpreadPlan.create(
            items = items,
            isBoundary = { false },
            isPortrait = { if (it == "unknown") null else true },
        )

        val pending = plan.units.single() as WebtoonSpreadPlan.Unit.Pending
        assertEquals(0, pending.sourceIndex)
        assertEquals("unknown", pending.item)
        assertEquals(1, pending.partnerSourceIndex)
        assertEquals("portrait", pending.partner)
        assertEquals(listOf(0, 1), pending.sourceIndices)
        assertTrue(plan.matchesSource(items))
    }

    @Test
    fun `pending spread touch resolves both visible provisional columns`() {
        val plan = WebtoonSpreadPlan.create(
            items = listOf("first", "partner"),
            isBoundary = { false },
            isPortrait = { if (it == "partner") null else true },
        )

        assertEquals(0, plan.sourceIndexAtHorizontalPosition(0, secondHalf = false))
        assertEquals(1, plan.sourceIndexAtHorizontalPosition(0, secondHalf = true))
        assertEquals(1, plan.sourceIndexAtHorizontalPosition(0, secondHalf = false, invert = true))
        assertEquals(0, plan.sourceIndexAtHorizontalPosition(0, secondHalf = true, invert = true))
    }

    @Test
    fun `known portrait current page waits for unknown neighbour`() {
        val items = listOf("portrait", "unknown")
        val plan = WebtoonSpreadPlan.create(
            items = items,
            isBoundary = { false },
            isPortrait = { if (it == "unknown") null else true },
        )

        assertTrue(plan.units.single() is WebtoonSpreadPlan.Unit.Pending)
        assertEquals("unknown", plan.sourceItemAt(0, preferredSourceIndex = 1))
    }

    @Test
    fun `known landscape page does not wait for unknown neighbour`() {
        val items = listOf("landscape", "unknown")
        val plan = WebtoonSpreadPlan.create(
            items = items,
            isBoundary = { false },
            isPortrait = { if (it == "unknown") null else false },
        )

        assertTrue(plan.units.all { it is WebtoonSpreadPlan.Unit.Single })
        assertFalse(plan.units.first() is WebtoonSpreadPlan.Unit.Pending)
        assertEquals(listOf(listOf(0), listOf(1)), plan.units.map { it.sourceIndices })
    }

    @Test
    fun `source retention membership uses exact object identity`() {
        val original = String(charArrayOf('p', 'a', 'g', 'e'))
        val equalReplacement = String(charArrayOf('p', 'a', 'g', 'e'))

        assertEquals(original, equalReplacement)
        assertTrue(containsSpreadSourceIdentity(listOf(original), original))
        assertFalse(containsSpreadSourceIdentity(listOf(original), equalReplacement))
    }

    @Test
    fun `source validation rejects reordered or replaced entries`() {
        val original = listOf("one", "two")
        val plan = WebtoonSpreadPlan.create(original, { false }, { true })

        assertTrue(plan.matchesSource(original))
        assertFalse(plan.matchesSource(listOf("two", "one")))
        assertFalse(plan.matchesSource(listOf("one", "replacement")))
    }

    @Test
    fun `fast forward scroll rejects a page from the previous chapter`() {
        val current = WebtoonSpreadPageIdentity(WebtoonSpreadChapterIdentity("42", "chapter-b"), 0)
        val previous = WebtoonSpreadPageIdentity(WebtoonSpreadChapterIdentity("42", "chapter-a"), 18)

        assertFalse(
            WebtoonSpreadScrollGuard.shouldAcceptSelection(
                currentSourceIndex = -1,
                candidateSourceIndex = 0,
                scrollDirection = 1,
                currentIdentity = current,
                candidateIdentity = previous,
                candidateIsActiveChapter = false,
            ),
        )
    }

    @Test
    fun `fast backward scroll rejects a page from the next chapter`() {
        val current = WebtoonSpreadPageIdentity(WebtoonSpreadChapterIdentity("42", "chapter-b"), 18)
        val next = WebtoonSpreadPageIdentity(WebtoonSpreadChapterIdentity("42", "chapter-c"), 0)

        assertFalse(
            WebtoonSpreadScrollGuard.shouldAcceptSelection(
                currentSourceIndex = -1,
                candidateSourceIndex = 0,
                scrollDirection = -1,
                currentIdentity = current,
                candidateIdentity = next,
                candidateIsActiveChapter = false,
            ),
        )
    }

    @Test
    fun `chapter reload accepts the correct page when ReaderPage identity changes`() {
        val chapter = WebtoonSpreadChapterIdentity("42", "chapter-b")
        val pageBeforeReload = WebtoonSpreadPageIdentity(chapter, 12)
        // A reloaded chapter creates new ReaderPage instances, but the stable identity matches.
        val pageAfterReload = WebtoonSpreadPageIdentity(
            WebtoonSpreadChapterIdentity("42", "chapter-b"),
            14,
        )

        assertTrue(
            WebtoonSpreadScrollGuard.shouldAcceptSelection(
                currentSourceIndex = -1,
                candidateSourceIndex = 4,
                scrollDirection = 1,
                currentIdentity = pageBeforeReload,
                candidateIdentity = pageAfterReload,
                candidateIsActiveChapter = true,
            ),
        )
    }

    @Test
    fun `new chapter activation allows the first page of the active chapter`() {
        val previous = WebtoonSpreadPageIdentity(WebtoonSpreadChapterIdentity("42", "chapter-a"), 18)
        val firstPage = WebtoonSpreadPageIdentity(WebtoonSpreadChapterIdentity("42", "chapter-b"), 0)

        assertTrue(
            WebtoonSpreadScrollGuard.shouldAcceptSelection(
                currentSourceIndex = -1,
                candidateSourceIndex = 0,
                scrollDirection = 1,
                currentIdentity = previous,
                candidateIdentity = firstPage,
                candidateIsActiveChapter = true,
            ),
        )
    }

    @Test
    fun `direction reversal accepts movement in the new gesture direction`() {
        val chapter = WebtoonSpreadChapterIdentity("42", "chapter-b")
        val current = WebtoonSpreadPageIdentity(chapter, 12)
        val earlier = WebtoonSpreadPageIdentity(chapter, 11)
        val later = WebtoonSpreadPageIdentity(chapter, 13)

        assertFalse(
            WebtoonSpreadScrollGuard.shouldAcceptSelection(
                currentSourceIndex = -1,
                candidateSourceIndex = 13,
                scrollDirection = -1,
                currentIdentity = current,
                candidateIdentity = later,
                candidateIsActiveChapter = false,
            ),
        )
        assertTrue(
            WebtoonSpreadScrollGuard.shouldAcceptSelection(
                currentSourceIndex = -1,
                candidateSourceIndex = 11,
                scrollDirection = -1,
                currentIdentity = current,
                candidateIdentity = earlier,
                candidateIsActiveChapter = false,
            ),
        )
        // A new forward gesture supplies a new direction and must allow forward progress again.
        assertTrue(
            WebtoonSpreadScrollGuard.shouldAcceptSelection(
                currentSourceIndex = -1,
                candidateSourceIndex = 13,
                scrollDirection = 1,
                currentIdentity = current,
                candidateIdentity = later,
                candidateIsActiveChapter = false,
            ),
        )
    }

    @Test
    fun `forward scroll rejects a previous chapter transition`() {
        assertFalse(
            WebtoonSpreadScrollGuard.shouldAcceptTransition(
                scrollDirection = 1,
                isForwardTransition = false,
            ),
        )
        assertTrue(
            WebtoonSpreadScrollGuard.shouldAcceptTransition(
                scrollDirection = 1,
                isForwardTransition = true,
            ),
        )
    }

    @Test
    fun `backward scroll rejects a next chapter transition`() {
        assertFalse(
            WebtoonSpreadScrollGuard.shouldAcceptTransition(
                scrollDirection = -1,
                isForwardTransition = true,
            ),
        )
        assertTrue(
            WebtoonSpreadScrollGuard.shouldAcceptTransition(
                scrollDirection = -1,
                isForwardTransition = false,
            ),
        )
    }

    @Test
    fun `stationary selection allows either chapter transition`() {
        assertTrue(
            WebtoonSpreadScrollGuard.shouldAcceptTransition(
                scrollDirection = 0,
                isForwardTransition = true,
            ),
        )
        assertTrue(
            WebtoonSpreadScrollGuard.shouldAcceptTransition(
                scrollDirection = 0,
                isForwardTransition = false,
            ),
        )
    }

    @Test
    fun `chapter identity is unique within a manga and scoped by manga id`() {
        val sameChapterAfterReload = WebtoonSpreadChapterIdentity("42", "chapter-a")
        val differentChapter = WebtoonSpreadChapterIdentity("42", "chapter-b")
        val sameUrlDifferentManga = WebtoonSpreadChapterIdentity("99", "chapter-a")

        assertEquals(
            WebtoonSpreadChapterIdentity("42", "chapter-a"),
            sameChapterAfterReload,
        )
        assertFalse(sameChapterAfterReload == differentChapter)
        assertFalse(sameChapterAfterReload == sameUrlDifferentManga)
    }
}

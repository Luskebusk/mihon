package eu.kanade.tachiyomi.ui.reader.viewer.pager

import eu.kanade.tachiyomi.ui.reader.model.ReaderChapter
import eu.kanade.tachiyomi.ui.reader.model.ReaderPage
import eu.kanade.tachiyomi.ui.reader.model.ViewerChapters
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import tachiyomi.domain.chapter.model.Chapter

class PagerItemsTest {

    private val chapter = ReaderChapter(Chapter.create())
    private val pages = List(4) { index -> ReaderPage(index).also { it.chapter = chapter } }

    init {
        chapter.state = ReaderChapter.State.Loaded(pages)
    }

    /** Stitches pages 2 and 3 onto page 1. */
    private fun merge() {
        pages[1].mergedPages = listOf(pages[2], pages[3])
        pages[2].mergedInto = pages[1]
        pages[3].mergedInto = pages[1]
    }

    private fun pagerItems(isReversed: Boolean = false, mergeSplitPages: Boolean = true) =
        PagerItems(isReversed) { mergeSplitPages }.also { setChapters(it) }

    private fun setChapters(items: PagerItems) {
        val update = items.setChapters(
            ViewerChapters(chapter, null, null),
            forceTransition = false,
            currentPosition = 0,
        )
        assertEquals(null, update.insertPage)
    }

    private fun shown(items: PagerItems) = items.items.filterIsInstance<ReaderPage>().map { it.index }

    @Test
    fun `leaves out stitched pages only when enabled`() {
        merge()

        assertEquals(listOf(0, 1), shown(pagerItems()))
        assertEquals(listOf(1, 0), shown(pagerItems(isReversed = true)))
        assertEquals(listOf(0, 1, 2, 3), shown(pagerItems(mergeSplitPages = false)))
    }

    @Test
    fun `reports progress for the last stitched page`() {
        merge()

        assertSame(pages[3], pagerItems().progressPage(pages[1]))
        assertSame(pages[0], pagerItems().progressPage(pages[0]))
        assertSame(pages[1], pagerItems(mergeSplitPages = false).progressPage(pages[1]))
    }

    @Test
    fun `finds stitched pages at the page they are shown with`() {
        merge()
        val items = pagerItems()

        assertEquals(items.items.indexOf(pages[1]), items.positionOf(pages[3]))
        assertEquals(-1, items.positionOf(ReaderPage(9)))
    }

    @Test
    fun `removes pages stitched while reading and puts them back if it failed`() {
        listOf(false, true).forEach { isReversed ->
            val items = pagerItems(isReversed)
            val all = shown(items)
            val strips = listOf(pages[2], pages[3])

            assertTrue(items.onStripsMerged(strips))
            assertFalse(items.onStripsMerged(strips))
            assertEquals(all.filter { it < 2 }, shown(items))

            assertTrue(items.onMergeFailed(pages[1], strips))
            assertFalse(items.onMergeFailed(pages[1], strips))
            assertEquals(all, shown(items))
        }
    }

    @Test
    fun `lists the pages after a page and its strips in reading order`() {
        pages[0].mergedPages = listOf(pages[1])

        listOf(false, true).forEach { isReversed ->
            val items = pagerItems(isReversed)
            assertEquals(listOf(pages[2], pages[3]), items.pagesAfter(pages[0], count = 5))
            assertEquals(listOf(pages[2]), items.pagesAfter(pages[0], count = 1))
            assertEquals(emptyList<ReaderPage>(), items.pagesAfter(pages[3], count = 5))
        }
    }
}

package eu.kanade.tachiyomi.ui.reader.viewer.pager

import eu.kanade.tachiyomi.ui.reader.model.ReaderChapter
import eu.kanade.tachiyomi.ui.reader.model.ReaderPage
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Test
import tachiyomi.core.common.util.system.SplitPageDetector
import tachiyomi.domain.chapter.model.Chapter
import java.io.InputStream

class SplitPageGrouperTest {

    private val stream = { InputStream.nullInputStream() }

    /** Height ratios of a chapter whose pages were cut every 830 px at a width of 1440 px. */
    private val threeStripPages = listOf(0.576f, 0.577f, 0.267f)

    private fun grouper(ratios: List<Float>, seam: SplitPageDetector.Seam) = SplitPageGrouper(
        object : SplitPageGrouper.Images {
            override fun canGrow(group: List<ReaderPage>) =
                SplitPageDetector.canGrow(group.map { ratios[it.index] })

            override fun looksIncomplete(group: List<ReaderPage>) =
                SplitPageDetector.looksIncomplete(group.map { ratios[it.index] })

            override fun continues(group: List<ReaderPage>, next: ReaderPage) =
                SplitPageDetector.accepts(group.map { ratios[it.index] }, ratios[next.index]) { seam }
        },
    )

    private fun pages(count: Int, loaded: Boolean) = List(count) { index ->
        ReaderPage(index, stream = stream.takeIf { loaded })
    }

    private fun groups(pages: List<ReaderPage>) = pages
        .filter { it.mergedInto == null }
        .map { page -> (listOf(page) + page.mergedPages).map { it.index } }

    @Test
    fun `groups every strip of downloaded pages`() {
        val ratios = listOf(1.42f) + threeStripPages + threeStripPages + listOf(1.42f)
        val pages = pages(ratios.size, loaded = true)

        grouper(ratios, SplitPageDetector.Seam.UNKNOWN).preprocess(pages)

        assertEquals(listOf(listOf(0), listOf(1, 2, 3), listOf(4, 5, 6), listOf(7)), groups(pages))
    }

    @Test
    fun `adds strips as they are downloaded`() {
        val ratios = threeStripPages + threeStripPages
        val pages = pages(ratios.size, loaded = false)
        val grouper = grouper(ratios, SplitPageDetector.Seam.UNKNOWN)

        pages[0].stream = stream
        assertSame(pages[1], grouper.resolve(pages[0], pages).pending)
        pages[1].stream = stream
        // Belongs to the page before it, so it must not start a group of its own
        assertEquals(SplitPageGrouper.Resolution(), grouper.resolve(pages[1], pages))
        val partial = grouper.resolve(pages[0], pages)
        assertEquals(listOf(pages[1]), partial.strips)
        assertSame(pages[2], partial.pending)
        pages[2].stream = stream
        assertEquals(listOf(pages[1], pages[2]), grouper.resolve(pages[0], pages).strips)
        pages[3].stream = stream
        assertSame(pages[4], grouper.resolve(pages[3], pages).pending)
        assertEquals(listOf(1, 2), groups(pages).first().drop(1))
    }

    @Test
    fun `takes over strips grouped earlier when reading backwards`() {
        val ratios = threeStripPages
        val pages = pages(ratios.size, loaded = false)
        val grouper = grouper(ratios, SplitPageDetector.Seam.UNKNOWN)

        pages[2].stream = stream
        grouper.resolve(pages[2], pages)
        pages[1].stream = stream
        assertEquals(listOf(pages[2]), grouper.resolve(pages[1], pages).strips)
        pages[0].stream = stream
        assertEquals(listOf(pages[1], pages[2]), grouper.resolve(pages[0], pages).strips)

        assertEquals(listOf(listOf(0, 1, 2)), groups(pages))
        assertEquals(emptyList<ReaderPage>(), pages[1].mergedPages)
    }

    @Test
    fun `shows all strips separately after stitching failed`() {
        val pages = pages(3, loaded = true)
        val grouper = grouper(threeStripPages, SplitPageDetector.Seam.CONTINUOUS)
        grouper.preprocess(pages)

        grouper.unmerge(pages[0])

        assertEquals(listOf(listOf(0), listOf(1), listOf(2)), groups(pages))
        assertNull(grouper.resolve(pages[0], pages).pending)
        assertEquals(emptyList<ReaderPage>(), grouper.resolve(pages[0], pages).strips)
    }

    private fun chapterPages(count: Int, vararg loaded: Int): List<ReaderPage> {
        val chapter = ReaderChapter(Chapter.create())
        return pages(count, loaded = false).onEach {
            it.chapter = chapter
            if (it.index in loaded) it.stream = stream
        }.also { chapter.state = ReaderChapter.State.Loaded(it) }
    }

    /** Loads pages on demand, and keeps which ones were asked for. */
    private class Loader(private val stream: () -> InputStream, private val failing: Set<Int> = emptySet()) {
        val requested = mutableListOf<Int>()

        suspend fun load(page: ReaderPage): Boolean {
            yield()
            if (page.stream != null) return true
            requested += page.index
            if (page.index in failing) return false
            page.stream = stream
            return true
        }
    }

    @Test
    fun `finds the whole page when starting at any of its strips`() = runTest {
        val ratios = threeStripPages + threeStripPages + threeStripPages
        (3..5).forEach { start ->
            val pages = chapterPages(ratios.size, start)
            val grouper = grouper(ratios, SplitPageDetector.Seam.UNKNOWN)

            grouper.settle(pages[start], onlyIfIncomplete = true, Loader(stream)::load)

            assertEquals(listOf(pages[4], pages[5]), pages[3].mergedPages, "Starting at $start")
        }
    }

    @Test
    fun `finds the whole page when strips are settled at the same time`() = runTest {
        val pages = chapterPages(6, 3, 4, 5)
        val grouper = grouper(threeStripPages + threeStripPages, SplitPageDetector.Seam.UNKNOWN)
        val loader = Loader(stream)

        listOf(5, 4, 3).map { launch { grouper.settle(pages[it], onlyIfIncomplete = true, loader::load) } }.joinAll()

        assertEquals(listOf(pages[4], pages[5]), pages[3].mergedPages)
    }

    @Test
    fun `does not wait for other pages if a page looks complete`() = runTest {
        val pages = chapterPages(3, 1)
        val loader = Loader(stream)

        grouper(List(3) { 1.42f }, SplitPageDetector.Seam.UNKNOWN)
            .settle(pages[1], onlyIfIncomplete = true, loader::load)

        assertEquals(emptyList<Int>(), loader.requested)
    }

    @Test
    fun `finds a last strip after a page that looks complete when preparing ahead`() = runTest {
        val pages = chapterPages(2, 0)

        grouper(listOf(1.35f, 0.2f), SplitPageDetector.Seam.UNKNOWN)
            .settle(pages[0], onlyIfIncomplete = false, Loader(stream)::load)

        assertEquals(listOf(pages[1]), pages[0].mergedPages)
    }

    @Test
    fun `stops waiting if a strip fails to load`() = runTest {
        val pages = chapterPages(3, 0)
        val loader = Loader(stream, failing = setOf(2))

        grouper(threeStripPages, SplitPageDetector.Seam.UNKNOWN)
            .settle(pages[0], onlyIfIncomplete = true, loader::load)

        assertEquals(listOf(pages[1]), pages[0].mergedPages)
        assertEquals(listOf(1, 2), loader.requested)
    }
}

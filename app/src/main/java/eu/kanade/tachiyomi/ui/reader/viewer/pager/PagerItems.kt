package eu.kanade.tachiyomi.ui.reader.viewer.pager

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import eu.kanade.tachiyomi.ui.reader.model.ChapterTransition
import eu.kanade.tachiyomi.ui.reader.model.InsertPage
import eu.kanade.tachiyomi.ui.reader.model.ReaderChapter
import eu.kanade.tachiyomi.ui.reader.model.ReaderPage
import eu.kanade.tachiyomi.ui.reader.model.ViewerChapters
import eu.kanade.tachiyomi.ui.reader.viewer.viewerItems

/**
 * Items of a pager, where [ViewerChapters] updates are posted, inverted when the pager [isReversed] reads right to
 * left. Wide pages split in two get an [InsertPage] for their second half. With [mergeSplitPages], pages stitched onto
 * an earlier one are left out.
 */
class PagerItems(
    private val isReversed: Boolean,
    private val mergeSplitPages: () -> Boolean,
) {

    /**
     * List of currently set items.
     */
    var items: List<Any> by mutableStateOf(emptyList())
        private set

    /**
     * Holds preprocessed items so they don't get removed when changing chapter
     */
    private var preprocessed: List<InsertPage> = emptyList()

    var nextTransition: ChapterTransition.Next? = null
        private set

    var currentChapter: ReaderChapter? = null
        private set

    /**
     * Updates the items with the given [chapters] while the pager is at [currentPosition], and returns where it must
     * go next.
     */
    fun setChapters(chapters: ViewerChapters, forceTransition: Boolean, currentPosition: Int): Update {
        var insertPageLastPage: InsertPage? = null

        val currPages = chapters.currChapter.pages?.toMutableList()?.also { pages ->
            val lastPage = pages.last()

            // Insert preprocessed pages into current page list. Pages of the adjacent chapters are split too, and
            // placed by their index, so only this chapter's belong here.
            preprocessed.filter { it.chapter.chapter.id == chapters.currChapter.chapter.id }
                .sortedByDescending { it.index }
                .forEach { page ->
                    if (lastPage.index == page.index) {
                        insertPageLastPage = page
                    }
                    pages.add(page.index + 1, page)
                }
        }

        val newItems = viewerItems(chapters, forceTransition, currPages)
        if (mergeSplitPages()) {
            // Decided off the main thread by SplitPageMerger, this only reads the result
            newItems.removeAll { it is ReaderPage && it !is InsertPage && it.mergedInto != null }
        }
        currentChapter = chapters.currChapter
        nextTransition = ChapterTransition.Next(chapters.currChapter, chapters.nextChapter)

        val currentItem = items.getOrNull(currentPosition)

        if (isReversed) {
            newItems.reverse()
        }

        val adjacentChapterIds = setOfNotNull(chapters.prevChapter?.chapter?.id, chapters.nextChapter?.chapter?.id)
        preprocessed = preprocessed.filter { it.chapter.chapter.id in adjacentChapterIds }
        items = newItems

        // The pager only follows the pages it has laid out, so before its first layout it would stay at the same
        // position while pages are added in front, e.g. the next chapter's in right to left, and land in another
        // chapter
        val position = items.indexOf(currentItem).takeIf { it != -1 && it != currentPosition }
        return Update(position, insertPageLastPage)
    }

    /**
     * Adds [newPage], the second half of [currentPage], and returns whether the items changed.
     */
    fun onPageSplit(currentPage: Any?, newPage: InsertPage): Boolean {
        if (currentPage !is ReaderPage) return false

        val currentIndex = items.indexOf(currentPage)

        // Put aside pages of an adjacent chapter until it becomes the current one, so they are not lost on the change
        if (currentPage.chapter.chapter.id != currentChapter?.chapter?.id) {
            val chapterId = newPage.chapter.chapter.id
            if (preprocessed.none { it.chapter.chapter.id == chapterId && it.index == newPage.index }) {
                preprocessed = preprocessed + newPage
            }
            return false
        }

        val placeAtIndex = if (isReversed) currentIndex else currentIndex + 1

        // It will enter a endless cycle of insert pages
        if (isReversed && placeAtIndex - 1 >= 0 && items[placeAtIndex - 1] is InsertPage) {
            return false
        }

        // Same here it will enter a endless cycle of insert pages
        if (items[placeAtIndex] is InsertPage) {
            return false
        }

        items = items.toMutableList().apply { add(placeAtIndex, newPage) }
        return true
    }

    fun cleanupPageSplit() {
        items = items.filterNot { it is InsertPage }
    }

    /**
     * Removes [strips] after they were stitched onto the page before them, and returns whether the items changed.
     */
    fun onStripsMerged(strips: List<ReaderPage>): Boolean {
        val newItems = items - strips.toSet()
        if (newItems.size == items.size) return false
        items = newItems
        return true
    }

    /**
     * Puts [strips] back next to [page] after stitching them failed, in case they were already left out, so their
     * content can still be read. Returns whether the items changed.
     */
    fun onMergeFailed(page: ReaderPage, strips: List<ReaderPage>): Boolean {
        val missing = strips.filter { it !in items }
        val index = items.indexOf(page)
        if (missing.isEmpty() || index == -1) return false
        // Strips are merged in reading order, so the missing ones are the closest to the page
        items = items.toMutableList().apply {
            if (isReversed) addAll(index, missing.asReversed()) else addAll(index + 1, missing)
        }
        return true
    }

    /**
     * The position of [page], or of the page it's stitched onto and shown with, or -1.
     */
    fun positionOf(page: ReaderPage): Int {
        val position = items.indexOf(page)
        if (position != -1) return position
        return page.mergedInto?.let(items::indexOf) ?: -1
    }

    /**
     * The next [count] pages after [page] and its strips in reading order, across chapters.
     */
    fun pagesAfter(page: ReaderPage, count: Int): List<ReaderPage> {
        val position = items.indexOf(page)
        if (position == -1) return emptyList()
        val following = if (isReversed) items.subList(0, position).asReversed() else items.drop(position + 1)
        return following.asSequence()
            .filterIsInstance<ReaderPage>()
            .filter { it !is InsertPage && it !in page.mergedPages }
            .take(count)
            .toList()
    }

    /**
     * The page to report progress for when [page] is shown. A merged page also shows the pages stitched below it, so
     * that's the last one. Otherwise a chapter ending on a merged page would stop short of the end and never be
     * marked as read.
     */
    fun progressPage(page: ReaderPage): ReaderPage {
        if (!mergeSplitPages() || page is InsertPage) return page
        return page.mergedPages.lastOrNull() ?: page
    }

    /**
     * Where the pager goes after the items change: to [position] to stay on the same item, then to [insertPage] at
     * the end of the chapter, which it would skip otherwise.
     */
    class Update(val position: Int?, val insertPage: InsertPage?)
}

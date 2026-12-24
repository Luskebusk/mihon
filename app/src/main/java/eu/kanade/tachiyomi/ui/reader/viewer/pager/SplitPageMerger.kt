package eu.kanade.tachiyomi.ui.reader.viewer.pager

import eu.kanade.tachiyomi.ui.reader.model.InsertPage
import eu.kanade.tachiyomi.ui.reader.model.ReaderPage
import logcat.LogPriority
import okio.BufferedSource
import okio.buffer
import okio.source
import tachiyomi.core.common.util.system.ImageUtil
import tachiyomi.core.common.util.system.logcat

/**
 * Decides which consecutive pages belong together for the "Merge split pages" feature.
 *
 * All functions do disk I/O and must not be called from the main thread.
 */
object SplitPageMerger : SplitPageGrouper(SplitPageImages)

/**
 * Groups the strips of split pages. The first page of a group is the one the others are stitched
 * onto.
 *
 * This is the only place that writes [ReaderPage.mergedPages], [ReaderPage.mergedInto] and
 * [ReaderPage.mergeChecked], so that a page is never part of two groups, no matter in which order
 * pages finish loading.
 */
open class SplitPageGrouper(private val images: Images) {

    /**
     * Image checks needed to group pages. All of them return null if an image couldn't be read.
     */
    interface Images {
        /** Whether the page consisting of [group] could still be missing strips. */
        fun canGrow(group: List<ReaderPage>): Boolean?

        /** Whether [group] is likely only a part of a page. */
        fun looksIncomplete(group: List<ReaderPage>): Boolean?

        /** Whether [next] continues the page consisting of [group]. */
        fun continues(group: List<ReaderPage>, next: ReaderPage): Boolean?
    }

    /**
     * @property strips the pages that must be stitched below the page, empty to show it as is.
     * @property pending the page that could be the next strip, but isn't downloaded yet.
     */
    data class Resolution(
        val strips: List<ReaderPage> = emptyList(),
        val pending: ReaderPage? = null,
    )

    /**
     * Groups all [pages] whose images are already available (downloaded and local chapters), in
     * reading order. Called while the chapter is loading so the pager never has to show the strips
     * separately first.
     */
    fun preprocess(pages: List<ReaderPage>) {
        pages.forEach { page ->
            if (page.stream != null && page.mergedInto == null) {
                resolve(page, pages)
            }
        }
    }

    /**
     * Returns what to do with [page], looking for further strips if they may not all be found yet.
     *
     * @param chapterPages the pages of the page's chapter, needed while the chapter is still
     *        loading and they aren't reachable through the page yet.
     */
    @Synchronized
    fun resolve(page: ReaderPage, chapterPages: List<ReaderPage>? = null): Resolution {
        if (page is InsertPage || page.mergedInto != null) return Resolution()
        if (page.mergeChecked) return Resolution(page.mergedPages)

        val pages = chapterPages ?: page.chapter.pages ?: return Resolution(page.mergedPages)
        val index = if (pages.getOrNull(page.index) === page) page.index else pages.indexOf(page)
        if (index < 0 || page.stream == null) return Resolution(page.mergedPages)

        if (page.mergedPages.isEmpty() && isClaimedByPrevious(page, pages, index)) return Resolution()

        while (true) {
            val group = listOf(page) + page.mergedPages
            val canGrow = images.canGrow(group) ?: break
            val next = pages.getOrNull(index + group.size)
            if (!canGrow || next == null) {
                page.mergeChecked = true
                break
            }
            if (next.stream == null) return Resolution(page.mergedPages, pending = next)

            // Couldn't read the images if null, try again on the next render
            val continues = continuesWithGroup(group, next) ?: break
            if (!continues) {
                page.mergeChecked = true
                break
            }
            append(page, next)
        }
        return Resolution(page.mergedPages)
    }

    /**
     * Finds all strips of the page that [page] is a part of, including the ones before it, waiting
     * for images that aren't available yet. Afterwards [page] either has all its strips, or is one
     * of another page's (see [ReaderPage.mergedInto]), as far as images could be loaded.
     *
     * @param onlyIfIncomplete don't wait for more images once the page looks complete. It can still
     *        turn out to have another strip.
     * @param load waits until a page's image is available, and returns whether it is.
     */
    suspend fun settle(page: ReaderPage, onlyIfIncomplete: Boolean, load: suspend (ReaderPage) -> Boolean) {
        val pages = page.chapter.pages ?: return
        if (page is InsertPage || page.stream == null) return

        // Find the first strip, as reading can start in the middle of a page
        var start = page.mergedInto ?: page
        for (attempt in 1..MAX_STRIPS_BACK) {
            val previous = pages.getOrNull(start.index - 1) ?: break
            // Decided without this page
            if ((previous.mergedInto ?: previous).mergeChecked) break
            if (images.looksIncomplete(groupOf(start)) != true) break
            if (!load(previous)) break
            val head = previous.mergedInto ?: previous
            if (images.continues(groupOf(head), start) != true) break
            start = head
        }

        while (true) {
            val pending = resolve(start).pending ?: return
            if (onlyIfIncomplete && images.looksIncomplete(groupOf(start)) != true) return
            if (!load(pending)) return
        }
    }

    private fun groupOf(page: ReaderPage) = listOf(page) + page.mergedPages

    /**
     * Undoes the grouping of [page] after stitching failed, so all its pages are shown separately
     * and the merge isn't attempted again.
     */
    @Synchronized
    fun unmerge(page: ReaderPage) {
        val strips = page.mergedPages
        page.mergedPages = emptyList()
        page.mergeChecked = true
        strips.forEach {
            it.mergedInto = null
            it.mergeChecked = true
        }
    }

    /**
     * Whether the group before [page] is still open and would take it as its next strip. The page
     * is left alone then, so that it doesn't start its own group at the same time.
     */
    private fun isClaimedByPrevious(page: ReaderPage, pages: List<ReaderPage>, index: Int): Boolean {
        val previous = pages.getOrNull(index - 1) ?: return false
        val head = previous.mergedInto ?: previous
        if (head.mergeChecked || head.stream == null) return false
        return images.continues(listOf(head) + head.mergedPages, page) == true
    }

    /**
     * Whether [next] continues [group]. If it already has strips of its own, which happens when
     * reading backwards or starting in the middle of a split page, all of them have to.
     */
    private fun continuesWithGroup(group: List<ReaderPage>, next: ReaderPage): Boolean? {
        var current = group
        (listOf(next) + next.mergedPages).forEach { strip ->
            val continues = images.continues(current, strip)
            if (continues != true) return continues
            current = current + strip
        }
        return true
    }

    private fun append(page: ReaderPage, next: ReaderPage) {
        val strips = listOf(next) + next.mergedPages
        next.mergedPages = emptyList()
        strips.forEach {
            it.mergedInto = page
            it.mergeChecked = true
        }
        page.mergedPages = page.mergedPages + strips
    }
}

/** How far to look for the start of a split page. */
private const val MAX_STRIPS_BACK = 5

private object SplitPageImages : SplitPageGrouper.Images {

    override fun canGrow(group: List<ReaderPage>): Boolean? {
        return withSources(group) { ImageUtil.canSplitPageGrow(it) }
    }

    override fun looksIncomplete(group: List<ReaderPage>): Boolean? {
        return withSources(group) { ImageUtil.looksLikePartialPage(it) }
    }

    override fun continues(group: List<ReaderPage>, next: ReaderPage): Boolean? {
        return withSources(group + next) { ImageUtil.continuesSplitPage(it.dropLast(1), it.last()) }
    }

    private fun <T> withSources(pages: List<ReaderPage>, block: (List<BufferedSource>) -> T?): T? {
        val sources = mutableListOf<BufferedSource>()
        return try {
            // Buffered lazily so only the image headers are read unless more is needed
            pages.forEach { page ->
                sources += (page.stream ?: return null)().source().buffer()
            }
            block(sources)
        } catch (e: Throwable) {
            logcat(LogPriority.WARN, e) { "Failed to evaluate split page" }
            null
        } finally {
            sources.forEach { runCatching { it.close() } }
        }
    }
}

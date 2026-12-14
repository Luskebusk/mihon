package eu.kanade.tachiyomi.ui.reader.viewer.pager

import eu.kanade.tachiyomi.ui.reader.model.InsertPage
import eu.kanade.tachiyomi.ui.reader.model.ReaderPage
import logcat.LogPriority
import okio.buffer
import okio.source
import tachiyomi.core.common.util.system.ImageUtil
import tachiyomi.core.common.util.system.logcat
import java.io.InputStream

/**
 * Decides which consecutive pages belong together for the "Merge split pages" feature.
 *
 * This is the only place that writes [ReaderPage.mergePartner], [ReaderPage.mergedInto] and
 * [ReaderPage.mergeChecked], so that a page is never both the top half of one pair and the
 * bottom half of another, no matter in which order pages finish loading.
 *
 * All functions do disk I/O and must not be called from the main thread.
 */
object SplitPageMerger {

    sealed interface Result {
        /** The page must be stitched with [partner], which follows it. */
        data class Merge(val partner: ReaderPage) : Result

        /** The page is shown as is. */
        data object None : Result

        /** The page could be the top half of [partner], but that page isn't downloaded yet. */
        data class Pending(val partner: ReaderPage) : Result
    }

    /**
     * Evaluates every pair in [pages] whose images are already available (downloaded and local
     * chapters), in reading order. Called while the chapter is loading so the pager never has to
     * show the halves separately first.
     */
    fun preprocess(pages: List<ReaderPage>) {
        pages.forEach { page ->
            if (page.stream != null && page.mergedInto == null) {
                resolve(page, pages)
            }
        }
    }

    /**
     * Returns what to do with [page], evaluating its pair if that hasn't happened yet.
     *
     * @param chapterPages the pages of the page's chapter, needed while the chapter is still
     *        loading and they aren't reachable through the page yet.
     */
    @Synchronized
    fun resolve(page: ReaderPage, chapterPages: List<ReaderPage>? = null): Result {
        if (page is InsertPage) return Result.None
        page.mergePartner?.let { return Result.Merge(it) }
        if (page.mergeChecked || page.mergedInto != null) return Result.None

        val pages = chapterPages ?: page.chapter.pages ?: return Result.None
        val index = if (pages.getOrNull(page.index) === page) page.index else pages.indexOf(page)
        if (index < 0) return Result.None

        val next = pages.getOrNull(index + 1)
        if (next == null || next.mergePartner != null || next.mergedInto != null) {
            page.mergeChecked = true
            return Result.None
        }

        val stream = page.stream ?: return Result.None

        // If the previous page is still undecided but would take this page as its bottom half,
        // leave this page alone so both don't claim a partner at the same time.
        val prev = pages.getOrNull(index - 1)
        if (prev != null && !prev.mergeChecked && prev.mergePartner == null && prev.mergedInto == null) {
            val prevStream = prev.stream
            if (prevStream != null && qualifies(prevStream, stream) == true) return Result.None
        }

        val nextStream = next.stream
        if (nextStream == null) {
            val dimensions = dimensions(stream) ?: return Result.None
            if (dimensions.first == dimensions.second) {
                // Square pages are never the top half of a pair
                page.mergeChecked = true
                return Result.None
            }
            return Result.Pending(next)
        }

        return when (qualifies(stream, nextStream)) {
            true -> {
                page.mergePartner = next
                next.mergedInto = page
                next.mergeChecked = true
                page.mergeChecked = true
                Result.Merge(next)
            }
            false -> {
                page.mergeChecked = true
                Result.None
            }
            // Couldn't read the images, try again on the next render
            null -> Result.None
        }
    }

    /**
     * Undoes the pairing of [page] with its partner after stitching failed, so both pages are
     * shown separately and the merge isn't attempted again.
     */
    @Synchronized
    fun unmerge(page: ReaderPage) {
        val partner = page.mergePartner ?: return
        page.mergePartner = null
        page.mergeChecked = true
        partner.mergedInto = null
        partner.mergeChecked = true
    }

    private fun qualifies(top: () -> InputStream, bottom: () -> InputStream): Boolean? {
        return try {
            // Buffered lazily so only the image headers are read unless more is needed
            top().use { topIn ->
                bottom().use { bottomIn ->
                    ImageUtil.shouldMergeSplitPages(topIn.source().buffer(), bottomIn.source().buffer())
                }
            }
        } catch (e: Throwable) {
            logcat(LogPriority.WARN, e) { "Failed to evaluate split page pair" }
            null
        }
    }

    private fun dimensions(stream: () -> InputStream): Pair<Int, Int>? {
        return try {
            stream().use { ImageUtil.getImageDimensions(it.source().buffer()) }
        } catch (e: Throwable) {
            null
        }
    }
}

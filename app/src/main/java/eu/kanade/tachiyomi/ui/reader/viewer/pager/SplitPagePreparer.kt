package eu.kanade.tachiyomi.ui.reader.viewer.pager

import android.util.LruCache
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.ui.reader.model.ReaderPage
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import logcat.LogPriority
import okio.Buffer
import okio.ByteString
import tachiyomi.core.common.util.system.ImageUtil
import tachiyomi.core.common.util.system.logcat

/**
 * Finds and stitches split pages (see "Merge split pages") ahead of the page being read, so that
 * they are already whole when they come on screen.
 */
class SplitPagePreparer(
    private val scope: CoroutineScope,
    private val onStitched: (page: ReaderPage, strips: List<ReaderPage>) -> Unit,
) {

    /**
     * Recently stitched pages as encoded images, so showing one doesn't have to decode, stitch and
     * encode its strips again. Keyed by all pages of the stitched page, as strips can be added while
     * the chapter loads. Bounded by total byte size.
     */
    private val cache = object : LruCache<List<ReaderPage>, ByteString>(CACHE_BYTES) {
        override fun sizeOf(key: List<ReaderPage>, value: ByteString): Int = value.size
    }

    private val stitchMutex = Mutex()

    private var aheadJob: Job? = null

    /**
     * Prepares the pages of [upcoming], which follow the one being read in reading order. Replaces
     * the previous call's work. [current] is only waited for, as it takes part in deciding where the
     * next page starts.
     */
    fun prepareAhead(current: ReaderPage, upcoming: List<ReaderPage>) {
        aheadJob?.cancel()
        aheadJob = scope.launch(Dispatchers.IO) {
            val requested = upcoming.take(REQUESTED_PAGES).toSet()
            val load: suspend (ReaderPage) -> Boolean = { load(it, request = it in requested) }

            if (load(current)) SplitPageMerger.settle(current, onlyIfIncomplete = false, load)
            upcoming.forEach { page ->
                if (page.mergedInto != null) return@forEach
                if (!load(page)) return@forEach
                SplitPageMerger.settle(page, onlyIfIncomplete = false, load)
                val strips = page.mergedPages
                if (strips.isNotEmpty() && stitch(page, strips) != null) {
                    withContext(Dispatchers.Main) { onStitched(page, strips) }
                }
            }
        }
    }

    /**
     * Waits until it's known which strips [page] consists of, unless it looks like a whole page.
     */
    suspend fun settle(page: ReaderPage) = withContext(Dispatchers.IO) {
        SplitPageMerger.settle(page, onlyIfIncomplete = true) { load(it, request = true) }
    }

    /**
     * Returns the image of [page] with [strips] below it, or null if stitching them failed.
     */
    suspend fun stitch(page: ReaderPage, strips: List<ReaderPage>): ByteString? {
        val pages = listOf(page) + strips
        // One at a time as it takes a lot of memory, and so that a page isn't stitched twice when it
        // comes on screen meanwhile
        return stitchMutex.withLock {
            cache[pages] ?: withContext(Dispatchers.IO) {
                try {
                    val sources = pages.map {
                        val stream = checkNotNull(it.stream) { "Page ${it.number} has no image" }
                        stream().use { input -> Buffer().readFrom(input) }
                    }
                    // Cached right away, so the work isn't lost if this was cancelled by a page turn
                    ImageUtil.mergeVertically(sources)?.snapshot()?.also { cache.put(pages, it) }
                } catch (e: Exception) {
                    logcat(LogPriority.ERROR, e) { "Failed to read split page" }
                    null
                }
            }
        }
    }

    /**
     * Waits until the image of [page] is available, and returns false if loading it failed.
     *
     * @param request whether to ask for the page, instead of waiting until something else does.
     */
    private suspend fun load(page: ReaderPage, request: Boolean): Boolean {
        fun isReady() = page.status == Page.State.Ready && page.stream != null
        if (isReady()) return true
        val loader = page.chapter.pageLoader ?: return false
        return supervisorScope {
            val job = if (request) launch { loader.loadPage(page) } else null
            page.statusFlow.first { it == Page.State.Ready || it is Page.State.Error }
            job?.cancel()
            isReady()
        }
    }
}

private const val CACHE_BYTES = 24 * 1024 * 1024

/** How many pages to load early. Matches what is loaded ahead when that is limited. */
private const val REQUESTED_PAGES = 4

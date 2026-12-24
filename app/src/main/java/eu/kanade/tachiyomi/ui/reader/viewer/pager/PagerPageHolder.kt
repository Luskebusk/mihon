package eu.kanade.tachiyomi.ui.reader.viewer.pager

import android.annotation.SuppressLint
import android.content.Context
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.ui.reader.model.InsertPage
import eu.kanade.tachiyomi.ui.reader.model.ReaderPage
import eu.kanade.tachiyomi.ui.reader.viewer.ReaderPageErrorView
import eu.kanade.tachiyomi.ui.reader.viewer.ReaderPageImageView
import eu.kanade.tachiyomi.ui.reader.viewer.ReaderProgressIndicator
import eu.kanade.tachiyomi.ui.reader.viewer.processPagedImage
import eu.kanade.tachiyomi.widget.ViewPagerAdapter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import logcat.LogPriority
import okio.Buffer
import okio.BufferedSource
import tachiyomi.core.common.util.system.ImageUtil
import tachiyomi.core.common.util.system.logcat

/**
 * View of the ViewPager that contains a page of a chapter.
 */
@SuppressLint("ViewConstructor")
class PagerPageHolder(
    readerThemedContext: Context,
    val viewer: PagerViewer,
    val page: ReaderPage,
) : ReaderPageImageView(readerThemedContext), ViewPagerAdapter.PositionableView {

    /**
     * Item that identifies this view. Needed by the adapter to not recreate views.
     */
    override val item
        get() = page

    /**
     * Loading progress bar to indicate the current progress.
     */
    private var progressIndicator: ReaderProgressIndicator? = null // = ReaderProgressIndicator(readerThemedContext)

    /**
     * Error layout to show when the image fails to load.
     */
    private var errorLayout: ReaderPageErrorView? = null

    private val scope = MainScope()

    /**
     * Job for loading the page and processing changes to the page's status.
     */
    private var loadJob: Job? = null

    init {
        pageColorFilter = viewer.pageColorFilter
        loadJob = scope.launch { loadPageAndProcessStatus() }
    }

    /**
     * Called when this view is detached from the window. Unsubscribes any active subscription.
     */
    @SuppressLint("ClickableViewAccessibility")
    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        loadJob?.cancel()
        loadJob = null
        mergeJob?.cancel()
        mergeJob = null
    }

    private fun initProgressIndicator() {
        if (progressIndicator == null) {
            progressIndicator = ReaderProgressIndicator(context)
            addView(progressIndicator)
        }
    }

    /**
     * Loads the page and processes changes to the page's status.
     *
     * Returns immediately if the page has no PageLoader.
     * Otherwise, this function does not return. It will continue to process status changes until
     * the Job is cancelled.
     */
    private suspend fun loadPageAndProcessStatus() {
        val loader = page.chapter.pageLoader ?: return

        supervisorScope {
            launch(Dispatchers.IO) {
                loader.loadPage(page)
            }
            page.statusFlow.collectLatest { state ->
                when (state) {
                    Page.State.Queue -> setQueued()
                    Page.State.LoadPage -> setLoading()
                    Page.State.DownloadImage -> {
                        setDownloading()
                        page.progressFlow.collectLatest { value ->
                            progressIndicator?.setProgress(value)
                        }
                    }
                    Page.State.Ready -> setImage()
                    is Page.State.Error -> setError(state.error)
                }
            }
        }
    }

    /**
     * Called when the page is queued.
     */
    private fun setQueued() {
        initProgressIndicator()
        progressIndicator?.show()
        removeErrorLayout()
    }

    /**
     * Called when the page is loading.
     */
    private fun setLoading() {
        initProgressIndicator()
        progressIndicator?.show()
        removeErrorLayout()
    }

    /**
     * Called when the page is downloading.
     */
    private fun setDownloading() {
        initProgressIndicator()
        progressIndicator?.show()
        removeErrorLayout()
    }

    /**
     * Pages that were stitched below this one by [mergeWithStrips] (see "Merge split pages").
     * Read in [renderImage] after the image is displayed so that [PagerViewer.onStripsMerged] is
     * called only once the merged page is already on-screen, preventing the flash caused by an
     * early notifyDataSetChanged().
     */
    @Volatile
    private var mergedStrips: List<ReaderPage> = emptyList()

    /**
     * Pages that [mergeWithStrips] failed to stitch with this one; reported to the viewer by [renderImage]
     * so they can be shown on their own again.
     */
    @Volatile
    private var failedStrips: List<ReaderPage> = emptyList()

    /**
     * Page that could continue this one but whose image hadn't been downloaded yet when this page
     * was rendered (online chapters). Set by [mergeWithStrips], consumed by [setImage] which launches
     * [mergeWhenReady] to load it in the background and re-render merged once it's available,
     * without any user interaction.
     */
    @Volatile
    private var pendingStrip: ReaderPage? = null

    /**
     * Job that waits for pending strips to finish downloading (see [mergeWhenReady]).
     */
    private var mergeJob: Job? = null

    /**
     * Called when the page is ready.
     */
    private suspend fun setImage() {
        mergeJob?.cancel()
        mergeJob = null
        if (viewer.simplePaged.mergeSplitPages && !awaitSplitPage()) return
        renderImage()
        pendingStrip?.let { strip ->
            mergeJob = scope.launch { mergeWhenReady(strip) }
        }
    }

    /**
     * If the page looks like a part of a split one, waits until all its strips are found, so they aren't seen being
     * put together. Gives up if they take too long to load.
     *
     * @return false if the page is stitched onto an earlier one, and shown there instead.
     */
    private suspend fun awaitSplitPage(): Boolean {
        val isSettled = withTimeoutOrNull(INDICATOR_DELAY_MS) { viewer.splitPages.settle(page) } != null
        if (!isSettled) {
            initProgressIndicator()
            progressIndicator?.show()
            withTimeoutOrNull(MAX_STRIP_WAIT_MS) { viewer.splitPages.settle(page) }
        }
        val head = page.mergedInto ?: return true
        viewer.onStripsMerged(head, head.mergedPages)
        return false
    }

    /**
     * Displays the page's image, stitched with the ones following it if they belong together.
     */
    private suspend fun renderImage() {
        progressIndicator?.setProgress(0)
        mergedStrips = emptyList()
        failedStrips = emptyList()
        pendingStrip = null

        val streamFn = page.stream ?: return

        try {
            val buffer = withContext(Dispatchers.IO) { streamFn().use { Buffer().readFrom(it) } }
            // Merge with the strips found while the chapter was loading, or fall back to runtime
            // detection for online chapters whose streams weren't available yet.
            val merged = if (viewer.simplePaged.mergeSplitPages && page !is InsertPage) {
                withContext(Dispatchers.IO) { mergeWithStrips(page) }
            } else {
                null
            }
            // Splitting, merging and sampling the background decode the image, which is CPU work
            val (source, isAnimated, background) = withContext(Dispatchers.Default) {
                val source = merged ?: viewer.simplePaged.processPagedImage(item, buffer, viewer is L2RPagerViewer) {
                    viewer.onPageSplit(item, it)
                }
                val isAnimated = ImageUtil.isAnimatedAndSupported(source)
                val background = if (!isAnimated && viewer.general.automaticBackground) {
                    ImageUtil.chooseBackground(context, source.peek().inputStream())
                } else {
                    null
                }
                Triple(source, isAnimated, background)
            }
            withContext(Dispatchers.Main) {
                setImage(
                    source,
                    isAnimated,
                    Config(
                        zoomDuration = viewer.general.doubleTapAnimDuration,
                        minimumScaleType = viewer.paged.page.imageScaleType.value,
                        cropBorders = viewer.paged.page.cropBorders,
                        zoomStartPosition = viewer.imageZoomType,
                        landscapeZoom = viewer.paged.page.landscapeZoom,
                    ),
                )
                if (!isAnimated) {
                    pageBackground = background
                }
                removeErrorLayout()
                // Remove the stitched pages from the adapter now that the merged image is already
                // displayed, which avoids a flash from notifyDataSetChanged().
                if (mergedStrips.isNotEmpty()) {
                    viewer.onStripsMerged(page, mergedStrips)
                }
                if (failedStrips.isNotEmpty()) {
                    viewer.onMergeFailed(page, failedStrips)
                }
            }
        } catch (e: Throwable) {
            logcat(LogPriority.ERROR, e)
            withContext(Dispatchers.Main) {
                setError(e)
            }
        }
    }

    /**
     * Stitches this page with the pages following it that [SplitPageMerger] decides are parts of
     * the same page.
     *
     * If the next potential strip hasn't been downloaded yet, it is stored in [pendingStrip] so
     * [setImage] can wait for it in the background and re-render when it's ready.
     *
     * Returns null if the page should not be merged (caller falls through to normal rendering).
     */
    private suspend fun mergeWithStrips(page: ReaderPage): BufferedSource? {
        val (strips, pending) = SplitPageMerger.resolve(page)
        pendingStrip = pending
        if (strips.isEmpty()) return null

        val merged = viewer.splitPages.stitch(page, strips)
        if (merged == null) {
            // Show all pages on their own instead of losing the strips' content
            SplitPageMerger.unmerge(page)
            pendingStrip = null
            failedStrips = strips
            return null
        }

        mergedStrips = strips
        return Buffer().write(merged)
    }

    /**
     * Requests [strip] to be loaded (it is usually already queued by the preloader), waits for it
     * to become ready, then checks whether it belongs to this page, and continues with the page
     * after it if so. Only if it does is [renderImage] run again to show the stitched page, so
     * ordinary pages aren't reloaded (which would reset their zoom) every time the page after them
     * finishes downloading.
     */
    private suspend fun mergeWhenReady(strip: ReaderPage) {
        val loader = page.chapter.pageLoader ?: return
        var next: ReaderPage? = strip
        while (next != null) {
            val current: ReaderPage = next
            supervisorScope {
                val stripLoadJob = launch(Dispatchers.IO) { loader.loadPage(current) }
                // Keeps waiting through errors, so a strip that only loads after a retry still merges
                current.statusFlow.first { it == Page.State.Ready && current.stream != null }
                stripLoadJob.cancel()
            }
            val resolution = withContext(Dispatchers.IO) { SplitPageMerger.resolve(page) }
            if (resolution.strips.isEmpty() || resolution.strips == mergedStrips) return
            renderImage()
            next = pendingStrip
        }
    }

    /**
     * Called when the page has an error.
     */
    private fun setError(error: Throwable?) {
        progressIndicator?.hide()
        showErrorLayout(error)
    }

    override fun onImageLoaded() {
        super.onImageLoaded()
        progressIndicator?.hide()
    }

    /**
     * Called when an image fails to decode.
     */
    override fun onImageLoadError(error: Throwable?) {
        super.onImageLoadError(error)
        setError(error)
    }

    /**
     * Called when an image is zoomed in/out.
     */
    override fun onScaleChanged(newScale: Float) {
        super.onScaleChanged(newScale)
        viewer.activity.hideMenu()
    }

    private fun showErrorLayout(error: Throwable?) {
        val errorLayout = errorLayout ?: ReaderPageErrorView(context).also {
            addView(it, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
            errorLayout = it
        }
        errorLayout.bind(
            page = page,
            error = error,
            sourceId = viewer.activity.viewModel.manga?.source,
            onButtonPressChange = { pressed -> viewer.pager.setGestureDetectorEnabled(!pressed) },
        )
    }

    /**
     * Removes the decode error layout from the holder, if found.
     */
    private fun removeErrorLayout() {
        errorLayout?.let(::removeView)
        errorLayout = null
    }
}

/** How long to wait for the rest of a split page before the wait is shown. */
private const val INDICATOR_DELAY_MS = 150L

/** How long to wait for the rest of a split page before showing what there is of it. */
private const val MAX_STRIP_WAIT_MS = 8_000L

package eu.kanade.tachiyomi.ui.reader.viewer.pager

import android.annotation.SuppressLint
import android.content.Context
import android.view.LayoutInflater
import androidx.core.view.isVisible
import eu.kanade.presentation.util.formattedMessage
import eu.kanade.tachiyomi.databinding.ReaderErrorBinding
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.ui.reader.model.InsertPage
import eu.kanade.tachiyomi.ui.reader.model.ReaderPage
import eu.kanade.tachiyomi.ui.reader.viewer.ReaderPageImageView
import eu.kanade.tachiyomi.ui.reader.viewer.ReaderProgressIndicator
import eu.kanade.tachiyomi.ui.webview.WebViewActivity
import eu.kanade.tachiyomi.widget.ViewPagerAdapter
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.supervisorScope
import logcat.LogPriority
import okio.Buffer
import okio.BufferedSource
import tachiyomi.core.common.i18n.stringResource
import tachiyomi.core.common.util.lang.launchIO
import tachiyomi.core.common.util.lang.withIOContext
import tachiyomi.core.common.util.lang.withUIContext
import tachiyomi.core.common.util.system.ImageUtil
import tachiyomi.core.common.util.system.logcat
import tachiyomi.i18n.MR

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
    private var errorLayout: ReaderErrorBinding? = null

    private val scope = MainScope()

    /**
     * Job for loading the page and processing changes to the page's status.
     */
    private var loadJob: Job? = null

    init {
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
            launchIO {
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
     * Pages that were stitched below this one by [process] (see "Merge split pages").
     * Read in [renderImage] after the image is displayed so that [PagerViewer.onStripsMerged] is
     * called only once the merged page is already on-screen, preventing the flash caused by an
     * early notifyDataSetChanged().
     */
    @Volatile
    private var mergedStrips: List<ReaderPage> = emptyList()

    /**
     * Pages that [process] failed to stitch with this one; reported to the viewer by [renderImage]
     * so they can be shown on their own again.
     */
    @Volatile
    private var failedStrips: List<ReaderPage> = emptyList()

    /**
     * Page that could continue this one but whose image hadn't been downloaded yet when this page
     * was rendered (online chapters). Set by [process], consumed by [setImage] which launches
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
        renderImage()
        pendingStrip?.let { strip ->
            mergeJob = scope.launch { mergeWhenReady(strip) }
        }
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
            val (source, isAnimated, background) = withIOContext {
                val source = streamFn().use { process(item, Buffer().readFrom(it)) }
                val isAnimated = ImageUtil.isAnimatedAndSupported(source)
                val background = if (!isAnimated && viewer.config.automaticBackground) {
                    ImageUtil.chooseBackground(context, source.peek().inputStream())
                } else {
                    null
                }
                Triple(source, isAnimated, background)
            }
            withUIContext {
                setImage(
                    source,
                    isAnimated,
                    Config(
                        zoomDuration = viewer.config.doubleTapAnimDuration,
                        minimumScaleType = viewer.config.imageScaleType,
                        cropBorders = viewer.config.imageCropBorders,
                        zoomStartPosition = viewer.config.imageZoomType,
                        landscapeZoom = viewer.config.landscapeZoom,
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
            withUIContext {
                setError(e)
            }
        }
    }

    private fun process(page: ReaderPage, imageSource: BufferedSource): BufferedSource {
        // Merge with the strips found while the chapter was loading, or fall back to runtime
        // detection for online chapters whose streams weren't available yet.
        if (viewer.config.mergeSplitPages && page !is InsertPage) {
            val merged = mergeWithStrips(page, imageSource)
            if (merged != null) return merged
        }

        if (viewer.config.dualPageRotateToFit) {
            return rotateDualPage(imageSource)
        }

        if (!viewer.config.dualPageSplit) {
            return imageSource
        }

        if (page is InsertPage) {
            return splitInHalf(imageSource)
        }

        val isDoublePage = ImageUtil.isWideImage(imageSource)
        if (!isDoublePage) {
            return imageSource
        }

        onPageSplit(page)

        return splitInHalf(imageSource)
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
    private fun mergeWithStrips(page: ReaderPage, imageSource: BufferedSource): BufferedSource? {
        val (strips, pending) = SplitPageMerger.resolve(page)
        pendingStrip = pending
        if (strips.isEmpty()) return null

        val cacheKey = listOf(page) + strips
        viewer.mergedPageCache[cacheKey]?.let {
            mergedStrips = strips
            return Buffer().write(it)
        }

        val merged = try {
            val stripSources = strips.map { strip ->
                val stream = checkNotNull(strip.stream) { "Page ${strip.number} has no image" }
                stream().use { Buffer().readFrom(it) }
            }
            // Peek so the original image is still intact if stitching fails
            ImageUtil.mergeVertically(listOf(imageSource.peek()) + stripSources)
        } catch (e: Exception) {
            logcat(LogPriority.ERROR, e) { "Failed to read split page" }
            null
        }

        if (merged == null) {
            // Show all pages on their own instead of losing the strips' content
            SplitPageMerger.unmerge(page)
            pendingStrip = null
            failedStrips = strips
            return null
        }

        viewer.mergedPageCache.put(cacheKey, merged.snapshot())
        mergedStrips = strips
        return merged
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
                val stripLoadJob = launchIO { loader.loadPage(current) }
                // Keeps waiting through errors, so a strip that only loads after a retry still merges
                current.statusFlow.first { it == Page.State.Ready && current.stream != null }
                stripLoadJob.cancel()
            }
            val resolution = withIOContext { SplitPageMerger.resolve(page) }
            if (resolution.strips.isEmpty() || resolution.strips == mergedStrips) return
            renderImage()
            next = pendingStrip
        }
    }

    private fun rotateDualPage(imageSource: BufferedSource): BufferedSource {
        val isDoublePage = ImageUtil.isWideImage(imageSource)
        return if (isDoublePage) {
            val rotation = if (viewer.config.dualPageRotateToFitInvert) -90f else 90f
            ImageUtil.rotateImage(imageSource, rotation)
        } else {
            imageSource
        }
    }

    private fun splitInHalf(imageSource: BufferedSource): BufferedSource {
        var side = when {
            viewer is L2RPagerViewer && page is InsertPage -> ImageUtil.Side.RIGHT
            viewer !is L2RPagerViewer && page is InsertPage -> ImageUtil.Side.LEFT
            viewer is L2RPagerViewer && page !is InsertPage -> ImageUtil.Side.LEFT
            viewer !is L2RPagerViewer && page !is InsertPage -> ImageUtil.Side.RIGHT
            else -> error("We should choose a side!")
        }

        if (viewer.config.dualPageInvert) {
            side = when (side) {
                ImageUtil.Side.RIGHT -> ImageUtil.Side.LEFT
                ImageUtil.Side.LEFT -> ImageUtil.Side.RIGHT
            }
        }

        return ImageUtil.splitInHalf(imageSource, side)
    }

    private fun onPageSplit(page: ReaderPage) {
        val newPage = InsertPage(page)
        viewer.onPageSplit(page, newPage)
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

    private fun showErrorLayout(error: Throwable?): ReaderErrorBinding {
        if (errorLayout == null) {
            errorLayout = ReaderErrorBinding.inflate(LayoutInflater.from(context), this, true)
            errorLayout?.actionRetry?.viewer = viewer
            errorLayout?.actionRetry?.setOnClickListener {
                page.chapter.pageLoader?.retryPage(page)
            }
        }

        val imageUrl = page.imageUrl
        errorLayout?.actionOpenInWebView?.isVisible = imageUrl != null
        if (imageUrl != null) {
            if (imageUrl.startsWith("http", true)) {
                errorLayout?.actionOpenInWebView?.viewer = viewer
                errorLayout?.actionOpenInWebView?.setOnClickListener {
                    val sourceId = viewer.activity.viewModel.manga?.source

                    val intent = WebViewActivity.newIntent(context, imageUrl, sourceId)
                    context.startActivity(intent)
                }
            }
        }

        errorLayout?.errorMessage?.text = with(context) { error?.formattedMessage }
            ?: context.stringResource(MR.strings.decode_image_error)

        errorLayout?.root?.isVisible = true
        return errorLayout!!
    }

    /**
     * Removes the decode error layout from the holder, if found.
     */
    private fun removeErrorLayout() {
        errorLayout?.root?.isVisible = false
        errorLayout = null
    }
}

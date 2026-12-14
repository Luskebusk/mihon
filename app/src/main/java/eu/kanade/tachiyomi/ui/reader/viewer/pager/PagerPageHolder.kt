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
     * Partner page that was stitched below this one by [process] (see "Merge split pages").
     * Read and cleared in [setImage] after the image is displayed so that
     * [PagerViewer.onStripMerged] is called only once the merged page is already on-screen,
     * preventing the flash caused by an early notifyDataSetChanged().
     */
    @Volatile
    private var pageConsumedByMerge: ReaderPage? = null

    /**
     * Partner page that [process] failed to stitch with this one; reported to the viewer by
     * [setImage] so it can be shown on its own again.
     */
    @Volatile
    private var pageFailedToMerge: ReaderPage? = null

    /**
     * Potential merge partner whose image hadn't been downloaded yet when this page was rendered
     * (online chapters). Set by [process], consumed by [setImage] which launches
     * [mergeWhenPartnerReady] to load the partner in the background and re-render merged once
     * it's available, without any user interaction.
     */
    @Volatile
    private var pendingMergePartner: ReaderPage? = null

    /**
     * Job that waits for a pending merge partner to finish downloading (see [mergeWhenPartnerReady]).
     */
    private var mergeJob: Job? = null

    /**
     * Called when the page is ready.
     */
    private suspend fun setImage() {
        progressIndicator?.setProgress(0)
        pageConsumedByMerge = null
        pageFailedToMerge = null
        pendingMergePartner = null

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
                // Remove the consumed partner page from the adapter now that the merged image
                // is already displayed, which avoids a flash from notifyDataSetChanged().
                pageConsumedByMerge?.let {
                    pageConsumedByMerge = null
                    viewer.onStripMerged(page, it)
                }
                pageFailedToMerge?.let {
                    pageFailedToMerge = null
                    viewer.onMergeFailed(page, it)
                }
                // Partner page wasn't downloaded yet — load it in the background and
                // re-render merged as soon as it's available.
                pendingMergePartner?.let {
                    pendingMergePartner = null
                    mergeJob?.cancel()
                    mergeJob = scope.launch { mergeWhenPartnerReady(it) }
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
        // Merge with pre-identified partner page (set during chapter loading in PagerViewerAdapter),
        // or fall back to runtime detection for online chapters whose streams weren't available yet.
        if (viewer.config.mergeSplitPages && page !is InsertPage) {
            val merged = mergeWithPartner(page, imageSource)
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
     * Stitches this page with the page that follows it if [SplitPageMerger] decides they are two
     * halves of the same page.
     *
     * If the potential partner hasn't been downloaded yet, it is stored in [pendingMergePartner]
     * so [setImage] can wait for it in the background and re-render merged when it's ready.
     *
     * Returns null if the page should not be merged (caller falls through to normal rendering).
     */
    private fun mergeWithPartner(page: ReaderPage, imageSource: BufferedSource): BufferedSource? {
        val partner = when (val result = SplitPageMerger.resolve(page)) {
            is SplitPageMerger.Result.Merge -> result.partner
            is SplitPageMerger.Result.Pending -> {
                pendingMergePartner = result.partner
                return null
            }
            SplitPageMerger.Result.None -> return null
        }

        viewer.mergedPageCache[page]?.let {
            pageConsumedByMerge = partner
            return Buffer().write(it)
        }

        val merged = try {
            // Peek so the original image is still intact if stitching fails
            partner.stream?.let { partnerStream ->
                val partnerSource = partnerStream().use { Buffer().readFrom(it) }
                ImageUtil.mergeVertically(imageSource.peek(), partnerSource)
            }
        } catch (e: Exception) {
            logcat(LogPriority.ERROR, e) { "Failed to read merge partner page" }
            null
        }

        if (merged == null) {
            // Show both pages on their own instead of losing the partner's content
            SplitPageMerger.unmerge(page)
            pageFailedToMerge = partner
            return null
        }

        viewer.mergedPageCache.put(page, merged.snapshot())
        pageConsumedByMerge = partner
        return merged
    }

    /**
     * Requests [partner] to be loaded (it is usually already queued by the preloader), waits for
     * it to become ready, then checks whether the two pages belong together. Only if they do is
     * [setImage] run again to show the stitched page, so ordinary pages aren't reloaded (which
     * would reset their zoom) every time the page after them finishes downloading.
     */
    private suspend fun mergeWhenPartnerReady(partner: ReaderPage) {
        val loader = page.chapter.pageLoader ?: return
        supervisorScope {
            val partnerLoadJob = launchIO { loader.loadPage(partner) }
            // Keeps waiting through errors, so a partner that only loads after a retry still merges
            partner.statusFlow.first { it == Page.State.Ready && partner.stream != null }
            partnerLoadJob.cancel()
            val shouldMerge = withIOContext { SplitPageMerger.resolve(page) is SplitPageMerger.Result.Merge }
            if (shouldMerge) {
                setImage()
            }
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

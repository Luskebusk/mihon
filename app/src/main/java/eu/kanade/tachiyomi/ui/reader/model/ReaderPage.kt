package eu.kanade.tachiyomi.ui.reader.model

import eu.kanade.tachiyomi.source.model.Page
import java.io.InputStream

open class ReaderPage(
    @Suppress("OVERRIDE_DEPRECATION")
    override val index: Int,
    url: String = "",
    imageUrl: String? = null,
    musicKey: String? = null,
    var stream: (() -> InputStream)? = null,
) : Page(url, imageUrl, musicKey) {

    val number: Int
        get() = index + 1

    open lateinit var chapter: ReaderChapter

    /** Set by a viewer before the download; filled during [Page.State.DownloadImage]. */
    @Volatile
    var downloadStream: DownloadStream? = null

    /**
     * The pages following this one that are stitched below it, in reading order, when "Merge split
     * pages" is enabled. Only written by
     * [eu.kanade.tachiyomi.ui.reader.viewer.pager.SplitPageMerger].
     */
    @Volatile
    var mergedPages: List<ReaderPage> = emptyList()

    /**
     * The page this one is stitched onto, i.e. the inverse of [mergedPages]. A page with this set
     * is not shown on its own by the pager.
     */
    @Volatile
    var mergedInto: ReaderPage? = null

    /**
     * Whether it's final which pages are stitched below this one. Prevents repeated image decoding
     * across adapter reloads and render passes.
     */
    @Volatile
    var mergeChecked: Boolean = false
}

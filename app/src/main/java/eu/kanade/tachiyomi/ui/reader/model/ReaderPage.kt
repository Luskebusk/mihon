package eu.kanade.tachiyomi.ui.reader.model

import eu.kanade.tachiyomi.source.model.Page
import java.io.InputStream

open class ReaderPage(
    index: Int,
    url: String = "",
    imageUrl: String? = null,
    var stream: (() -> InputStream)? = null,
) : Page(index, url, imageUrl, null) {

    open lateinit var chapter: ReaderChapter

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

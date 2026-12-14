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
     * The next page that is stitched below this one when "Merge split pages" is enabled.
     * Only written by [eu.kanade.tachiyomi.ui.reader.viewer.pager.SplitPageMerger].
     */
    @Volatile
    var mergePartner: ReaderPage? = null

    /**
     * The previous page this one is stitched onto, i.e. the inverse of [mergePartner]. A page
     * with this set is not shown on its own by the pager.
     */
    @Volatile
    var mergedInto: ReaderPage? = null

    /**
     * Whether merge-pair evaluation has completed for this page (with both image streams
     * available). Prevents repeated image decoding across adapter reloads and render passes.
     */
    @Volatile
    var mergeChecked: Boolean = false
}

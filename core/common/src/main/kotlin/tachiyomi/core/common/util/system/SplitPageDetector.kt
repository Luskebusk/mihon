package tachiyomi.core.common.util.system

import kotlin.math.max
import kotlin.math.sqrt

/**
 * Rules of the "Merge split pages" feature: decides whether an image continues the page formed by
 * the images before it. A page can be cut into any number of strips.
 *
 * Sizes alone can't tell where a page ends when it was cut into strips of a fixed height, e.g.
 * 830 + 830 + 385: every one of those is landscape, and so is the first strip of the next page. The
 * artwork on both sides of the cut decides wherever there is any, sizes only when there isn't
 * (e.g. the cut goes through white space).
 *
 * All sizes are height / width ratios, so strips don't need the exact same width.
 */
object SplitPageDetector {

    enum class Seam {
        /** The artwork continues from one image into the other. */
        CONTINUOUS,

        /** Both edges have artwork, but it doesn't match. */
        BROKEN,

        /** At least one of the edges is blank, or the match isn't clear. */
        UNKNOWN,
    }

    /**
     * Whether more strips could still be added to a page consisting of [group].
     */
    fun canGrow(group: List<Float>): Boolean {
        return when (group.size) {
            0 -> false
            1 -> group[0] != 1f // Square pages are never the top of a split page
            else -> group.sum() < MAX_GROUP_RATIO
        }
    }

    /**
     * Whether [group] is too short to be a regular page, so it's likely to be missing strips. Double-page
     * spreads look the same.
     */
    fun looksIncomplete(group: List<Float>): Boolean = canGrow(group) && group.sum() < PAGE_RATIOS.start

    /**
     * The height ratio an image has to stay below to be a strip of the page starting with [head]:
     * a wide sliver after a portrait image, any landscape image after a landscape one.
     */
    fun maxStripRatio(head: Float): Float = if (head > 1f) MAX_SLIVER_RATIO else 1f

    /**
     * Whether an image with the ratio [next] belongs to the page consisting of [group].
     *
     * @param seam compares the edges between the last image of the group and the next one. Only
     *        called if the sizes allow the images to belong together, as it has to decode them.
     */
    fun accepts(group: List<Float>, next: Float, seam: () -> Seam): Boolean {
        if (!canGrow(group)) return false
        val head = group.first()
        if (next >= maxStripRatio(head)) return false

        val total = group.sum() + next
        val isTaller = next > head * SIZE_TOLERANCE
        val sizesFit = if (group.size == 1) {
            // A strip followed by a taller one is usually the remainder of the previous page
            // followed by the start of the next one, unless they add up to a regular page.
            total <= MAX_PAIR_RATIO && (!isTaller || total in PAGE_RATIOS)
        } else {
            if (total > MAX_GROUP_RATIO) return false
            // A strip shorter than the ones before it is the remainder at the end of the page
            val hasRemainder = group.last() * SIZE_TOLERANCE < head
            !hasRemainder && !isTaller
        }

        return when (seam()) {
            Seam.CONTINUOUS -> true
            Seam.BROKEN -> false
            Seam.UNKNOWN -> sizesFit
        }
    }

    /**
     * Compares the pixel rows on both sides of a cut.
     *
     * @param above luminance (0..255) of the last rows of the upper image.
     * @param below luminance (0..255) of the first rows of the lower image.
     */
    fun compareEdges(above: List<IntArray>, below: List<IntArray>): Seam {
        val aboveProfiles = above.map(::profile)
        val belowProfiles = below.map(::profile)

        // Use the best match of all row combinations, as a horizontal line (such as a panel border)
        // right at the cut would make the two adjacent rows differ on a page that does continue.
        var best: Double? = null
        aboveProfiles.forEach { a ->
            belowProfiles.forEach { b ->
                correlation(a, b)?.let { best = max(best ?: -1.0, it) }
            }
        }

        val match = best ?: return Seam.UNKNOWN
        return when {
            match >= CONTINUOUS_CORRELATION -> Seam.CONTINUOUS
            match <= BROKEN_CORRELATION -> Seam.BROKEN
            else -> Seam.UNKNOWN
        }
    }

    /**
     * Averages a row into a fixed number of segments, which evens out screentones, compression
     * artifacts and small differences in width.
     */
    private fun profile(row: IntArray): DoubleArray {
        val segments = minOf(PROFILE_SEGMENTS, row.size)
        return DoubleArray(segments) { i ->
            val start = i * row.size / segments
            val end = (i + 1) * row.size / segments
            var sum = 0L
            for (x in start until end) sum += row[x]
            sum.toDouble() / (end - start)
        }
    }

    /**
     * Pearson correlation of two profiles, or null if either is (nearly) blank.
     */
    private fun correlation(a: DoubleArray, b: DoubleArray): Double? {
        if (a.isEmpty() || a.size != b.size) return null
        val meanA = a.average()
        val meanB = b.average()
        var covariance = 0.0
        var varianceA = 0.0
        var varianceB = 0.0
        for (i in a.indices) {
            val deltaA = a[i] - meanA
            val deltaB = b[i] - meanB
            covariance += deltaA * deltaB
            varianceA += deltaA * deltaA
            varianceB += deltaB * deltaB
        }
        val minVariance = MIN_DEVIATION * MIN_DEVIATION * a.size
        if (varianceA < minVariance || varianceB < minVariance) return null
        return covariance / sqrt(varianceA * varianceB)
    }

    /** Height ratios of a regular manga page. */
    private val PAGE_RATIOS = 1.3f..1.6f
    private const val MAX_GROUP_RATIO = 1.6f
    private const val MAX_PAIR_RATIO = 1.75f
    private const val MAX_SLIVER_RATIO = 1f / 1.5f

    private const val SIZE_TOLERANCE = 1.05f

    private const val PROFILE_SEGMENTS = 96
    private const val MIN_DEVIATION = 12.0
    private const val CONTINUOUS_CORRELATION = 0.8
    private const val BROKEN_CORRELATION = 0.5
}

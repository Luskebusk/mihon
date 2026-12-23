package tachiyomi.core.common.util.system

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import tachiyomi.core.common.util.system.SplitPageDetector.Seam
import kotlin.random.Random

class SplitPageDetectorTest {

    private fun accepts(vararg ratios: Float, seam: Seam = Seam.UNKNOWN): Boolean {
        return SplitPageDetector.accepts(ratios.dropLast(1), ratios.last()) { seam }
    }

    @Test
    fun `accepts a sliver after a portrait page`() {
        assertTrue(accepts(1.15f, 0.27f))
        assertFalse(accepts(1.15f, 0.7f))
    }

    @Test
    fun `accepts all strips of a page cut at a fixed height`() {
        assertTrue(accepts(0.576f, 0.577f))
        assertTrue(accepts(0.576f, 0.577f, 0.267f))
        assertTrue(accepts(0.355f, 0.355f, 0.355f, 0.355f))
    }

    @Test
    fun `stops at the end of a page even if the cut is blank`() {
        assertFalse(accepts(0.576f, 0.577f, 0.267f, 0.576f))
        assertFalse(accepts(0.267f, 0.576f))
        assertFalse(accepts(0.355f, 0.355f, 0.355f, 0.355f, 0.355f))
        assertFalse(accepts(0.5f, 0.3f, 0.5f))
    }

    @Test
    fun `accepts a taller second strip if they add up to a page`() {
        assertTrue(accepts(0.5f, 0.92f))
    }

    @Test
    fun `artwork at the cut overrides sizes`() {
        assertFalse(accepts(0.7f, 0.7f, seam = Seam.BROKEN))
        assertTrue(accepts(0.267f, 0.576f, seam = Seam.CONTINUOUS))
        assertTrue(accepts(0.5f, 0.3f, 0.6f, seam = Seam.CONTINUOUS))
    }

    @Test
    fun `does not compare artwork if sizes rule a merge out`() {
        val fail = { error("Should not be called") }
        assertFalse(SplitPageDetector.accepts(listOf(1.42f), 1.42f, fail))
        assertFalse(SplitPageDetector.accepts(listOf(1f), 0.3f, fail))
        assertFalse(SplitPageDetector.accepts(listOf(0.7f, 0.7f), 0.7f, fail))
    }

    @Test
    fun `compares edges`() {
        val random = Random(1)
        fun artwork() = List(24) { random.nextInt(256) }
        fun row(art: List<Int>, width: Int = 960) =
            IntArray(width) { (art[it * art.size / width] + random.nextInt(-10, 11)).coerceIn(0, 255) }

        val art = artwork()
        val other = artwork()
        val blank = IntArray(960) { 255 }
        val line = IntArray(960) { 0 }

        assertEquals(Seam.CONTINUOUS, SplitPageDetector.compareEdges(List(4) { row(art) }, List(4) { row(art) }))
        assertEquals(Seam.CONTINUOUS, SplitPageDetector.compareEdges(List(4) { row(art) }, List(4) { row(art, 940) }))
        assertEquals(Seam.BROKEN, SplitPageDetector.compareEdges(List(4) { row(art) }, List(4) { row(other) }))
        assertEquals(Seam.UNKNOWN, SplitPageDetector.compareEdges(List(4) { row(art) }, List(4) { blank }))
        // A panel border right at the cut
        assertEquals(
            Seam.CONTINUOUS,
            SplitPageDetector.compareEdges(List(4) { row(art) }, listOf(line, line, row(art), row(art))),
        )
    }
}

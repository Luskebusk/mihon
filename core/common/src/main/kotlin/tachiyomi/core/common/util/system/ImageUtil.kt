package tachiyomi.core.common.util.system

import android.content.Context
import android.content.res.Configuration
import android.content.res.Resources
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BitmapRegionDecoder
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.os.Build
import androidx.annotation.ColorInt
import androidx.core.graphics.alpha
import androidx.core.graphics.applyCanvas
import androidx.core.graphics.blue
import androidx.core.graphics.createBitmap
import androidx.core.graphics.drawable.toDrawable
import androidx.core.graphics.get
import androidx.core.graphics.green
import androidx.core.graphics.red
import ca.mpreg.imagedecoder.ImageDecoder
import com.hippo.unifile.UniFile
import logcat.LogPriority
import okio.Buffer
import okio.BufferedSource
import java.io.InputStream
import java.util.Locale
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

object ImageUtil {

    fun isImage(name: String?, openStream: (() -> InputStream)? = null): Boolean {
        if (name == null) return false

        val extension = name.substringAfterLast('.')
        return ImageType.entries.any { it.extension == extension } || openStream?.let { findImageType(it) } != null
    }

    fun findImageType(openStream: () -> InputStream): ImageType? {
        return openStream().use { findImageType(it) }
    }

    fun findImageType(stream: InputStream): ImageType? {
        return try {
            val format = ImageDecoder.open(stream).use { dec -> dec.format }
            when (format) {
                ImageDecoder.Format.JPEG -> ImageType.JPEG
                ImageDecoder.Format.PNG -> ImageType.PNG
                ImageDecoder.Format.WEBP -> ImageType.WEBP
                ImageDecoder.Format.GIF -> ImageType.GIF
                ImageDecoder.Format.AVIF -> ImageType.AVIF
                ImageDecoder.Format.HEIF -> ImageType.HEIF
                ImageDecoder.Format.JXL -> ImageType.JXL
                ImageDecoder.Format.JP2 -> ImageType.JP2
                else -> null
            }
        } catch (e: Exception) {
            logcat(LogPriority.ERROR) { "findImageType: ${e.message}" }
            null
        }
    }

    fun getExtensionFromMimeType(mime: String?, openStream: () -> InputStream): String {
        val type = mime?.let { ImageType.entries.find { it.mime == mime } } ?: findImageType(openStream)
        return type?.extension ?: "jpg"
    }

    fun isAnimatedAndSupported(source: BufferedSource): Boolean {
        return try {
            val type = findImageType(source.peek().inputStream()) ?: return false
            when (type) {
                ImageType.GIF -> true
                ImageType.WEBP, ImageType.HEIF -> {
                    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) return false
                    ImageDecoder.open(source.peek().inputStream()).use { dec -> dec.pages > 1 }
                }

                else -> false
            }
        } catch (e: Exception) {
            logcat(LogPriority.ERROR) { "isAnimatedAndSupported: ${e.message}" }
            false
        }
    }

    enum class ImageType(val mime: String, val extension: String) {
        AVIF("image/avif", "avif"),
        GIF("image/gif", "gif"),
        HEIF("image/heif", "heif"),
        JPEG("image/jpeg", "jpg"),
        JXL("image/jxl", "jxl"),
        PNG("image/png", "png"),
        WEBP("image/webp", "webp"),
        JP2("image/jp2", "jp2"),
        JPX("image/jpx", "jpx"),
    }

    /**
     * Check whether the image is wide (which we consider a double-page spread).
     *
     * @return true if the width is greater than the height
     */
    fun isWideImage(imageSource: BufferedSource): Boolean {
        val options = extractImageOptions(imageSource)
        return options.outWidth > options.outHeight
    }

    /**
     * Extract the 'side' part from [BufferedSource] and return it as [BufferedSource].
     */
    fun splitInHalf(imageSource: BufferedSource, side: Side): BufferedSource {
        val imageBitmap = BitmapFactory.decodeStream(imageSource.inputStream())
        val height = imageBitmap.height
        val width = imageBitmap.width

        val singlePage = Rect(0, 0, width / 2, height)

        val half = createBitmap(width / 2, height)
        val part = when (side) {
            Side.RIGHT -> Rect(width - width / 2, 0, width, height)
            Side.LEFT -> Rect(0, 0, width / 2, height)
        }
        half.applyCanvas {
            drawBitmap(imageBitmap, part, singlePage, null)
        }
        val output = Buffer()
        half.compress(Bitmap.CompressFormat.JPEG, 100, output.outputStream())

        return output
    }

    fun rotateImage(imageSource: BufferedSource, degrees: Float): BufferedSource {
        val imageBitmap = BitmapFactory.decodeStream(imageSource.inputStream())
        val rotated = rotateBitMap(imageBitmap, degrees)

        val output = Buffer()
        rotated.compress(Bitmap.CompressFormat.JPEG, 100, output.outputStream())

        return output
    }

    private fun rotateBitMap(bitmap: Bitmap, degrees: Float): Bitmap {
        val matrix = Matrix().apply { postRotate(degrees) }
        return Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
    }

    /**
     * Split the image into left and right parts, then merge them into a new image.
     */
    fun splitAndMerge(imageSource: BufferedSource, upperSide: Side): BufferedSource {
        val imageBitmap = BitmapFactory.decodeStream(imageSource.inputStream())
        val height = imageBitmap.height
        val width = imageBitmap.width

        val result = createBitmap(width / 2, height * 2)
        result.applyCanvas {
            // right -> upper
            val rightPart = when (upperSide) {
                Side.RIGHT -> Rect(width - width / 2, 0, width, height)
                Side.LEFT -> Rect(0, 0, width / 2, height)
            }
            val upperPart = Rect(0, 0, width / 2, height)
            drawBitmap(imageBitmap, rightPart, upperPart, null)
            // left -> bottom
            val leftPart = when (upperSide) {
                Side.LEFT -> Rect(width - width / 2, 0, width, height)
                Side.RIGHT -> Rect(0, 0, width / 2, height)
            }
            val bottomPart = Rect(0, height, width / 2, height * 2)
            drawBitmap(imageBitmap, leftPart, bottomPart, null)
        }

        val output = Buffer()
        result.compress(Bitmap.CompressFormat.JPEG, 100, output.outputStream())
        return output
    }

    enum class Side {
        RIGHT,
        LEFT,
    }

    /**
     * Get the dimensions of an image without fully decoding it.
     *
     * @return Pair of (width, height), or null if dimensions could not be determined.
     */
    fun getImageDimensions(imageSource: BufferedSource): Pair<Int, Int>? {
        val options = extractImageOptions(imageSource)
        if (options.outWidth <= 0 || options.outHeight <= 0) return null
        return options.outWidth to options.outHeight
    }

    /**
     * Get the bounding rectangle of non-black content in the image, ignoring black padding.
     * Used to determine the effective content dimensions when pages have large black borders.
     *
     * @param imageSource The image source to analyze (not consumed — uses peek()).
     * @param threshold Pixels with all RGB components below this value are considered black.
     * @return Rect representing the content bounding box in original image coordinates,
     *         or null if the image cannot be decoded.
     */
    fun getContentBounds(imageSource: BufferedSource, threshold: Int = 40): Rect? {
        // Only row brightness matters here, so decode a heavily downsampled, low-depth bitmap.
        val sampleSize = 8
        val options = BitmapFactory.Options().apply {
            inSampleSize = sampleSize
            inPreferredConfig = Bitmap.Config.RGB_565
        }
        val bitmap = BitmapFactory.decodeStream(imageSource.peek().inputStream(), null, options) ?: return null
        val width = bitmap.width
        val height = bitmap.height

        var top = 0
        var bottom = height - 1
        val rowPixels = IntArray(width)

        // Scan from top to find first non-black row; read entire rows with getPixels() for efficiency,
        // then sample every 2nd pixel within the row.
        outer@ for (y in 0 until height) {
            bitmap.getPixels(rowPixels, 0, width, 0, y, width, 1)
            for (x in rowPixels.indices step 2) {
                val pixel = rowPixels[x]
                if (Color.red(pixel) > threshold || Color.green(pixel) > threshold || Color.blue(pixel) > threshold) {
                    top = y
                    break@outer
                }
            }
        }

        // Scan from bottom to find last non-black row.
        outer@ for (y in height - 1 downTo top) {
            bitmap.getPixels(rowPixels, 0, width, 0, y, width, 1)
            for (x in rowPixels.indices step 2) {
                val pixel = rowPixels[x]
                if (Color.red(pixel) > threshold || Color.green(pixel) > threshold || Color.blue(pixel) > threshold) {
                    bottom = y
                    break@outer
                }
            }
        }

        bitmap.recycle()
        // Scale coordinates back to original image space and use bottom + 1 so that
        // Rect.height() = (bottom - top + 1) rows (inclusive range).
        return Rect(0, top * sampleSize, width * sampleSize, (bottom + 1) * sampleSize)
    }

    /**
     * Whether more strips could follow the images in [group], going by their sizes.
     *
     * @return null if an image could not be read.
     */
    fun canSplitPageGrow(group: List<BufferedSource>): Boolean? {
        return SplitPageDetector.canGrow(splitPageRatios(group) ?: return null)
    }

    /**
     * Whether the images in [group] are likely only a part of a page, going by their sizes.
     *
     * @return null if an image could not be read.
     */
    fun looksLikePartialPage(group: List<BufferedSource>): Boolean? {
        return SplitPageDetector.looksIncomplete(splitPageRatios(group) ?: return null)
    }

    /**
     * Determines whether [next] continues the page that was split into the images in [group] (the
     * "Merge split pages" feature). See [SplitPageDetector] for the rules.
     *
     * Only reads image headers unless the sizes allow the images to belong together, so it is
     * cheap to call for regular pages even with streaming sources.
     *
     * @return null if an image could not be read.
     */
    fun continuesSplitPage(group: List<BufferedSource>, next: BufferedSource): Boolean? {
        val (width, _) = getImageDimensions(group.first()) ?: return null
        val (nextWidth, nextHeight) = getImageDimensions(next) ?: return null

        // Widths must be approximately equal (within 10%). Checked first because it only needs
        // the image headers, which rules out most images before any pixel data is decoded.
        if (width.toFloat() / nextWidth !in 0.9f..1.1f) return false

        val ratios = splitPageRatios(group) ?: return null
        if (!SplitPageDetector.canGrow(ratios)) return false

        // Animated images can't be stitched without losing their animation.
        if (isAnimatedAndSupported(next) || group.any(::isAnimatedAndSupported)) return false

        val nextRatio = stripRatio(next, nextWidth, nextHeight, SplitPageDetector.maxStripRatio(ratios.first()))
        return SplitPageDetector.accepts(ratios, nextRatio) {
            val above = getEdgeRows(group.last(), bottom = true)
            val below = getEdgeRows(next, bottom = false)
            if (above != null && below != null) {
                SplitPageDetector.compareEdges(above, below)
            } else {
                SplitPageDetector.Seam.UNKNOWN
            }
        }
    }

    private fun splitPageRatios(group: List<BufferedSource>): List<Float>? {
        val ratios = mutableListOf<Float>()
        group.forEach { source ->
            val (width, height) = getImageDimensions(source) ?: return null
            ratios += if (ratios.isEmpty()) {
                height.toFloat() / width
            } else {
                stripRatio(source, width, height, SplitPageDetector.maxStripRatio(ratios.first()))
            }
        }
        return ratios
    }

    /**
     * Height to width ratio of a strip. If it is too tall for one, large black padding is ignored.
     */
    private fun stripRatio(source: BufferedSource, width: Int, height: Int, maxRatio: Float): Float {
        val ratio = height.toFloat() / width
        if (ratio < maxRatio) return ratio
        val contentHeight = getContentBounds(source)?.height() ?: 0
        return if (contentHeight > 0) contentHeight.toFloat() / width else ratio
    }

    /**
     * Reads the luminance of the first or last few pixel rows of an image.
     *
     * @return null if the image format doesn't support decoding a part of it.
     */
    private fun getEdgeRows(imageSource: BufferedSource, bottom: Boolean, rows: Int = 4): List<IntArray>? {
        return try {
            val decoder = getBitmapRegionDecoder(imageSource.peek().inputStream()) ?: return null
            try {
                val width = decoder.width
                val height = decoder.height
                val count = min(rows, height)
                val top = if (bottom) height - count else 0
                val bitmap = decoder.decodeRegion(Rect(0, top, width, top + count), null) ?: return null
                val pixels = IntArray(width * count)
                bitmap.getPixels(pixels, 0, width, 0, 0, width, count)
                bitmap.recycle()
                List(count) { y ->
                    IntArray(width) { x ->
                        val pixel = pixels[y * width + x]
                        (Color.red(pixel) * 299 + Color.green(pixel) * 587 + Color.blue(pixel) * 114) / 1000
                    }
                }
            } finally {
                decoder.recycle()
            }
        } catch (e: Exception) {
            logcat(LogPriority.WARN, e) { "Failed to read image edge" }
            null
        }
    }

    /**
     * Merge images vertically, in the given order from top to bottom.
     * Used to stitch split manga pages back together.
     *
     * Images are scaled to the first one's width when they differ slightly, so the stitched page
     * has no empty gap along one edge.
     *
     * @return the stitched image, or null if an image could not be decoded or there isn't
     *         enough memory, in which case the caller should show the pages unmerged.
     */
    fun mergeVertically(sources: List<BufferedSource>): Buffer? {
        val bitmaps = mutableListOf<Bitmap>()
        return try {
            sources.forEach { source ->
                bitmaps += BitmapFactory.decodeStream(source.inputStream()) ?: return null
            }
            val strips = bitmaps.toList()

            val width = strips.first().width
            val heights = strips.map {
                if (it.width == width) {
                    it.height
                } else {
                    (it.height.toLong() * width / it.width).toInt().coerceAtLeast(1)
                }
            }

            val merged = createBitmap(width, heights.sum())
            bitmaps += merged
            merged.applyCanvas {
                var top = 0
                strips.forEachIndexed { index, strip ->
                    val bottom = top + heights[index]
                    if (strip.width == width) {
                        drawBitmap(strip, 0f, top.toFloat(), null)
                    } else {
                        drawBitmap(strip, null, Rect(0, top, width, bottom), Paint(Paint.FILTER_BITMAP_FLAG))
                    }
                    top = bottom
                }
            }

            val output = Buffer()
            if (merged.compress(Bitmap.CompressFormat.JPEG, 90, output.outputStream())) output else null
        } catch (e: OutOfMemoryError) {
            logcat(LogPriority.WARN) { "Not enough memory to merge split pages" }
            null
        } catch (e: Exception) {
            logcat(LogPriority.ERROR, e) { "Failed to merge split pages" }
            null
        } finally {
            bitmaps.forEach { it.recycle() }
        }
    }

    /**
     * Algorithm for determining what background to accompany a comic/manga page
     */
    fun chooseBackground(context: Context, imageStream: InputStream): Drawable {
        val image = try {
            ImageDecoder.open(imageStream).use { it.decodeNext() to it.isHdr }.let { (res, hdr) ->
                res.use {
                    val config = if (hdr) Bitmap.Config.RGBA_F16 else Bitmap.Config.ARGB_8888
                    createBitmap(res.width, res.height, config).also { bitmap ->
                        res.image.rewind()
                        bitmap.copyPixelsFromBuffer(res.image)
                    }
                }
            }
        } catch (e: Exception) {
            logcat(LogPriority.ERROR) { "chooseBackground: ${e.message}" }
            null
        }

        if (image == null) return Color.WHITE.toDrawable()
        return try {
            chooseBackground(context, image)
        } finally {
            image.recycle()
        }
    }

    private fun chooseBackground(context: Context, image: Bitmap): Drawable {
        val whiteColor = Color.WHITE
        if (image.width < 50 || image.height < 50) {
            return whiteColor.toDrawable()
        }

        val top = 5
        val bot = image.height - 5
        val left = (image.width * 0.0275).toInt()
        val right = image.width - left
        val midX = image.width / 2
        val midY = image.height / 2
        val offsetX = (image.width * 0.01).toInt()
        val leftOffsetX = left - offsetX
        val rightOffsetX = right + offsetX

        val topLeftPixel = image[left, top]
        val topRightPixel = image[right, top]
        val midLeftPixel = image[left, midY]
        val midRightPixel = image[right, midY]
        val topCenterPixel = image[midX, top]
        val botLeftPixel = image[left, bot]
        val bottomCenterPixel = image[midX, bot]
        val botRightPixel = image[right, bot]

        val topLeftIsDark = topLeftPixel.isDark()
        val topRightIsDark = topRightPixel.isDark()
        val midLeftIsDark = midLeftPixel.isDark()
        val midRightIsDark = midRightPixel.isDark()
        val topMidIsDark = topCenterPixel.isDark()
        val botLeftIsDark = botLeftPixel.isDark()
        val botRightIsDark = botRightPixel.isDark()

        var darkBG =
            (topLeftIsDark && (botLeftIsDark || botRightIsDark || topRightIsDark || midLeftIsDark || topMidIsDark)) ||
                (topRightIsDark && (botRightIsDark || botLeftIsDark || midRightIsDark || topMidIsDark))

        val topAndBotPixels =
            listOf(topLeftPixel, topCenterPixel, topRightPixel, botRightPixel, bottomCenterPixel, botLeftPixel)
        val isNotWhiteAndCloseTo = topAndBotPixels.mapIndexed { index, color ->
            val other = topAndBotPixels[(index + 1) % topAndBotPixels.size]
            !color.isWhite() && color.isCloseTo(other)
        }
        if (isNotWhiteAndCloseTo.all { it }) {
            return topLeftPixel.toDrawable()
        }

        val cornerPixels = listOf(topLeftPixel, topRightPixel, botLeftPixel, botRightPixel)
        val numberOfWhiteCorners = cornerPixels.map { cornerPixel -> cornerPixel.isWhite() }
            .filter { it }
            .size
        if (numberOfWhiteCorners > 2) {
            darkBG = false
        }

        var blackColor = when {
            topLeftIsDark -> topLeftPixel
            topRightIsDark -> topRightPixel
            botLeftIsDark -> botLeftPixel
            botRightIsDark -> botRightPixel
            else -> whiteColor
        }

        var overallWhitePixels = 0
        var overallBlackPixels = 0
        var topBlackStreak = 0
        var topWhiteStreak = 0
        var botBlackStreak = 0
        var botWhiteStreak = 0
        outer@ for (x in intArrayOf(left, right, leftOffsetX, rightOffsetX)) {
            var whitePixelsStreak = 0
            var whitePixels = 0
            var blackPixelsStreak = 0
            var blackPixels = 0
            var blackStreak = false
            var whiteStreak = false
            val notOffset = x == left || x == right
            inner@ for ((index, y) in (0..<image.height step image.height / 25).withIndex()) {
                val pixel = image[x, y]
                val pixelOff = image[x + (if (x < image.width / 2) -offsetX else offsetX), y]
                if (pixel.isWhite()) {
                    whitePixelsStreak++
                    whitePixels++
                    if (notOffset) {
                        overallWhitePixels++
                    }
                    if (whitePixelsStreak > 14) {
                        whiteStreak = true
                    }
                    if (whitePixelsStreak > 6 && whitePixelsStreak >= index - 1) {
                        topWhiteStreak = whitePixelsStreak
                    }
                } else {
                    whitePixelsStreak = 0
                    if (pixel.isDark() && pixelOff.isDark()) {
                        blackPixels++
                        if (notOffset) {
                            overallBlackPixels++
                        }
                        blackPixelsStreak++
                        if (blackPixelsStreak >= 14) {
                            blackStreak = true
                        }
                        continue@inner
                    }
                }
                if (blackPixelsStreak > 6 && blackPixelsStreak >= index - 1) {
                    topBlackStreak = blackPixelsStreak
                }
                blackPixelsStreak = 0
            }
            if (blackPixelsStreak > 6) {
                botBlackStreak = blackPixelsStreak
            } else if (whitePixelsStreak > 6) {
                botWhiteStreak = whitePixelsStreak
            }
            when {
                blackPixels > 22 -> {
                    if (x == right || x == rightOffsetX) {
                        blackColor = when {
                            topRightIsDark -> topRightPixel
                            botRightIsDark -> botRightPixel
                            else -> blackColor
                        }
                    }
                    darkBG = true
                    overallWhitePixels = 0
                    break@outer
                }
                blackStreak -> {
                    darkBG = true
                    if (x == right || x == rightOffsetX) {
                        blackColor = when {
                            topRightIsDark -> topRightPixel
                            botRightIsDark -> botRightPixel
                            else -> blackColor
                        }
                    }
                    if (blackPixels > 18) {
                        overallWhitePixels = 0
                        break@outer
                    }
                }
                whiteStreak || whitePixels > 22 -> darkBG = false
            }
        }

        val topIsBlackStreak = topBlackStreak > topWhiteStreak
        val bottomIsBlackStreak = botBlackStreak > botWhiteStreak
        if (overallWhitePixels > 9 && overallWhitePixels > overallBlackPixels) {
            darkBG = false
        }
        if (topIsBlackStreak && bottomIsBlackStreak) {
            darkBG = true
        }

        val isLandscape = context.resources.configuration?.orientation == Configuration.ORIENTATION_LANDSCAPE
        if (isLandscape) {
            return when {
                darkBG -> blackColor.toDrawable()
                else -> whiteColor.toDrawable()
            }
        }

        val botCornersIsWhite = botLeftPixel.isWhite() && botRightPixel.isWhite()
        val topCornersIsWhite = topLeftPixel.isWhite() && topRightPixel.isWhite()

        val topCornersIsDark = topLeftIsDark && topRightIsDark
        val botCornersIsDark = botLeftIsDark && botRightIsDark

        val topOffsetCornersIsDark = image[leftOffsetX, top].isDark() && image[rightOffsetX, top].isDark()
        val botOffsetCornersIsDark = image[leftOffsetX, bot].isDark() && image[rightOffsetX, bot].isDark()

        val gradient = when {
            darkBG && botCornersIsWhite -> {
                intArrayOf(blackColor, blackColor, whiteColor, whiteColor)
            }
            darkBG && topCornersIsWhite -> {
                intArrayOf(whiteColor, whiteColor, blackColor, blackColor)
            }
            darkBG -> {
                return blackColor.toDrawable()
            }
            topIsBlackStreak ||
                (
                    topCornersIsDark &&
                        topOffsetCornersIsDark &&
                        (topMidIsDark || overallBlackPixels > 9)
                    ) -> {
                intArrayOf(blackColor, blackColor, whiteColor, whiteColor)
            }
            bottomIsBlackStreak ||
                (
                    botCornersIsDark &&
                        botOffsetCornersIsDark &&
                        (bottomCenterPixel.isDark() || overallBlackPixels > 9)
                    ) -> {
                intArrayOf(whiteColor, whiteColor, blackColor, blackColor)
            }
            else -> {
                return whiteColor.toDrawable()
            }
        }

        return GradientDrawable(
            GradientDrawable.Orientation.TOP_BOTTOM,
            gradient,
        )
    }

    private fun @receiver:ColorInt Int.isDark(): Boolean =
        red < 40 && blue < 40 && green < 40 && alpha > 200

    private fun @receiver:ColorInt Int.isCloseTo(other: Int): Boolean =
        abs(red - other.red) < 30 && abs(green - other.green) < 30 && abs(blue - other.blue) < 30

    private fun @receiver:ColorInt Int.isWhite(): Boolean =
        red + blue + green > 740

    /**
     * Used to check an image's dimensions without loading it in the memory.
     */
    private fun extractImageOptions(imageSource: BufferedSource): BitmapFactory.Options {
        val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeStream(imageSource.peek().inputStream(), null, options)
        return options
    }

    private fun getBitmapRegionDecoder(imageStream: InputStream): BitmapRegionDecoder? {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            BitmapRegionDecoder.newInstance(imageStream)
        } else {
            @Suppress("DEPRECATION")
            BitmapRegionDecoder.newInstance(imageStream, false)
        }
    }
}

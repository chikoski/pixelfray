package info.chikoski.pixelfray

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Normalized coordinates in `[0.0, 1.0]` within the processed upright camera frame.
 */
data class NormalizedPoint(
    val x: Float,
    val y: Float,
)

/**
 * Latest surface and frame dimensions recorded when [PreviewRenderer] draws a frame.
 */
data class PreviewViewportMetrics(
    val surfaceWidth: Int,
    val surfaceHeight: Int,
    val frameWidth: Int,
    val frameHeight: Int,
)

/**
 * Visible sub-rectangle of the processed camera frame inside the center-cropped preview surface,
 * expressed in normalized `[0.0, 1.0]` frame coordinates.
 */
data class NormalizedViewportRect(
    val left: Float,
    val top: Float,
    val right: Float,
    val bottom: Float,
) {
    fun contains(point: NormalizedPoint): Boolean =
        point.x in left..right && point.y in top..bottom
}

enum class ObjectSelectionPhase {
    INACTIVE,
    PENDING,
    TRACKING,
}

/**
 * Metadata identifying the camera stream geometry that produced a frame or mask.
 */
data class FrameSourceTag(
    val lensFacing: Int,
    val width: Int,
    val height: Int,
) {
    fun isCompatibleWith(other: FrameSourceTag): Boolean {
        if (lensFacing != other.lensFacing) return false
        if (width <= 0 || height <= 0 || other.width <= 0 || other.height <= 0) return false
        val aspectA = width.toFloat() / height.toFloat()
        val aspectB = other.width.toFloat() / other.height.toFloat()
        return abs(aspectA - aspectB) <= ASPECT_TOLERANCE
    }

    companion object {
        private const val ASPECT_TOLERANCE = 0.05f
    }
}

/**
 * Pure-Kotlin coordinate converter matching [PreviewRenderer]'s center-crop scaling.
 */
object PreviewCoordinateMapper {
    private data class CenterCropLayout(
        val left: Int,
        val top: Int,
        val dstWidth: Int,
        val dstHeight: Int,
    )

    private fun computeLayout(metrics: PreviewViewportMetrics): CenterCropLayout? {
        if (
            metrics.surfaceWidth <= 0 ||
            metrics.surfaceHeight <= 0 ||
            metrics.frameWidth <= 0 ||
            metrics.frameHeight <= 0
        ) {
            return null
        }
        val scale = max(
            metrics.surfaceWidth / metrics.frameWidth.toFloat(),
            metrics.surfaceHeight / metrics.frameHeight.toFloat(),
        )
        val dstWidth = (metrics.frameWidth * scale).roundToInt()
        val dstHeight = (metrics.frameHeight * scale).roundToInt()
        if (dstWidth <= 0 || dstHeight <= 0) return null
        val left = (metrics.surfaceWidth - dstWidth) / 2
        val top = (metrics.surfaceHeight - dstHeight) / 2
        return CenterCropLayout(left, top, dstWidth, dstHeight)
    }

    fun computeVisibleFrameRect(metrics: PreviewViewportMetrics): NormalizedViewportRect? {
        val layout = computeLayout(metrics) ?: return null
        val left = ((0f - layout.left) / layout.dstWidth.toFloat()).coerceIn(0f, 1f)
        val top = ((0f - layout.top) / layout.dstHeight.toFloat()).coerceIn(0f, 1f)
        val right = ((metrics.surfaceWidth - layout.left) / layout.dstWidth.toFloat()).coerceIn(0f, 1f)
        val bottom = ((metrics.surfaceHeight - layout.top) / layout.dstHeight.toFloat()).coerceIn(0f, 1f)
        if (right <= left || bottom <= top) return null
        return NormalizedViewportRect(left, top, right, bottom)
    }

    fun viewTapToNormalizedFrame(
        tapX: Float,
        tapY: Float,
        viewWidth: Float,
        viewHeight: Float,
        metrics: PreviewViewportMetrics,
    ): NormalizedPoint? {
        if (!tapX.isFinite() || !tapY.isFinite() || viewWidth <= 0f || viewHeight <= 0f) {
            return null
        }
        if (tapX < 0f || tapX > viewWidth || tapY < 0f || tapY > viewHeight) {
            return null
        }
        val layout = computeLayout(metrics) ?: return null
        val surfaceX = tapX * (metrics.surfaceWidth.toFloat() / viewWidth)
        val surfaceY = tapY * (metrics.surfaceHeight.toFloat() / viewHeight)
        val normX = ((surfaceX - layout.left) / layout.dstWidth.toFloat()).coerceIn(0f, 1f)
        val normY = ((surfaceY - layout.top) / layout.dstHeight.toFloat()).coerceIn(0f, 1f)
        return NormalizedPoint(normX, normY)
    }
}

/**
 * Encodes normalized ROI points into the alpha channel of an RGBA frame for `magic_touch.tflite`.
 * RGB channels are preserved verbatim; alpha is cleared to 0 everywhere except filled discs (`255`)
 * around each prompt point.
 */
object RoiAlphaEncoder {
    private const val DEFAULT_RADIUS_FRACTION = 0.02f

    fun encodePointsIntoRgbaAlpha(
        sourceRgba: ByteArray,
        destRgba: ByteArray,
        width: Int,
        height: Int,
        points: List<NormalizedPoint>,
        radiusFraction: Float = DEFAULT_RADIUS_FRACTION,
    ) {
        require(width > 0 && height > 0) { "Invalid frame dimensions ${width}x$height" }
        val expectedBytesLong = width.toLong() * height.toLong() * 4L
        require(expectedBytesLong <= Int.MAX_VALUE.toLong()) {
            "Frame dimensions overflow Int: ${width}x$height"
        }
        val expectedBytes = expectedBytesLong.toInt()
        require(sourceRgba.size == expectedBytes) {
            "Expected $expectedBytes source RGBA bytes, got ${sourceRgba.size}"
        }
        require(destRgba.size == expectedBytes) {
            "Expected $expectedBytes destination RGBA bytes, got ${destRgba.size}"
        }

        System.arraycopy(sourceRgba, 0, destRgba, 0, expectedBytes)
        for (i in 3 until expectedBytes step 4) {
            destRgba[i] = 0
        }
        if (points.isEmpty()) return

        val radius = maxOf(3, (min(width, height) * radiusFraction).roundToInt())
        val radiusSq = radius * radius
        for (point in points) {
            val cx = (point.x.coerceIn(0f, 1f) * (width - 1)).roundToInt()
            val cy = (point.y.coerceIn(0f, 1f) * (height - 1)).roundToInt()
            val minY = max(0, cy - radius)
            val maxY = min(height - 1, cy + radius)
            val minX = max(0, cx - radius)
            val maxX = min(width - 1, cx + radius)
            for (y in minY..maxY) {
                val dy = y - cy
                val rowBase = y * width
                for (x in minX..maxX) {
                    val dx = x - cx
                    if (dx * dx + dy * dy <= radiusSq) {
                        destRgba[(rowBase + x) * 4 + 3] = 0xFF.toByte()
                    }
                }
            }
        }
    }
}

/**
 * Pure-Kotlin prompt extraction, mask continuity scoring, and lightweight block-matching motion
 * compensation for frame-to-frame object tracking.
 */
object MaskPromptTracker {
    const val OBJECT_MIN_COVERAGE_PER_MILLE = 2
    const val OBJECT_CONFIDENCE_THRESHOLD = 128
    const val MAX_LOST_STREAK = 3
    const val MIN_IOU_CONTINUITY = 0.05f

    private const val MAX_ANALYSIS_GRID = 128
    private const val MOTION_PATCH_RADIUS = 5
    private const val MOTION_SEARCH_RADIUS = 8
    private const val MOTION_SEARCH_STEP = 2
    private const val MIN_PATCH_CONTRAST = 16

    fun hasObjectSubject(
        mask: ForegroundMask,
        minCoveragePerMille: Int = OBJECT_MIN_COVERAGE_PER_MILLE,
    ): Boolean = FrameMaskCompositor.computeHasForegroundSubject(
        weights = mask.weights,
        minCoveragePerMille = minCoveragePerMille,
    )

    fun findInteriorPromptPoints(
        mask: ForegroundMask,
        visibleViewport: NormalizedViewportRect? = null,
        maxPoints: Int = 3,
        threshold: Int = OBJECT_CONFIDENCE_THRESHOLD,
    ): List<NormalizedPoint> {
        if (maxPoints <= 0) return emptyList()
        val gw = min(mask.width, MAX_ANALYSIS_GRID)
        val gh = min(mask.height, MAX_ANALYSIS_GRID)
        if (gw <= 0 || gh <= 0) return emptyList()

        val count = gw * gh
        val dist = IntArray(count)
        var anyForeground = false
        for (gy in 0 until gh) {
            val normY = (gy + 0.5f) / gh.toFloat()
            val my = ((gy.toLong() * mask.height) / gh).toInt()
            val maskRow = my * mask.width
            for (gx in 0 until gw) {
                val normX = (gx + 0.5f) / gw.toFloat()
                val inViewport = visibleViewport == null || visibleViewport.contains(NormalizedPoint(normX, normY))
                if (!inViewport) continue
                val mx = ((gx.toLong() * mask.width) / gw).toInt()
                val weight = mask.weights[maskRow + mx].toInt() and 0xFF
                if (weight >= threshold) {
                    dist[gy * gw + gx] = Int.MAX_VALUE / 2
                    anyForeground = true
                }
            }
        }
        if (!anyForeground) return emptyList()

        // Two-pass L1 distance transform so the deepest interior point stays inside concave shapes.
        for (gy in 0 until gh) {
            val row = gy * gw
            for (gx in 0 until gw) {
                val idx = row + gx
                if (dist[idx] == 0) continue
                var d = if (gx == 0 || gy == 0 || gx == gw - 1 || gy == gh - 1) 1 else dist[idx]
                if (gx > 0) d = min(d, dist[idx - 1] + 1)
                if (gy > 0) d = min(d, dist[idx - gw] + 1)
                dist[idx] = d
            }
        }
        var maxDist = 0
        for (gy in gh - 1 downTo 0) {
            val row = gy * gw
            for (gx in gw - 1 downTo 0) {
                val idx = row + gx
                if (dist[idx] == 0) continue
                var d = dist[idx]
                if (gx + 1 < gw) d = min(d, dist[idx + 1] + 1)
                if (gy + 1 < gh) d = min(d, dist[idx + gw] + 1)
                dist[idx] = d
                if (d > maxDist) maxDist = d
            }
        }
        if (maxDist <= 0) return emptyList()

        val chosenIndices = ArrayList<Int>(maxPoints)
        var bestIdx = -1
        var bestVal = 0
        for (i in 0 until count) {
            if (dist[i] > bestVal) {
                bestVal = dist[i]
                bestIdx = i
            }
        }
        if (bestIdx < 0) return emptyList()
        chosenIndices.add(bestIdx)

        val minInteriorThreshold = max(1, maxDist / 2)
        val minSepSq = max(4, (max(gw, gh) / 10).let { it * it })
        while (chosenIndices.size < maxPoints) {
            var nextIdx = -1
            var nextScore = 0L
            for (gy in 0 until gh) {
                for (gx in 0 until gw) {
                    val idx = gy * gw + gx
                    val d = dist[idx]
                    if (d < minInteriorThreshold) continue
                    var minSqToChosen = Int.MAX_VALUE
                    for (c in chosenIndices) {
                        val cx = c % gw
                        val cy = c / gw
                        val dx = gx - cx
                        val dy = gy - cy
                        val sq = dx * dx + dy * dy
                        if (sq < minSqToChosen) minSqToChosen = sq
                    }
                    if (minSqToChosen < minSepSq) continue
                    val score = d.toLong() * minSqToChosen.toLong()
                    if (score > nextScore) {
                        nextScore = score
                        nextIdx = idx
                    }
                }
            }
            if (nextIdx < 0) break
            chosenIndices.add(nextIdx)
        }

        return chosenIndices.map { idx ->
            val gx = idx % gw
            val gy = idx / gw
            NormalizedPoint(
                x = ((gx + 0.5f) / gw.toFloat()).coerceIn(0f, 1f),
                y = ((gy + 0.5f) / gh.toFloat()).coerceIn(0f, 1f),
            )
        }
    }

    fun computeMaskIoU(
        prev: ForegroundMask,
        curr: ForegroundMask,
        threshold: Int = OBJECT_CONFIDENCE_THRESHOLD,
    ): Float {
        if (prev.width == curr.width && prev.height == curr.height) {
            var intersection = 0
            var union = 0
            val pWeights = prev.weights
            val cWeights = curr.weights
            for (i in pWeights.indices) {
                val pFg = (pWeights[i].toInt() and 0xFF) >= threshold
                val cFg = (cWeights[i].toInt() and 0xFF) >= threshold
                if (pFg && cFg) intersection++
                if (pFg || cFg) union++
            }
            return if (union == 0) 0f else intersection.toFloat() / union.toFloat()
        }

        val gw = min(max(prev.width, curr.width), MAX_ANALYSIS_GRID)
        val gh = min(max(prev.height, curr.height), MAX_ANALYSIS_GRID)
        var intersection = 0
        var union = 0
        for (gy in 0 until gh) {
            val py = ((gy.toLong() * prev.height) / gh).toInt() * prev.width
            val cy = ((gy.toLong() * curr.height) / gh).toInt() * curr.width
            for (gx in 0 until gw) {
                val px = ((gx.toLong() * prev.width) / gw).toInt()
                val cx = ((gx.toLong() * curr.width) / gw).toInt()
                val pFg = (prev.weights[py + px].toInt() and 0xFF) >= threshold
                val cFg = (curr.weights[cy + cx].toInt() and 0xFF) >= threshold
                if (pFg && cFg) intersection++
                if (pFg || cFg) union++
            }
        }
        return if (union == 0) 0f else intersection.toFloat() / union.toFloat()
    }

    fun estimatePromptShift(
        prevRgba: ByteArray,
        currRgba: ByteArray,
        width: Int,
        height: Int,
        point: NormalizedPoint,
    ): NormalizedPoint {
        val expectedBytesLong = width.toLong() * height.toLong() * 4L
        if (
            width <= 0 ||
            height <= 0 ||
            expectedBytesLong > Int.MAX_VALUE.toLong() ||
            prevRgba.size.toLong() != expectedBytesLong ||
            currRgba.size.toLong() != expectedBytesLong
        ) {
            return point
        }
        val cx = (point.x.coerceIn(0f, 1f) * (width - 1)).roundToInt()
        val cy = (point.y.coerceIn(0f, 1f) * (height - 1)).roundToInt()
        val r = MOTION_PATCH_RADIUS
        val s = MOTION_SEARCH_RADIUS
        if (cx - r - s < 0 || cx + r + s >= width || cy - r - s < 0 || cy + r + s >= height) {
            return point
        }

        var minLuma = 255
        var maxLuma = 0
        for (dy in -r..r) {
            val row = (cy + dy) * width
            for (dx in -r..r) {
                val luma = sampleLuma(prevRgba, (row + cx + dx) * 4)
                if (luma < minLuma) minLuma = luma
                if (luma > maxLuma) maxLuma = luma
            }
        }
        if (maxLuma - minLuma < MIN_PATCH_CONTRAST) {
            return point
        }

        val zeroSad = computePatchSad(prevRgba, currRgba, width, cx, cy, 0, 0, r)
        var bestSad = zeroSad
        var bestDx = 0
        var bestDy = 0
        for (oy in -s..s step MOTION_SEARCH_STEP) {
            for (ox in -s..s step MOTION_SEARCH_STEP) {
                if (ox == 0 && oy == 0) continue
                val sad = computePatchSad(prevRgba, currRgba, width, cx, cy, ox, oy, r)
                if (sad < bestSad) {
                    bestSad = sad
                    bestDx = ox
                    bestDy = oy
                }
            }
        }
        if (bestSad * 100L >= zeroSad * 85L) {
            return point
        }

        val shiftedX = (cx + bestDx).toFloat() / max(1, width - 1).toFloat()
        val shiftedY = (cy + bestDy).toFloat() / max(1, height - 1).toFloat()
        return NormalizedPoint(shiftedX.coerceIn(0f, 1f), shiftedY.coerceIn(0f, 1f))
    }

    private fun computePatchSad(
        prevRgba: ByteArray,
        currRgba: ByteArray,
        width: Int,
        cx: Int,
        cy: Int,
        ox: Int,
        oy: Int,
        radius: Int,
    ): Long {
        var sad = 0L
        for (dy in -radius..radius step 2) {
            val pRow = (cy + dy) * width
            val cRow = (cy + dy + oy) * width
            for (dx in -radius..radius step 2) {
                val pLuma = sampleLuma(prevRgba, (pRow + cx + dx) * 4)
                val cLuma = sampleLuma(currRgba, (cRow + cx + dx + ox) * 4)
                sad += abs(pLuma - cLuma)
            }
        }
        return sad
    }

    private fun sampleLuma(rgba: ByteArray, offset: Int): Int {
        val r = rgba[offset].toInt() and 0xFF
        val g = rgba[offset + 1].toInt() and 0xFF
        val b = rgba[offset + 2].toInt() and 0xFF
        return (r * 77 + g * 150 + b * 29) ushr 8
    }
}

sealed interface TapOutcome {
    data object Ignored : TapOutcome
    data object Unavailable : TapOutcome
    data class Selected(
        val generation: Long,
        val targetPass: EffectTargetPass,
        val phase: ObjectSelectionPhase,
    ) : TapOutcome
}

sealed interface FrameMaskResolution {
    data object DelegateToPerson : FrameMaskResolution
    data class UseMask(val mask: ForegroundMask) : FrameMaskResolution
}

data class InteractiveInferenceRequest(
    val generation: Long,
    val phase: ObjectSelectionPhase,
    val promptPoints: List<NormalizedPoint>,
    val sourceTag: FrameSourceTag,
)

sealed interface InferenceResultOutcome {
    data object IgnoredStale : InferenceResultOutcome
    data class EmptyInitialMask(val generation: Long) : InferenceResultOutcome
    data class TrackingLostAutoCleared(val generation: Long) : InferenceResultOutcome
    data class Updated(
        val generation: Long,
        val phase: ObjectSelectionPhase,
        val maskAccepted: Boolean,
    ) : InferenceResultOutcome
}

data class TouchSelectionSnapshot(
    val phase: ObjectSelectionPhase,
    val interactiveUnavailable: Boolean,
    val generation: Long,
)

/**
 * Thread-safe state machine coordinating touch-based foreground object selection, generation
 * fencing for asynchronous inference, source compatibility checks, and lost-target hysteresis.
 */
class TouchSelectionController(
    private val lostHysteresisFrames: Int = MaskPromptTracker.MAX_LOST_STREAK,
) {
    init {
        require(lostHysteresisFrames >= 1) {
            "lostHysteresisFrames must be >= 1, got $lostHysteresisFrames"
        }
    }

    private val lock = Any()
    private var generation: Long = 0L
    private var phase: ObjectSelectionPhase = ObjectSelectionPhase.INACTIVE
    private var promptPoints: List<NormalizedPoint> = emptyList()
    private var latestMask: ForegroundMask? = null
    private var latestMaskGeneration: Long = -1L
    private var latestMaskSource: FrameSourceTag? = null
    private var lostStreak: Int = 0
    private var interactiveUnavailable: Boolean = false

    fun snapshot(): TouchSelectionSnapshot = synchronized(lock) {
        TouchSelectionSnapshot(
            phase = phase,
            interactiveUnavailable = interactiveUnavailable,
            generation = generation,
        )
    }

    fun onPreviewTap(
        currentPass: EffectTargetPass,
        point: NormalizedPoint,
    ): TapOutcome = synchronized(lock) {
        if (currentPass == EffectTargetPass.NONE) {
            return TapOutcome.Ignored
        }
        if (interactiveUnavailable) {
            return TapOutcome.Unavailable
        }
        val nextPass = if (currentPass == EffectTargetPass.ALL) {
            EffectTargetPass.FOREGROUND
        } else {
            currentPass
        }
        generation++
        phase = ObjectSelectionPhase.PENDING
        promptPoints = listOf(NormalizedPoint(point.x.coerceIn(0f, 1f), point.y.coerceIn(0f, 1f)))
        latestMask = null
        latestMaskGeneration = -1L
        latestMaskSource = null
        lostStreak = 0
        TapOutcome.Selected(
            generation = generation,
            targetPass = nextPass,
            phase = phase,
        )
    }

    fun clearSelection(): ObjectSelectionPhase = synchronized(lock) {
        clearLocked()
    }

    fun onPassChanged(newPass: EffectTargetPass): ObjectSelectionPhase = synchronized(lock) {
        if (!newPass.requiresSegmentation) {
            clearLocked()
        } else {
            phase
        }
    }

    fun onCameraLensChanged(): ObjectSelectionPhase = synchronized(lock) {
        clearLocked()
    }

    fun onZoomChanged(): ObjectSelectionPhase = synchronized(lock) {
        clearLocked()
    }

    fun onOrientationOrPostureChanged(): ObjectSelectionPhase = synchronized(lock) {
        clearLocked()
    }

    fun onResolutionChanged(): ObjectSelectionPhase = synchronized(lock) {
        if (phase != ObjectSelectionPhase.INACTIVE) {
            lostStreak = 0
        }
        phase
    }

    fun markInteractiveUnavailable(): TouchSelectionSnapshot = synchronized(lock) {
        interactiveUnavailable = true
        clearLocked()
        TouchSelectionSnapshot(
            phase = phase,
            interactiveUnavailable = interactiveUnavailable,
            generation = generation,
        )
    }

    fun resolveMaskForFrame(sourceTag: FrameSourceTag): FrameMaskResolution = synchronized(lock) {
        if (phase == ObjectSelectionPhase.INACTIVE) {
            return FrameMaskResolution.DelegateToPerson
        }
        val mask = latestMask
        val maskSource = latestMaskSource
        val isMaskValid = phase == ObjectSelectionPhase.TRACKING &&
            mask != null &&
            latestMaskGeneration == generation &&
            maskSource != null &&
            maskSource.isCompatibleWith(sourceTag)
        if (isMaskValid) {
            FrameMaskResolution.UseMask(mask)
        } else {
            // Return an all-zero mask rather than null so GlitchEngine keeps original (FOREGROUND)
            // or glitched (BACKGROUND) pixels without flashing an unrelated person mask or UNAVAILABLE.
            FrameMaskResolution.UseMask(EMPTY_ZERO_MASK)
        }
    }

    fun currentInferenceRequest(sourceTag: FrameSourceTag): InteractiveInferenceRequest? = synchronized(lock) {
        if (phase == ObjectSelectionPhase.INACTIVE || promptPoints.isEmpty()) {
            return null
        }
        InteractiveInferenceRequest(
            generation = generation,
            phase = phase,
            promptPoints = promptPoints,
            sourceTag = sourceTag,
        )
    }

    fun onInferenceResult(
        resultGeneration: Long,
        sourceTag: FrameSourceTag,
        mask: ForegroundMask?,
        visibleViewport: NormalizedViewportRect? = null,
    ): InferenceResultOutcome = synchronized(lock) {
        if (resultGeneration != generation || phase == ObjectSelectionPhase.INACTIVE) {
            return InferenceResultOutcome.IgnoredStale
        }

        val interiorPoints = if (mask != null && MaskPromptTracker.hasObjectSubject(mask)) {
            MaskPromptTracker.findInteriorPromptPoints(
                mask = mask,
                visibleViewport = visibleViewport,
            )
        } else {
            emptyList()
        }

        if (phase == ObjectSelectionPhase.PENDING) {
            if (mask == null || interiorPoints.isEmpty()) {
                clearLocked()
                return InferenceResultOutcome.EmptyInitialMask(generation)
            }
            phase = ObjectSelectionPhase.TRACKING
            latestMask = mask
            latestMaskGeneration = resultGeneration
            latestMaskSource = sourceTag
            promptPoints = interiorPoints
            lostStreak = 0
            return InferenceResultOutcome.Updated(
                generation = generation,
                phase = phase,
                maskAccepted = true,
            )
        }

        // TRACKING phase
        val prevMask = latestMask
        val prevSource = latestMaskSource
        val iouDropped = mask != null &&
            prevMask != null &&
            prevSource != null &&
            prevSource.isCompatibleWith(sourceTag) &&
            MaskPromptTracker.computeMaskIoU(prevMask, mask) < MaskPromptTracker.MIN_IOU_CONTINUITY

        if (mask == null || interiorPoints.isEmpty() || iouDropped) {
            lostStreak++
            if (lostStreak >= lostHysteresisFrames) {
                clearLocked()
                return InferenceResultOutcome.TrackingLostAutoCleared(generation)
            }
            return InferenceResultOutcome.Updated(
                generation = generation,
                phase = phase,
                maskAccepted = false,
            )
        }

        latestMask = mask
        latestMaskGeneration = resultGeneration
        latestMaskSource = sourceTag
        promptPoints = interiorPoints
        lostStreak = 0
        InferenceResultOutcome.Updated(
            generation = generation,
            phase = phase,
            maskAccepted = true,
        )
    }

    private fun clearLocked(): ObjectSelectionPhase {
        if (phase != ObjectSelectionPhase.INACTIVE || latestMask != null || promptPoints.isNotEmpty()) {
            generation++
        }
        phase = ObjectSelectionPhase.INACTIVE
        promptPoints = emptyList()
        latestMask = null
        latestMaskGeneration = -1L
        latestMaskSource = null
        lostStreak = 0
        return phase
    }

    companion object {
        val EMPTY_ZERO_MASK = ForegroundMask(1, 1, byteArrayOf(0), hasForegroundSubject = false)
    }
}

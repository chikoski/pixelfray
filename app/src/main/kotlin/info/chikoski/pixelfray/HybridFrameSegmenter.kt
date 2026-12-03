package info.chikoski.pixelfray

import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit

sealed interface SelectionUiEvent {
    val generation: Long

    data class PhaseChanged(
        override val generation: Long,
        val phase: ObjectSelectionPhase,
    ) : SelectionUiEvent

    data class InteractiveUnavailable(
        override val generation: Long,
        val personStillAvailable: Boolean,
    ) : SelectionUiEvent

    data class EmptyInitialMask(override val generation: Long) : SelectionUiEvent
    data class TrackingLost(override val generation: Long) : SelectionUiEvent
}

/**
 * [FrameSegmenter] that coordinates automatic person segmentation and decoupled asynchronous
 * touch-object segmentation without altering [GlitchEngine].
 *
 * When no object is selected, frames pass directly to [personSegmenter]. When an object is
 * selected, [segment] returns the latest compatible cached mask synchronously to keep preview FPS
 * decoupled from interactive inference latency, while copying the frame and ROI alpha into an
 * isolated double buffer on a dedicated low-priority worker thread before returning (so
 * `FrameBufferPool` release in `GlitchViewModel` remains race-free).
 */
class HybridFrameSegmenter(
    private val personSegmenter: FrameSegmenter,
    private val interactiveRunner: InteractiveMaskRunner,
    private val controller: TouchSelectionController,
    private val currentLensFacing: () -> Int,
    private val currentVisibleViewport: () -> NormalizedViewportRect?,
    private val onSelectionEvent: (SelectionUiEvent) -> Unit = {},
    private val workerExecutor: ExecutorService = defaultWorkerExecutor(),
    private val minTrackingIntervalNanos: Long = DEFAULT_MIN_TRACKING_INTERVAL_NANOS,
    private val isPersonUnavailable: () -> Boolean = {
        (personSegmenter as? MediaPipeFrameSegmenter)?.isPermanentlyUnavailable() == true
    },
) : FrameSegmenter {
    private val workerLock = Any()

    @Volatile
    private var closed = false

    private var workerBusy = false
    private var stagingRgba: ByteArray? = null
    private var prevInferenceRgba: ByteArray? = null
    private var prevInferenceWidth = 0
    private var prevInferenceHeight = 0
    private var prevInferenceGeneration = -1L
    private var lastSubmittedNanos = 0L

    override fun segment(width: Int, height: Int, rgbaBytes: ByteArray): ForegroundMask? {
        if (closed || width <= 0 || height <= 0) {
            return null
        }
        val sourceTag = FrameSourceTag(currentLensFacing(), width, height)
        return when (val resolved = controller.resolveMaskForFrame(sourceTag)) {
            FrameMaskResolution.DelegateToPerson -> {
                personSegmenter.segment(width, height, rgbaBytes)
            }
            is FrameMaskResolution.UseMask -> {
                maybeScheduleInference(width, height, rgbaBytes, sourceTag)
                resolved.mask
            }
        }
    }

    private fun maybeScheduleInference(
        width: Int,
        height: Int,
        rgbaBytes: ByteArray,
        sourceTag: FrameSourceTag,
    ) {
        val request = controller.currentInferenceRequest(sourceTag) ?: return
        val expectedBytesLong = width.toLong() * height.toLong() * 4L
        if (expectedBytesLong > Int.MAX_VALUE.toLong() || rgbaBytes.size.toLong() != expectedBytesLong) {
            return
        }
        val expectedBytes = expectedBytesLong.toInt()
        val workBuffer: ByteArray
        synchronized(workerLock) {
            if (closed || workerBusy) {
                return
            }
            val now = System.nanoTime()
            if (
                request.phase == ObjectSelectionPhase.TRACKING &&
                lastSubmittedNanos != 0L &&
                now - lastSubmittedNanos < minTrackingIntervalNanos
            ) {
                return
            }
            val buffer = stagingRgba?.takeIf { it.size == expectedBytes }
                ?: ByteArray(expectedBytes)

            val adjustedPoints = adjustPointsForMotionLocked(
                request = request,
                currRgba = rgbaBytes,
                width = width,
                height = height,
            )
            RoiAlphaEncoder.encodePointsIntoRgbaAlpha(
                sourceRgba = rgbaBytes,
                destRgba = buffer,
                width = width,
                height = height,
                points = adjustedPoints,
            )
            stagingRgba = null
            workBuffer = buffer
            workerBusy = true
            lastSubmittedNanos = now
        }

        try {
            workerExecutor.execute {
                runWorkerTask(request, width, height, workBuffer)
            }
        } catch (_: RejectedExecutionException) {
            synchronized(workerLock) {
                stagingRgba = workBuffer
                workerBusy = false
            }
        }
    }

    private fun adjustPointsForMotionLocked(
        request: InteractiveInferenceRequest,
        currRgba: ByteArray,
        width: Int,
        height: Int,
    ): List<NormalizedPoint> {
        if (request.phase != ObjectSelectionPhase.TRACKING) {
            return request.promptPoints
        }
        val prevRgba = prevInferenceRgba ?: return request.promptPoints
        if (
            prevInferenceWidth != width ||
            prevInferenceHeight != height ||
            prevInferenceGeneration != request.generation
        ) {
            return request.promptPoints
        }
        return request.promptPoints.map { point ->
            MaskPromptTracker.estimatePromptShift(
                prevRgba = prevRgba,
                currRgba = currRgba,
                width = width,
                height = height,
                point = point,
            )
        }
    }

    private fun runWorkerTask(
        request: InteractiveInferenceRequest,
        width: Int,
        height: Int,
        workBuffer: ByteArray,
    ) {
        var maskAccepted = false
        try {
            if (closed) return
            val mask = interactiveRunner.segmentWithRoi(width, height, workBuffer)
            if (closed) return

            if (mask == null && interactiveRunner.isPermanentlyUnavailable()) {
                val snap = controller.markInteractiveUnavailable()
                val personAvailable = !isPersonUnavailable()
                onSelectionEvent(SelectionUiEvent.InteractiveUnavailable(snap.generation, personAvailable))
                onSelectionEvent(SelectionUiEvent.PhaseChanged(snap.generation, snap.phase))
                return
            }

            when (
                val outcome = controller.onInferenceResult(
                    resultGeneration = request.generation,
                    sourceTag = request.sourceTag,
                    mask = mask,
                    visibleViewport = currentVisibleViewport(),
                )
            ) {
                InferenceResultOutcome.IgnoredStale -> Unit
                is InferenceResultOutcome.EmptyInitialMask -> {
                    onSelectionEvent(SelectionUiEvent.EmptyInitialMask(outcome.generation))
                    onSelectionEvent(SelectionUiEvent.PhaseChanged(outcome.generation, ObjectSelectionPhase.INACTIVE))
                }
                is InferenceResultOutcome.TrackingLostAutoCleared -> {
                    onSelectionEvent(SelectionUiEvent.TrackingLost(outcome.generation))
                    onSelectionEvent(SelectionUiEvent.PhaseChanged(outcome.generation, ObjectSelectionPhase.INACTIVE))
                }
                is InferenceResultOutcome.Updated -> {
                    maskAccepted = outcome.maskAccepted
                    onSelectionEvent(SelectionUiEvent.PhaseChanged(outcome.generation, outcome.phase))
                }
            }
        } finally {
            synchronized(workerLock) {
                if (maskAccepted) {
                    // Only advance prevInferenceRgba when the mask (and promptPoints) were accepted,
                    // keeping motion-compensation reference pixels in sync with promptPoints.
                    val previous = prevInferenceRgba
                    prevInferenceRgba = workBuffer
                    prevInferenceWidth = width
                    prevInferenceHeight = height
                    prevInferenceGeneration = request.generation
                    if (stagingRgba == null && previous !== workBuffer) {
                        stagingRgba = previous
                    }
                } else if (stagingRgba == null && prevInferenceRgba !== workBuffer) {
                    stagingRgba = workBuffer
                }
                workerBusy = false
            }
        }
    }

    /** Blocks up to [timeoutMs] for any in-flight worker task; used in unit tests. */
    internal fun awaitIdleForTest(timeoutMs: Long = 2_000L): Boolean {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        while (System.nanoTime() < deadline) {
            synchronized(workerLock) {
                if (!workerBusy) return true
            }
            Thread.sleep(5L)
        }
        return synchronized(workerLock) { !workerBusy }
    }

    override fun close() {
        closed = true
        workerExecutor.shutdownNow()
        runCatching { interactiveRunner.close() }
        runCatching { personSegmenter.close() }
        synchronized(workerLock) {
            stagingRgba = null
            prevInferenceRgba = null
        }
    }

    companion object {
        private const val DEFAULT_MIN_TRACKING_INTERVAL_NANOS = 33_000_000L

        private fun defaultWorkerExecutor(): ExecutorService =
            Executors.newSingleThreadExecutor { runnable ->
                Thread(runnable, "glitch-object-seg").apply {
                    priority = Thread.NORM_PRIORITY - 1
                    isDaemon = true
                }
            }
    }
}

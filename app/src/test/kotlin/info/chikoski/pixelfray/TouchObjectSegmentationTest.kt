package info.chikoski.pixelfray

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.roundToInt

class TouchObjectSegmentationTest {
    @Test
    fun `previewCoordinateMapper inverts center-crop scaling for portrait and landscape viewports`() {
        // 1000x1000 surface showing a 960x540 (16:9 landscape) frame:
        // scale = max(1000/960, 1000/540) = 1000/540 -> dstWidth = 1778, dstHeight = 1000, left = -389
        val landscapeMetrics = PreviewViewportMetrics(
            surfaceWidth = 1000,
            surfaceHeight = 1000,
            frameWidth = 960,
            frameHeight = 540,
        )
        val visible = PreviewCoordinateMapper.computeVisibleFrameRect(landscapeMetrics)
        assertNotNull(visible)
        assertEquals(0f, visible!!.top, 0.01f)
        assertEquals(1f, visible.bottom, 0.01f)
        assertTrue(visible.left > 0.20f && visible.left < 0.25f)
        assertTrue(visible.right > 0.75f && visible.right < 0.80f)

        // Center of view always maps to (0.5, 0.5)
        val center = PreviewCoordinateMapper.viewTapToNormalizedFrame(
            tapX = 500f,
            tapY = 500f,
            viewWidth = 1000f,
            viewHeight = 1000f,
            metrics = landscapeMetrics,
        )
        assertNotNull(center)
        assertEquals(0.5f, center!!.x, 0.01f)
        assertEquals(0.5f, center.y, 0.01f)

        // Left edge of view maps to visible.left (NOT 0.0, because left edge of frame is cropped)
        val leftEdge = PreviewCoordinateMapper.viewTapToNormalizedFrame(
            tapX = 0f,
            tapY = 500f,
            viewWidth = 1000f,
            viewHeight = 1000f,
            metrics = landscapeMetrics,
        )
        assertNotNull(leftEdge)
        assertEquals(visible.left, leftEdge!!.x, 0.01f)
        assertEquals(0.5f, leftEdge.y, 0.01f)

        // Portrait frame 540x960 on 540x540 square surface crops top & bottom equally
        val portraitMetrics = PreviewViewportMetrics(540, 540, 540, 960)
        val portraitVisible = PreviewCoordinateMapper.computeVisibleFrameRect(portraitMetrics)!!
        assertEquals(0f, portraitVisible.left, 0.01f)
        assertEquals(1f, portraitVisible.right, 0.01f)
        assertEquals(0.21875f, portraitVisible.top, 0.01f)
        assertEquals(0.78125f, portraitVisible.bottom, 0.01f)

        // View dimensions different from surface dimensions scale proportionally
        val scaledPoint = PreviewCoordinateMapper.viewTapToNormalizedFrame(
            tapX = 270f,
            tapY = 0f,
            viewWidth = 270f,
            viewHeight = 270f,
            metrics = portraitMetrics,
        )!!
        assertEquals(1f, scaledPoint.x, 0.01f)
        assertEquals(portraitVisible.top, scaledPoint.y, 0.01f)

        // Invalid / out-of-bounds inputs return null
        assertNull(PreviewCoordinateMapper.viewTapToNormalizedFrame(-1f, 10f, 100f, 100f, portraitMetrics))
        assertNull(PreviewCoordinateMapper.viewTapToNormalizedFrame(101f, 10f, 100f, 100f, portraitMetrics))
        assertNull(PreviewCoordinateMapper.viewTapToNormalizedFrame(Float.NaN, 10f, 100f, 100f, portraitMetrics))
        assertNull(PreviewCoordinateMapper.viewTapToNormalizedFrame(10f, 10f, 0f, 100f, portraitMetrics))
        assertNull(
            PreviewCoordinateMapper.viewTapToNormalizedFrame(
                10f,
                10f,
                100f,
                100f,
                PreviewViewportMetrics(0, 100, 100, 100),
            ),
        )
    }

    @Test
    fun `roiAlphaEncoder preserves RGB, zeroes background alpha, and stamps prompt discs`() {
        val width = 20
        val height = 20
        val src = ByteArray(width * height * 4) { idx ->
            when (idx % 4) {
                0 -> 11
                1 -> 22
                2 -> 33
                else -> 0xFF.toByte()
            }
        }
        val dest = ByteArray(src.size)
        RoiAlphaEncoder.encodePointsIntoRgbaAlpha(
            sourceRgba = src,
            destRgba = dest,
            width = width,
            height = height,
            points = listOf(NormalizedPoint(0.5f, 0.5f), NormalizedPoint(0f, 0f)),
        )

        // RGB must match verbatim everywhere
        for (p in 0 until width * height) {
            val base = p * 4
            assertEquals(11, dest[base].toInt() and 0xFF)
            assertEquals(22, dest[base + 1].toInt() and 0xFF)
            assertEquals(33, dest[base + 2].toInt() and 0xFF)
        }
        // Center and corner prompt pixels have alpha 255
        val cx = (0.5f * (width - 1)).roundToInt()
        val cy = (0.5f * (height - 1)).roundToInt()
        assertEquals(0xFF, dest[(cy * width + cx) * 4 + 3].toInt() and 0xFF)
        assertEquals(0xFF, dest[3].toInt() and 0xFF)
        // Far away pixel (19, 19) has alpha 0
        assertEquals(0, dest[((height - 1) * width + (width - 1)) * 4 + 3].toInt() and 0xFF)

        assertThrows(IllegalArgumentException::class.java) {
            RoiAlphaEncoder.encodePointsIntoRgbaAlpha(ByteArray(4), dest, width, height, emptyList())
        }
    }

    @Test
    fun `maskPromptTracker finds interior points inside concave ring and L-shape and detects small objects`() {
        val size = 64
        // Ring centered at (32, 32): outer radius 22, inner hole radius 10 -> centroid is in the hole!
        val ringWeights = ByteArray(size * size)
        for (y in 0 until size) {
            for (x in 0 until size) {
                val dx = x - 32
                val dy = y - 32
                val d2 = dx * dx + dy * dy
                if (d2 in (10 * 10)..(22 * 22)) {
                    ringWeights[y * size + x] = 255.toByte()
                }
            }
        }
        val ringMask = ForegroundMask(size, size, ringWeights)
        val ringPoints = MaskPromptTracker.findInteriorPromptPoints(ringMask, maxPoints = 3)
        assertTrue(ringPoints.isNotEmpty())
        for (pt in ringPoints) {
            val px = (pt.x * size).toInt().coerceIn(0, size - 1)
            val py = (pt.y * size).toInt().coerceIn(0, size - 1)
            assertTrue(
                "Prompt point ($px, $py) fell outside concave ring mask",
                (ringMask.weights[py * size + px].toInt() and 0xFF) >= 128,
            )
        }

        // L-shape whose bounding-box centroid lies outside the arms
        val lWeights = ByteArray(size * size)
        for (y in 8 until 56) {
            for (x in 8 until 56) {
                if (x < 18 || y >= 46) {
                    lWeights[y * size + x] = 255.toByte()
                }
            }
        }
        val lMask = ForegroundMask(size, size, lWeights)
        val lPoints = MaskPromptTracker.findInteriorPromptPoints(lMask, maxPoints = 2)
        assertTrue(lPoints.isNotEmpty())
        for (pt in lPoints) {
            val px = (pt.x * size).toInt().coerceIn(0, size - 1)
            val py = (pt.y * size).toInt().coerceIn(0, size - 1)
            assertTrue((lMask.weights[py * size + px].toInt() and 0xFF) >= 128)
        }

        // Small object: 10 pixels out of 100x100 = 0.1% -> below 0.2%; 25 pixels = 0.25% -> detected by object tracker
        // even though default 1.5% person threshold is false!
        val smallWeights = ByteArray(100 * 100)
        for (i in 0 until 25) smallWeights[i] = 255.toByte()
        val smallMask = ForegroundMask(100, 100, smallWeights)
        assertFalse(smallMask.hasForegroundSubject) // 1.5% person threshold = 150 px
        assertTrue(MaskPromptTracker.hasObjectSubject(smallMask)) // 0.2% object threshold = 20 px

        // Foreground pixels only in cropped-out left border are excluded by visibleViewport
        val borderWeights = ByteArray(100 * 100)
        for (y in 0 until 100) {
            for (x in 0 until 10) {
                borderWeights[y * 100 + x] = 255.toByte()
            }
        }
        val borderMask = ForegroundMask(100, 100, borderWeights)
        val viewport = NormalizedViewportRect(0.25f, 0f, 0.75f, 1f)
        assertTrue(MaskPromptTracker.findInteriorPromptPoints(borderMask, visibleViewport = viewport).isEmpty())
    }

    @Test
    fun `maskPromptTracker computes IoU and motion shift on textured patch while ignoring flat patch`() {
        val prev = ForegroundMask(4, 4, ByteArray(16) { idx -> if (idx < 8) 255.toByte() else 0 })
        val shifted = ForegroundMask(4, 4, ByteArray(16) { idx -> if (idx in 4 until 12) 255.toByte() else 0 })
        // 4 overlapping out of 12 union -> 1/3
        assertEquals(4f / 12f, MaskPromptTracker.computeMaskIoU(prev, shifted), 0.001f)
        assertEquals(1f, MaskPromptTracker.computeMaskIoU(prev, prev), 0.001f)

        // Textured patch shifted by (+4, +2) pixels on 64x64 frame
        val w = 64
        val h = 64
        val prevRgba = ByteArray(w * h * 4)
        val currRgba = ByteArray(w * h * 4)
        fun setBlock(buf: ByteArray, bx: Int, by: Int) {
            for (y in (by - 4)..(by + 4)) {
                for (x in (bx - 4)..(bx + 4)) {
                    val v = (((x - bx) * 23 + (y - by) * 31) and 0xFF).toByte()
                    val off = (y * w + x) * 4
                    buf[off] = v
                    buf[off + 1] = v
                    buf[off + 2] = v
                    buf[off + 3] = 0xFF.toByte()
                }
            }
        }
        setBlock(prevRgba, 30, 30)
        setBlock(currRgba, 34, 32)
        val start = NormalizedPoint(30f / 63f, 30f / 63f)
        val moved = MaskPromptTracker.estimatePromptShift(prevRgba, currRgba, w, h, start)
        assertTrue(moved.x > start.x)
        assertTrue(moved.y > start.y)

        // Flat background yields exact same point
        val flatA = ByteArray(w * h * 4) { 100 }
        val flatB = ByteArray(w * h * 4) { 100 }
        val unchanged = MaskPromptTracker.estimatePromptShift(flatA, flatB, w, h, start)
        assertEquals(start, unchanged)
    }

    @Test
    fun `touchSelectionController enforces pass rules, generation fencing, and auto-clear triggers`() {
        val controller = TouchSelectionController(lostHysteresisFrames = 2)
        val srcBack540 = FrameSourceTag(lensFacing = 1, width = 960, height = 540)
        val srcBack720 = FrameSourceTag(lensFacing = 1, width = 1280, height = 720)
        val srcFront540 = FrameSourceTag(lensFacing = 0, width = 960, height = 540)

        // NONE pass ignores taps
        assertEquals(TapOutcome.Ignored, controller.onPreviewTap(EffectTargetPass.NONE, NormalizedPoint(0.5f, 0.5f)))
        assertEquals(FrameMaskResolution.DelegateToPerson, controller.resolveMaskForFrame(srcBack540))

        // ALL pass auto-switches to FOREGROUND and enters PENDING returning all-zero mask (never null)
        val sel1 = controller.onPreviewTap(EffectTargetPass.ALL, NormalizedPoint(0.4f, 0.4f)) as TapOutcome.Selected
        assertEquals(EffectTargetPass.FOREGROUND, sel1.targetPass)
        assertEquals(ObjectSelectionPhase.PENDING, sel1.phase)
        val pendingMask = (controller.resolveMaskForFrame(srcBack540) as FrameMaskResolution.UseMask).mask
        assertSame(TouchSelectionController.EMPTY_ZERO_MASK, pendingMask)
        assertFalse(pendingMask.hasForegroundSubject)

        // BACKGROUND pass stays BACKGROUND on tap
        val sel2 = controller.onPreviewTap(EffectTargetPass.BACKGROUND, NormalizedPoint(0.6f, 0.6f)) as TapOutcome.Selected
        assertEquals(EffectTargetPass.BACKGROUND, sel2.targetPass)
        assertTrue(sel2.generation > sel1.generation)

        // Stale generation result from sel1 is discarded
        val validMask = solidMask(32, 32)
        assertEquals(
            InferenceResultOutcome.IgnoredStale,
            controller.onInferenceResult(sel1.generation, srcBack540, validMask),
        )

        // Valid result for sel2 enters TRACKING
        val updated = controller.onInferenceResult(sel2.generation, srcBack540, validMask) as InferenceResultOutcome.Updated
        assertEquals(ObjectSelectionPhase.TRACKING, updated.phase)
        assertSame(validMask, (controller.resolveMaskForFrame(srcBack540) as FrameMaskResolution.UseMask).mask)

        // Resolution change preserves tracking & compatible aspect, while incompatible lens returns EMPTY_ZERO_MASK
        assertEquals(ObjectSelectionPhase.TRACKING, controller.onResolutionChanged())
        assertSame(validMask, (controller.resolveMaskForFrame(srcBack720) as FrameMaskResolution.UseMask).mask)
        assertSame(
            TouchSelectionController.EMPTY_ZERO_MASK,
            (controller.resolveMaskForFrame(srcFront540) as FrameMaskResolution.UseMask).mask,
        )

        // Hysteresis lost detection: 1st empty frame stays TRACKING (maskAccepted=false), 2nd clears automatically
        val afterFirstMiss = controller.onInferenceResult(sel2.generation, srcBack540, null) as InferenceResultOutcome.Updated
        assertEquals(ObjectSelectionPhase.TRACKING, afterFirstMiss.phase)
        assertFalse(afterFirstMiss.maskAccepted)
        val lostOutcome = controller.onInferenceResult(sel2.generation, srcBack540, null) as InferenceResultOutcome.TrackingLostAutoCleared
        assertEquals(controller.snapshot().generation, lostOutcome.generation)
        assertTrue(lostOutcome.generation > sel2.generation)
        assertEquals(ObjectSelectionPhase.INACTIVE, controller.snapshot().phase)
        assertEquals(FrameMaskResolution.DelegateToPerson, controller.resolveMaskForFrame(srcBack540))

        // IoU collapse with non-null disjoint mask triggers TrackingLostAutoCleared
        val selIou = controller.onPreviewTap(EffectTargetPass.FOREGROUND, NormalizedPoint(0.2f, 0.5f)) as TapOutcome.Selected
        val leftHalfMask = ForegroundMask(
            16,
            16,
            ByteArray(256) { idx -> if (idx % 16 < 6) 255.toByte() else 0 },
        )
        val rightHalfMask = ForegroundMask(
            16,
            16,
            ByteArray(256) { idx -> if (idx % 16 >= 10) 255.toByte() else 0 },
        )
        val iouInit = controller.onInferenceResult(selIou.generation, srcBack540, leftHalfMask) as InferenceResultOutcome.Updated
        assertTrue(iouInit.maskAccepted)
        val iouMiss1 = controller.onInferenceResult(selIou.generation, srcBack540, rightHalfMask) as InferenceResultOutcome.Updated
        assertFalse(iouMiss1.maskAccepted)
        val iouLost = controller.onInferenceResult(selIou.generation, srcBack540, rightHalfMask) as InferenceResultOutcome.TrackingLostAutoCleared
        assertEquals(controller.snapshot().generation, iouLost.generation)

        // Exiting visibleViewport (while still inside raw mask bounds) triggers TrackingLostAutoCleared
        val selViewport = controller.onPreviewTap(EffectTargetPass.FOREGROUND, NormalizedPoint(0.5f, 0.5f)) as TapOutcome.Selected
        val centerViewport = NormalizedViewportRect(0.4f, 0.4f, 0.8f, 0.8f)
        val insideMask = solidMask(20, 20)
        assertTrue(
            (controller.onInferenceResult(selViewport.generation, srcBack540, insideMask, centerViewport) as InferenceResultOutcome.Updated).maskAccepted,
        )
        val croppedOutMask = ForegroundMask(
            20,
            20,
            ByteArray(400) { idx -> if (idx % 20 < 4) 255.toByte() else 0 },
        )
        val vpMiss1 = controller.onInferenceResult(selViewport.generation, srcBack540, croppedOutMask, centerViewport) as InferenceResultOutcome.Updated
        assertFalse(vpMiss1.maskAccepted)
        val vpLost = controller.onInferenceResult(selViewport.generation, srcBack540, croppedOutMask, centerViewport) as InferenceResultOutcome.TrackingLostAutoCleared
        assertEquals(controller.snapshot().generation, vpLost.generation)

        // Initial empty mask clears immediately without entering TRACKING
        val sel3 = controller.onPreviewTap(EffectTargetPass.FOREGROUND, NormalizedPoint(0.5f, 0.5f)) as TapOutcome.Selected
        val emptyOutcome = controller.onInferenceResult(
            sel3.generation,
            srcBack540,
            ForegroundMask(8, 8, ByteArray(64)),
        ) as InferenceResultOutcome.EmptyInitialMask
        assertEquals(controller.snapshot().generation, emptyOutcome.generation)
        assertTrue(emptyOutcome.generation > sel3.generation)
        assertEquals(ObjectSelectionPhase.INACTIVE, controller.snapshot().phase)

        // Lens, zoom, rotation/posture, and ALL/NONE pass transitions all clear selection
        for (clearAction in listOf(
            { controller.onCameraLensChanged() },
            { controller.onZoomChanged() },
            { controller.onOrientationOrPostureChanged() },
            { controller.onPassChanged(EffectTargetPass.ALL) },
            { controller.onPassChanged(EffectTargetPass.NONE) },
        )) {
            controller.onPreviewTap(EffectTargetPass.FOREGROUND, NormalizedPoint(0.5f, 0.5f))
            assertEquals(ObjectSelectionPhase.PENDING, controller.snapshot().phase)
            assertEquals(ObjectSelectionPhase.INACTIVE, clearAction())
        }

        // Partial degradation disables touch selection without breaking person segmentation
        controller.markInteractiveUnavailable()
        assertEquals(TapOutcome.Unavailable, controller.onPreviewTap(EffectTargetPass.ALL, NormalizedPoint(0.5f, 0.5f)))
        assertEquals(FrameMaskResolution.DelegateToPerson, controller.resolveMaskForFrame(srcBack540))
    }

    @Test
    fun `hybridFrameSegmenter copies input synchronously before returning and pauses person segmentation`() {
        val personCalls = AtomicInteger(0)
        val personMask = solidMask(8, 8)
        val personSegmenter = FrameSegmenter { _, _, _ ->
            personCalls.incrementAndGet()
            personMask
        }

        val runnerStarted = CountDownLatch(1)
        val allowRunnerFinish = CountDownLatch(1)
        var observedRunnerBytes: ByteArray? = null
        val objectMask = solidMask(16, 16)
        val interactiveRunner = object : InteractiveMaskRunner {
            override fun segmentWithRoi(width: Int, height: Int, roiRgbaBytes: ByteArray): ForegroundMask {
                observedRunnerBytes = roiRgbaBytes.copyOf()
                runnerStarted.countDown()
                allowRunnerFinish.await(2, TimeUnit.SECONDS)
                return objectMask
            }
        }

        val controller = TouchSelectionController(lostHysteresisFrames = 2)
        val events = mutableListOf<SelectionUiEvent>()
        val hybrid = HybridFrameSegmenter(
            personSegmenter = personSegmenter,
            interactiveRunner = interactiveRunner,
            controller = controller,
            currentLensFacing = { 1 },
            currentVisibleViewport = { null },
            onSelectionEvent = { synchronized(events) { events.add(it) } },
            workerExecutor = Executors.newSingleThreadExecutor(),
            minTrackingIntervalNanos = 0L,
        )

        val width = 16
        val height = 16
        val pooledBuffer = ByteArray(width * height * 4) { idx ->
            when (idx % 4) {
                0 -> 40
                1 -> 50
                2 -> 60
                else -> 0xFF.toByte()
            }
        }

        // When INACTIVE, delegates to person segmenter
        assertSame(personMask, hybrid.segment(width, height, pooledBuffer))
        assertEquals(1, personCalls.get())

        // Tap selects object -> person segmenter is paused, pooledBuffer can be immediately mutated
        // after segment() returns (simulating FrameBufferPool reuse) without corrupting worker input
        controller.onPreviewTap(EffectTargetPass.ALL, NormalizedPoint(0.5f, 0.5f))
        val returnedDuringPending = hybrid.segment(width, height, pooledBuffer)
        assertSame(TouchSelectionController.EMPTY_ZERO_MASK, returnedDuringPending)
        // Immediately wipe caller buffer just as FrameBufferPool reuse would
        pooledBuffer.fill(0x7A)
        assertEquals(1, personCalls.get())

        assertTrue(runnerStarted.await(2, TimeUnit.SECONDS))
        // While worker is busy, a second segment() call skips copying rather than racing
        assertSame(TouchSelectionController.EMPTY_ZERO_MASK, hybrid.segment(width, height, pooledBuffer))

        allowRunnerFinish.countDown()
        assertTrue(hybrid.awaitIdleForTest())

        // Verify worker saw original RGB (40, 50, 60), NOT wiped 0x7A
        val seen = observedRunnerBytes!!
        assertEquals(40, seen[0].toInt() and 0xFF)
        assertEquals(50, seen[1].toInt() and 0xFF)
        assertEquals(60, seen[2].toInt() and 0xFF)

        // Subsequent segment() returns cached object mask without touching person segmenter
        assertSame(objectMask, hybrid.segment(width, height, pooledBuffer))
        assertEquals(1, personCalls.get())

        // Clearing resumes person segmentation
        controller.clearSelection()
        assertSame(personMask, hybrid.segment(width, height, pooledBuffer))
        assertEquals(2, personCalls.get())

        hybrid.close()
    }

    @Test
    fun `hybridFrameSegmenter handles permanent interactive failure gracefully without blocking close`() {
        val personSegmenter = FrameSegmenter { _, _, _ -> solidMask(8, 8) }
        val failingRunner = object : InteractiveMaskRunner {
            override fun segmentWithRoi(width: Int, height: Int, roiRgbaBytes: ByteArray): ForegroundMask? = null
            override fun isPermanentlyUnavailable(): Boolean = true
        }
        val controller = TouchSelectionController()
        val events = mutableListOf<SelectionUiEvent>()
        val hybrid = HybridFrameSegmenter(
            personSegmenter = personSegmenter,
            interactiveRunner = failingRunner,
            controller = controller,
            currentLensFacing = { 1 },
            currentVisibleViewport = { null },
            onSelectionEvent = { synchronized(events) { events.add(it) } },
            workerExecutor = Executors.newSingleThreadExecutor(),
            minTrackingIntervalNanos = 0L,
            isPersonUnavailable = { true },
        )

        controller.onPreviewTap(EffectTargetPass.FOREGROUND, NormalizedPoint(0.5f, 0.5f))
        val buf = ByteArray(16 * 16 * 4) { 0xFF.toByte() }
        hybrid.segment(16, 16, buf)
        assertTrue(hybrid.awaitIdleForTest())

        val snap = controller.snapshot()
        assertTrue(snap.interactiveUnavailable)
        assertEquals(ObjectSelectionPhase.INACTIVE, snap.phase)
        assertTrue(
            events.any {
                it is SelectionUiEvent.InteractiveUnavailable &&
                    !it.personStillAvailable &&
                    it.generation == snap.generation
            },
        )
        hybrid.close()
    }

    @Test
    fun `hybridFrameSegmenter applies motion shift and keeps prevInferenceRgba synchronized on rejected masks`() {
        val w = 64
        val h = 64
        fun buildTexturedFrame(bx: Int, by: Int): ByteArray {
            val buf = ByteArray(w * h * 4) { 0xFF.toByte() }
            for (y in (by - 4)..(by + 4)) {
                for (x in (bx - 4)..(bx + 4)) {
                    val v = (((x - bx) * 23 + (y - by) * 31) and 0xFF).toByte()
                    val off = (y * w + x) * 4
                    buf[off] = v
                    buf[off + 1] = v
                    buf[off + 2] = v
                }
            }
            return buf
        }

        // Mask around (30, 30) so interior prompt is centered at ~(30/64, 30/64)
        val initialMaskWeights = ByteArray(w * h)
        for (y in 26..34) {
            for (x in 26..34) {
                initialMaskWeights[y * w + x] = 0xFF.toByte()
            }
        }
        val initialMask = ForegroundMask(w, h, initialMaskWeights, hasForegroundSubject = true)

        val callCount = AtomicInteger(0)
        val observedInputs = mutableListOf<ByteArray>()
        val runner = InteractiveMaskRunner { _, _, roiRgbaBytes ->
            val idx = callCount.incrementAndGet()
            observedInputs.add(roiRgbaBytes.copyOf())
            when (idx) {
                1 -> initialMask // Accepted -> TRACKING, prevInferenceRgba becomes frame 1 (patch at 30, 30)
                2, 3 -> null // Two consecutive misses -> prevInferenceRgba MUST stay at frame 1 without aliasing
                else -> initialMask
            }
        }

        val controller = TouchSelectionController(lostHysteresisFrames = 3)
        val hybrid = HybridFrameSegmenter(
            personSegmenter = FrameSegmenter { _, _, _ -> solidMask(w, h) },
            interactiveRunner = runner,
            controller = controller,
            currentLensFacing = { 1 },
            currentVisibleViewport = { null },
            workerExecutor = Executors.newSingleThreadExecutor(),
            minTrackingIntervalNanos = 0L,
        )

        val tap = controller.onPreviewTap(EffectTargetPass.FOREGROUND, NormalizedPoint(30f / 63f, 30f / 63f)) as TapOutcome.Selected
        val frame1 = buildTexturedFrame(30, 30)
        hybrid.segment(w, h, frame1)
        assertTrue(hybrid.awaitIdleForTest())
        assertEquals(ObjectSelectionPhase.TRACKING, controller.snapshot().phase)

        // Two consecutive rejected frames (misses 1 and 2, with unrelated/off-window patches) must
        // neither overwrite nor alias prevInferenceRgba.
        hybrid.segment(w, h, buildTexturedFrame(45, 45))
        assertTrue(hybrid.awaitIdleForTest())
        hybrid.segment(w, h, buildTexturedFrame(50, 50))
        assertTrue(hybrid.awaitIdleForTest())
        assertEquals(ObjectSelectionPhase.TRACKING, controller.snapshot().phase)
        assertEquals(tap.generation, controller.snapshot().generation)

        // Frame 4 has textured patch shifted by (+4, +2) from Frame 1 (34, 32).
        // Because Frames 2 & 3 were rejected and did NOT overwrite or alias prevInferenceRgba,
        // motion compensation compares Frame 4 against Frame 1 and shifts the ROI alpha disc!
        val frame4 = buildTexturedFrame(34, 32)
        hybrid.segment(w, h, frame4)
        assertTrue(hybrid.awaitIdleForTest())

        val input4 = observedInputs[3]
        fun alphaWeightedCentroidX(rgba: ByteArray): Float {
            var sumX = 0L
            var count = 0L
            for (y in 0 until h) {
                for (x in 0 until w) {
                    if ((rgba[(y * w + x) * 4 + 3].toInt() and 0xFF) == 0xFF) {
                        sumX += x
                        count++
                    }
                }
            }
            return if (count == 0L) 0f else sumX.toFloat() / count.toFloat()
        }
        val cx1 = alphaWeightedCentroidX(observedInputs[0])
        val cx4 = alphaWeightedCentroidX(input4)
        assertTrue("Expected motion-shifted ROI centroid ($cx4) > initial ($cx1)", cx4 > cx1 + 1.0f)

        hybrid.close()
    }

    @Test
    fun `mediaPipeFrameSegmenter resolves square mask dimensions dynamically`() {
        assertEquals(256, MediaPipeFrameSegmenter.resolveSquareMaskDimension(256 * 256))
        assertEquals(512, MediaPipeFrameSegmenter.resolveSquareMaskDimension(512 * 512))
        assertNull(MediaPipeFrameSegmenter.resolveSquareMaskDimension(0))
        assertNull(MediaPipeFrameSegmenter.resolveSquareMaskDimension(-1))
        assertNull(MediaPipeFrameSegmenter.resolveSquareMaskDimension(1000))
    }

    private fun solidMask(width: Int, height: Int): ForegroundMask =
        ForegroundMask(width, height, ByteArray(width * height) { 0xFF.toByte() }, hasForegroundSubject = true)
}

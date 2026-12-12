package info.chikoski.pixelfray.appfunctions

import info.chikoski.pixelfray.ForegroundMask
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class StillImageCompositorTest {
    @Test
    fun `hasTransparency detects sub-255 alpha and extract-apply roundtrips`() {
        val opaque = byteArrayOf(
            10, 20, 30, 0xFF.toByte(),
            40, 50, 60, 0xFF.toByte(),
        )
        assertFalse(StillImageCompositor.hasTransparency(opaque))

        val transparent = opaque.copyOf().apply { this[7] = 128.toByte() }
        assertTrue(StillImageCompositor.hasTransparency(transparent))

        val alpha = StillImageCompositor.extractAlphaChannel(transparent)
        assertArrayEquals(byteArrayOf(0xFF.toByte(), 128.toByte()), alpha)

        val mutated = byteArrayOf(
            99, 88, 77, 0xFF.toByte(),
            66, 55, 44, 0xFF.toByte(),
        )
        StillImageCompositor.applyAlphaChannelInPlace(mutated, alpha)
        assertEquals(0xFF, mutated[3].toInt() and 0xFF)
        assertEquals(128, mutated[7].toInt() and 0xFF)
    }

    @Test
    fun `validateAspectRatio enforces 5 percent threshold and rejects invalid dimensions`() {
        // Exact 0.05 boundary: 1000x1000 (1.0) vs 950x1000 (0.95): relDiff = 0.05 / 1.0 = 0.05 -> passes
        StillImageCompositor.validateAspectRatio(1000, 1000, 950, 1000)
        // 1000x1000 (1.0) vs 1050x1000 (1.05): relDiff = 0.05 / 1.05 = 0.0476 <= 0.05 -> passes
        StillImageCompositor.validateAspectRatio(1000, 1000, 1050, 1000)

        // Just past 0.05 boundary: 1000x1000 vs 949x1000 -> fails
        try {
            StillImageCompositor.validateAspectRatio(1000, 1000, 949, 1000)
            fail("Expected StillImageException at 949x1000")
        } catch (e: StillImageException) {
            assertTrue(e.error is StillImageError.InvalidArgument)
        }

        // Zero dimension -> fails
        try {
            StillImageCompositor.validateAspectRatio(0, 100, 100, 100)
            fail("Expected StillImageException for zero width")
        } catch (e: StillImageException) {
            assertTrue(e.error is StillImageError.InvalidArgument)
        }
    }

    @Test
    fun `extractMask auto mode handles alpha, opaque luminance, transparent white luminance, and invert`() {
        // 2 pixels: pixel 0 opaque white, pixel 1 transparent white
        val mixedRgba = byteArrayOf(
            255.toByte(), 255.toByte(), 255.toByte(), 255.toByte(),
            255.toByte(), 255.toByte(), 255.toByte(), 0,
        )
        val autoAlpha = StillImageCompositor.extractMask(2, 1, mixedRgba, MaskSourceMode.AUTO, invert = false)
        assertEquals(MaskSourceMode.ALPHA, autoAlpha.resolvedSource)
        assertEquals(255, autoAlpha.mask.weights[0].toInt() and 0xFF)
        assertEquals(0, autoAlpha.mask.weights[1].toInt() and 0xFF)

        // Explicit LUMINANCE on transparent white should premultiply alpha so transparent pixel yields weight 0
        val explicitLum = StillImageCompositor.extractMask(2, 1, mixedRgba, MaskSourceMode.LUMINANCE, invert = false)
        assertEquals(MaskSourceMode.LUMINANCE, explicitLum.resolvedSource)
        assertEquals(255, explicitLum.mask.weights[0].toInt() and 0xFF)
        assertEquals(0, explicitLum.mask.weights[1].toInt() and 0xFF)

        // Opaque image in AUTO selects LUMINANCE; invert flips weights
        val opaqueBw = byteArrayOf(
            255.toByte(), 255.toByte(), 255.toByte(), 255.toByte(),
            0, 0, 0, 255.toByte(),
        )
        val autoLumInverted = StillImageCompositor.extractMask(2, 1, opaqueBw, MaskSourceMode.AUTO, invert = true)
        assertEquals(MaskSourceMode.LUMINANCE, autoLumInverted.resolvedSource)
        assertEquals(0, autoLumInverted.mask.weights[0].toInt() and 0xFF)
        assertEquals(255, autoLumInverted.mask.weights[1].toInt() and 0xFF)

        // All-zero alpha in AUTO stays ALPHA with weight 0
        val allZeroAlpha = byteArrayOf(
            255.toByte(), 255.toByte(), 255.toByte(), 0,
            255.toByte(), 255.toByte(), 255.toByte(), 0,
        )
        val emptyMask = StillImageCompositor.extractMask(2, 1, allZeroAlpha, MaskSourceMode.AUTO, invert = false)
        assertEquals(MaskSourceMode.ALPHA, emptyMask.resolvedSource)
        assertEquals(0, emptyMask.mask.weights[0].toInt() and 0xFF)
        assertEquals(0, emptyMask.mask.weights[1].toInt() and 0xFF)
    }

    @Test
    fun `resizeMaskBilinear handles scaling and 1px edge clamping`() {
        val singlePixel = ForegroundMask(1, 1, byteArrayOf(200.toByte()))
        val expanded = StillImageCompositor.resizeMaskBilinear(singlePixel, 3, 2)
        assertEquals(3, expanded.width)
        assertEquals(2, expanded.height)
        for (w in expanded.weights) {
            assertEquals(200, w.toInt() and 0xFF)
        }

        val twoByTwo = ForegroundMask(
            width = 2,
            height = 2,
            weights = byteArrayOf(0, 255.toByte(), 0, 255.toByte()),
        )
        val fourByTwo = StillImageCompositor.resizeMaskBilinear(twoByTwo, 4, 2)
        assertEquals(0, fourByTwo.weights[0].toInt() and 0xFF)
        assertTrue((fourByTwo.weights[1].toInt() and 0xFF) in 60..110)
        assertTrue((fourByTwo.weights[2].toInt() and 0xFF) in 145..195)
        assertEquals(255, fourByTwo.weights[3].toInt() and 0xFF)

        // Single-axis 1px images (1x4 -> 2x4 and 4x1 -> 4x2)
        val col1x4 = ForegroundMask(1, 4, byteArrayOf(10, 20, 30, 40))
        val colResized = StillImageCompositor.resizeMaskBilinear(col1x4, 2, 4)
        assertEquals(10, colResized.weights[0].toInt() and 0xFF)
        assertEquals(40, colResized.weights[7].toInt() and 0xFF)

        val row4x1 = ForegroundMask(4, 1, byteArrayOf(50, 60, 70, 80))
        val rowResized = StillImageCompositor.resizeMaskBilinear(row4x1, 4, 2)
        assertEquals(50, rowResized.weights[0].toInt() and 0xFF)
        assertEquals(80, rowResized.weights[7].toInt() and 0xFF)
    }

    @Test
    fun `resizeRgbaPremultipliedBilinear avoids dark halo bleeding from transparent black neighbors`() {
        // Left pixel: opaque pure red; Right pixel: transparent black (0, 0, 0, 0)
        val src = byteArrayOf(
            255.toByte(), 0, 0, 255.toByte(),
            0, 0, 0, 0,
        )
        val dst = StillImageCompositor.resizeRgbaPremultipliedBilinear(src, 2, 1, 4, 1)
        // Interior interpolated pixels (index 1 and 2) have alpha > 0 and MUST remain pure red (R=255, G=0, B=0)
        for (px in listOf(1, 2)) {
            val offset = px * 4
            assertTrue("Expected semi-transparent alpha at px $px", (dst[offset + 3].toInt() and 0xFF) in 1..254)
            assertEquals("Red channel should stay 255 without black bleeding", 255, dst[offset].toInt() and 0xFF)
            assertEquals(0, dst[offset + 1].toInt() and 0xFF)
            assertEquals(0, dst[offset + 2].toInt() and 0xFF)
        }
        // Pixel 3 corresponds to transparent black edge
        assertEquals(0, dst[15].toInt() and 0xFF)
        assertEquals(0, dst[12].toInt() and 0xFF)

        // 1x1, 1x4, and 4x1 edge clamp checks
        val onePx = byteArrayOf(120, 60, 30, 200.toByte())
        val upscaled = StillImageCompositor.resizeRgbaPremultipliedBilinear(onePx, 1, 1, 2, 2)
        assertEquals(120, upscaled[0].toInt() and 0xFF)
        assertEquals(60, upscaled[1].toInt() and 0xFF)
        assertEquals(30, upscaled[2].toInt() and 0xFF)
        assertEquals(200, upscaled[3].toInt() and 0xFF)

        val col1x4 = byteArrayOf(
            10, 20, 30, 255.toByte(),
            40, 50, 60, 255.toByte(),
            70, 80, 90, 255.toByte(),
            100, 110, 120, 255.toByte(),
        )
        val colUpscaled = StillImageCompositor.resizeRgbaPremultipliedBilinear(col1x4, 1, 4, 2, 4)
        assertEquals(100, colUpscaled[(3 * 2 + 1) * 4].toInt() and 0xFF)

        val row4x1 = col1x4.copyOf()
        val rowUpscaled = StillImageCompositor.resizeRgbaPremultipliedBilinear(row4x1, 4, 1, 4, 2)
        assertEquals(100, rowUpscaled[(1 * 4 + 3) * 4].toInt() and 0xFF)
    }

    @Test
    fun `compositeSourceOver handles transparent base, zero-alpha guard, no-mask invert, and separate mask`() {
        // 3 pixels:
        // px 0: transparent base + transparent overlay -> must produce (0, 0, 0, 0)
        // px 1: transparent blue base (a=128) + transparent red overlay (a=128)
        // px 2: opaque green base + opaque blue overlay
        val base = byteArrayOf(
            0, 0, 0, 0,
            0, 0, 255.toByte(), 128.toByte(),
            0, 255.toByte(), 0, 255.toByte(),
        )
        val overlay = byteArrayOf(
            200.toByte(), 100, 50, 0,
            255.toByte(), 0, 0, 128.toByte(),
            0, 0, 255.toByte(), 255.toByte(),
        )
        val out = StillImageCompositor.compositeSourceOver(
            width = 3,
            height = 1,
            baseRgba = base,
            overlayRgba = overlay,
            mask = null,
            invertOverlayAlphaWhenNoMask = false,
        )
        // px 0: zero-alpha guard outputs transparent black
        assertArrayEquals(byteArrayOf(0, 0, 0, 0), out.sliceArray(0 until 4))
        // px 1: outA = 0.502 + 0.502*(1-0.502) ~= 0.752 -> ~192; R > B
        val outA1 = out[7].toInt() and 0xFF
        assertTrue("Expected outA1 around 192, got $outA1", outA1 in 188..196)
        assertTrue((out[4].toInt() and 0xFF) > (out[6].toInt() and 0xFF))
        // px 2: opaque blue replaces opaque green
        assertArrayEquals(byteArrayOf(0, 0, 255.toByte(), 255.toByte()), out.sliceArray(8 until 12))

        // No-mask invert: transparent overlay at px 0 becomes opaque overlay color (200, 100, 50, 255)
        val outInverted = StillImageCompositor.compositeSourceOver(
            width = 3,
            height = 1,
            baseRgba = base,
            overlayRgba = overlay,
            mask = null,
            invertOverlayAlphaWhenNoMask = true,
        )
        assertArrayEquals(
            byteArrayOf(200.toByte(), 100, 50, 255.toByte()),
            outInverted.sliceArray(0 until 4),
        )

        // Separate mask: mask weights [0, 0, 0] keeps base image unchanged
        val zeroMask = ForegroundMask(3, 1, byteArrayOf(0, 0, 0))
        val outMaskedZero = StillImageCompositor.compositeSourceOver(
            width = 3,
            height = 1,
            baseRgba = base,
            overlayRgba = overlay,
            mask = zeroMask,
            invertOverlayAlphaWhenNoMask = false,
        )
        assertArrayEquals(base, outMaskedZero)
    }
}

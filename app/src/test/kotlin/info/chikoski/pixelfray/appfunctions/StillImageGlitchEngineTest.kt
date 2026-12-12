package info.chikoski.pixelfray.appfunctions

import info.chikoski.pixelfray.PngFilterOption
import info.chikoski.pixelfray.RecipePresets
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.awt.image.BufferedImage
import java.io.ByteArrayInputStream
import javax.imageio.ImageIO

class StillImageGlitchEngineTest {
    private val invertRecipe = """
        filters:
          - type: Invert
    """.trimIndent()

    private val replaceRecipe = """
        filters:
          - type: Replace
            magnitude: 0.35
    """.trimIndent()

    private fun decodePng(pngBytes: ByteArray): BufferedImage =
        ImageIO.read(ByteArrayInputStream(pngBytes))
            ?: error("Failed to decode PNG bytes (${pngBytes.size} bytes)")

    private fun pngIhdrColorType(pngBytes: ByteArray): Int {
        // PNG signature (8) + length (4) + "IHDR" (4) + width (4) + height (4) + bitDepth (1) = index 25
        assertTrue("Expected PNG bytes >= 26", pngBytes.size >= 26)
        assertEquals('I'.code.toByte(), pngBytes[12])
        assertEquals('H'.code.toByte(), pngBytes[13])
        assertEquals('D'.code.toByte(), pngBytes[14])
        assertEquals('R'.code.toByte(), pngBytes[15])
        return pngBytes[25].toInt() and 0xFF
    }

    private fun makeTestRgba(width: Int, height: Int, withTransparency: Boolean): ByteArray {
        val rgba = ByteArray(width * height * 4)
        for (y in 0 until height) {
            for (x in 0 until width) {
                val i = (y * width + x) * 4
                rgba[i] = ((x * 13 + y * 5) % 256).toByte()
                rgba[i + 1] = ((x * 7 + y * 17) % 256).toByte()
                rgba[i + 2] = ((x * 3 + y * 23) % 256).toByte()
                rgba[i + 3] = if (withTransparency && x < width / 2) 0 else 255.toByte()
            }
        }
        return rgba
    }

    @Test
    fun `availablePngFilters and GlitchCatalogBuilder produce valid YAML examples`() = runBlocking {
        val engine = StillImageGlitchEngine()
        val filters = engine.availablePngFilters()
        assertTrue(filters.size >= 15)

        val entries = GlitchCatalogBuilder.buildFilters(filters)
        assertEquals(filters.size, entries.size)
        val pixelSort = entries.first { it.name == "pixel-sort" }
        assertTrue(pixelSort.requiresUnfilteredRegenerate)
        assertTrue(pixelSort.yamlExample.contains("Regenerate"))

        val rgba = makeTestRgba(16, 16, withTransparency = false)
        for (entry in entries) {
            val out = engine.applyGlitch(
                width = 16,
                height = 16,
                rgba = rgba,
                recipeYaml = entry.yamlExample,
                seed = 42uL,
                filterOption = PngFilterOption.PAETH,
                alphaMode = AlphaGlitchMode.PRESERVE_ALPHA,
            )
            assertTrue("Expected valid PNG for ${entry.name}", out.pngBytes.size > 32)
        }
    }

    @Test
    fun `applyGlitch preserve_alpha fast path emits RGB color type 2 on opaque image`() = runBlocking {
        val engine = StillImageGlitchEngine()
        val rgba = makeTestRgba(24, 24, withTransparency = false)
        val out = engine.applyGlitch(
            width = 24,
            height = 24,
            rgba = rgba,
            recipeYaml = invertRecipe,
            seed = 7uL,
            filterOption = PngFilterOption.NONE,
            alphaMode = AlphaGlitchMode.PRESERVE_ALPHA,
        )
        assertEquals("Opaque preserve_alpha should emit PNG color type 2 (RGB)", 2, pngIhdrColorType(out.pngBytes))
        val decoded = decodePng(out.pngBytes)
        assertEquals(24, decoded.width)
        assertEquals(24, decoded.height)
        for (y in 0 until 24) {
            for (x in 0 until 24) {
                val argb = decoded.getRGB(x, y)
                val alpha = (argb ushr 24) and 0xFF
                assertEquals(255, alpha)
                val idx = (y * 24 + x) * 4
                val origR = rgba[idx].toInt() and 0xFF
                val outR = (argb ushr 16) and 0xFF
                assertEquals(255 - origR, outR)
            }
        }
    }

    @Test
    fun `applyGlitch preserve_alpha restores original alpha while glitch_rgba emits RGBA and mutates alpha`() = runBlocking {
        val engine = StillImageGlitchEngine()
        val rgba = makeTestRgba(24, 24, withTransparency = true)

        val preserved = engine.applyGlitch(
            width = 24,
            height = 24,
            rgba = rgba,
            recipeYaml = invertRecipe,
            seed = 11uL,
            filterOption = PngFilterOption.NONE,
            alphaMode = AlphaGlitchMode.PRESERVE_ALPHA,
        )
        assertEquals("Transparent preserve_alpha should emit PNG color type 6 (RGBA)", 6, pngIhdrColorType(preserved.pngBytes))
        val decodedPreserved = decodePng(preserved.pngBytes)
        assertTrue(decodedPreserved.colorModel.hasAlpha())
        for (y in 0 until 24) {
            for (x in 0 until 24) {
                val argb = decodedPreserved.getRGB(x, y)
                val expectedAlpha = rgba[(y * 24 + x) * 4 + 3].toInt() and 0xFF
                val actualAlpha = (argb ushr 24) and 0xFF
                assertEquals("Alpha mismatch at ($x,$y)", expectedAlpha, actualAlpha)
            }
        }

        val directRgba = engine.applyGlitch(
            width = 24,
            height = 24,
            rgba = rgba,
            recipeYaml = replaceRecipe,
            seed = 42uL,
            filterOption = PngFilterOption.PAETH,
            alphaMode = AlphaGlitchMode.GLITCH_RGBA,
        )
        assertEquals("glitch_rgba should emit PNG color type 6 (RGBA)", 6, pngIhdrColorType(directRgba.pngBytes))
        val decodedDirect = decodePng(directRgba.pngBytes)
        assertEquals(24, decodedDirect.width)
        assertEquals(24, decodedDirect.height)
        var alphaChangedCount = 0
        for (y in 0 until 24) {
            for (x in 0 until 24) {
                val expectedAlpha = rgba[(y * 24 + x) * 4 + 3].toInt() and 0xFF
                val actualAlpha = (decodedDirect.getRGB(x, y) ushr 24) and 0xFF
                if (actualAlpha != expectedAlpha) {
                    alphaChangedCount++
                }
            }
        }
        assertTrue("Expected glitch_rgba with Replace to mutate at least one alpha pixel", alphaChangedCount > 0)
    }

    @Test
    fun `applyMaskedGlitch supports foreground, background, invertMask, transparent base, and aspect ratio check`() = runBlocking {
        val engine = StillImageGlitchEngine()
        val base = makeTestRgba(20, 20, withTransparency = false)
        val mask = ByteArray(10 * 10 * 4) { idx ->
            val px = idx / 4
            val x = px % 10
            val channel = idx % 4
            if (channel == 3 || x >= 5) 0xFF.toByte() else 0
        }

        val fgOut = engine.applyMaskedGlitch(
            baseWidth = 20,
            baseHeight = 20,
            baseRgba = base,
            maskWidth = 10,
            maskHeight = 10,
            maskRgba = mask,
            target = MaskTarget.FOREGROUND,
            maskSource = MaskSourceMode.AUTO,
            invertMask = false,
            recipeYaml = invertRecipe,
            seed = 42uL,
            filterOption = PngFilterOption.NONE,
        )
        assertEquals(2, pngIhdrColorType(fgOut.pngBytes))
        assertEquals(MaskSourceMode.LUMINANCE, fgOut.resolvedMaskSource)
        assertEquals(MaskTarget.FOREGROUND, fgOut.resolvedTarget)
        val decodedFg = decodePng(fgOut.pngBytes)
        for (y in 0 until 20) {
            val idxLeft = (y * 20) * 4
            assertEquals(base[idxLeft].toInt() and 0xFF, (decodedFg.getRGB(0, y) ushr 16) and 0xFF)
            val idxRight = (y * 20 + 19) * 4
            assertEquals(255 - (base[idxRight].toInt() and 0xFF), (decodedFg.getRGB(19, y) ushr 16) and 0xFF)
        }

        // BACKGROUND target + invertMask=true flips mask twice, behaving like FOREGROUND
        val bgInverted = engine.applyMaskedGlitch(
            baseWidth = 20,
            baseHeight = 20,
            baseRgba = base,
            maskWidth = 10,
            maskHeight = 10,
            maskRgba = mask,
            target = MaskTarget.BACKGROUND,
            maskSource = MaskSourceMode.LUMINANCE,
            invertMask = true,
            recipeYaml = invertRecipe,
            seed = 42uL,
            filterOption = PngFilterOption.NONE,
        )
        val decodedBgInv = decodePng(bgInverted.pngBytes)
        for (y in 0 until 20) {
            val idxLeft = (y * 20) * 4
            assertEquals(base[idxLeft].toInt() and 0xFF, (decodedBgInv.getRGB(0, y) ushr 16) and 0xFF)
            val idxRight = (y * 20 + 19) * 4
            assertEquals(255 - (base[idxRight].toInt() and 0xFF), (decodedBgInv.getRGB(19, y) ushr 16) and 0xFF)
        }

        // Transparent base preserves alpha and emits RGBA color type 6
        val transparentBase = makeTestRgba(20, 20, withTransparency = true)
        val bgTransparent = engine.applyMaskedGlitch(
            baseWidth = 20,
            baseHeight = 20,
            baseRgba = transparentBase,
            maskWidth = 10,
            maskHeight = 10,
            maskRgba = mask,
            target = MaskTarget.BACKGROUND,
            maskSource = MaskSourceMode.AUTO,
            invertMask = false,
            recipeYaml = invertRecipe,
            seed = 42uL,
            filterOption = PngFilterOption.NONE,
        )
        assertEquals(6, pngIhdrColorType(bgTransparent.pngBytes))
        val decodedBgTrans = decodePng(bgTransparent.pngBytes)
        for (y in 0 until 20) {
            for (x in 0 until 20) {
                val expectedAlpha = transparentBase[(y * 20 + x) * 4 + 3].toInt() and 0xFF
                assertEquals(expectedAlpha, (decodedBgTrans.getRGB(x, y) ushr 24) and 0xFF)
            }
        }

        // Aspect ratio mismatch fails with InvalidArgument
        val badMask = makeTestRgba(10, 20, withTransparency = false)
        try {
            engine.applyMaskedGlitch(
                baseWidth = 20,
                baseHeight = 20,
                baseRgba = base,
                maskWidth = 10,
                maskHeight = 20,
                maskRgba = badMask,
                target = MaskTarget.BACKGROUND,
                maskSource = MaskSourceMode.AUTO,
                invertMask = false,
                recipeYaml = invertRecipe,
                seed = 42uL,
                filterOption = PngFilterOption.NONE,
            )
            fail("Expected StillImageException on aspect ratio mismatch")
        } catch (e: StillImageException) {
            assertTrue(e.error is StillImageError.InvalidArgument)
        }
    }

    @Test
    fun `compositeImages handles resizing, transparent base, invertMask, and luminance error`() = runBlocking {
        val engine = StillImageGlitchEngine()
        // 8x8 transparent base: left half transparent, right half opaque green
        val transparentBase = ByteArray(8 * 8 * 4) { idx ->
            val x = (idx / 4) % 8
            when (idx % 4) {
                1 -> 255.toByte()
                3 -> if (x < 4) 0 else 255.toByte()
                else -> 0
            }
        }
        // 4x4 red overlay (1:1 aspect ratio, needs resize to 8x8): left half transparent, right half opaque red
        val smallOverlay = ByteArray(4 * 4 * 4) { idx ->
            val x = (idx / 4) % 4
            when (idx % 4) {
                0 -> 255.toByte()
                3 -> if (x < 2) 0 else 255.toByte()
                else -> 0
            }
        }

        // Without mask on transparent base -> left stays transparent (color type 6), right becomes opaque red
        val composited = engine.compositeImages(
            baseWidth = 8,
            baseHeight = 8,
            baseRgba = transparentBase,
            overlayWidth = 4,
            overlayHeight = 4,
            overlayRgba = smallOverlay,
            maskWidth = null,
            maskHeight = null,
            maskRgba = null,
            maskSource = MaskSourceMode.AUTO,
            invertMask = false,
        )
        assertEquals(6, pngIhdrColorType(composited.pngBytes))
        val decoded = decodePng(composited.pngBytes)
        assertEquals(0, (decoded.getRGB(0, 4) ushr 24) and 0xFF)
        assertEquals(0xFFFF0000.toInt(), decoded.getRGB(7, 4))

        // With separate 4x4 grayscale mask and invertMask = true on opaque green base
        val opaqueGreenBase = ByteArray(8 * 8 * 4) { idx ->
            if (idx % 4 == 1 || idx % 4 == 3) 255.toByte() else 0
        }
        val opaqueRedOverlay = ByteArray(4 * 4 * 4) { idx ->
            if (idx % 4 == 0 || idx % 4 == 3) 255.toByte() else 0
        }
        // Mask has left half black (0), right half white (255); invertMask=true turns left=255, right=0
        val smallMask = ByteArray(4 * 4 * 4) { idx ->
            val x = (idx / 4) % 4
            if (idx % 4 == 3 || x >= 2) 255.toByte() else 0
        }
        val maskedInverted = engine.compositeImages(
            baseWidth = 8,
            baseHeight = 8,
            baseRgba = opaqueGreenBase,
            overlayWidth = 4,
            overlayHeight = 4,
            overlayRgba = opaqueRedOverlay,
            maskWidth = 4,
            maskHeight = 4,
            maskRgba = smallMask,
            maskSource = MaskSourceMode.AUTO,
            invertMask = true,
        )
        assertEquals(2, pngIhdrColorType(maskedInverted.pngBytes))
        assertEquals(MaskSourceMode.LUMINANCE, maskedInverted.resolvedMaskSource)
        val decodedMaskedInv = decodePng(maskedInverted.pngBytes)
        assertEquals(0xFFFF0000.toInt(), decodedMaskedInv.getRGB(0, 4))
        assertEquals(0xFF00FF00.toInt(), decodedMaskedInv.getRGB(7, 4))

        try {
            engine.compositeImages(
                baseWidth = 8,
                baseHeight = 8,
                baseRgba = opaqueGreenBase,
                overlayWidth = 4,
                overlayHeight = 4,
                overlayRgba = smallOverlay,
                maskWidth = null,
                maskHeight = null,
                maskRgba = null,
                maskSource = MaskSourceMode.LUMINANCE,
                invertMask = false,
            )
            fail("Expected InvalidArgument for LUMINANCE when maskRgba is null")
        } catch (e: StillImageException) {
            assertTrue(e.error is StillImageError.InvalidArgument)
        }
    }

    @Test
    fun `invalid recipe, memory cap overflow, mutex serialization, and cancellation behave safely`() = runBlocking {
        val engine = StillImageGlitchEngine()
        val rgba = makeTestRgba(16, 16, withTransparency = false)

        try {
            engine.applyGlitch(
                width = 16,
                height = 16,
                rgba = rgba,
                recipeYaml = "filters: [ { type: NoSuchFilter } ]",
                seed = 1uL,
                filterOption = PngFilterOption.NONE,
                alphaMode = AlphaGlitchMode.PRESERVE_ALPHA,
            )
            fail("Expected InvalidArgument for invalid recipe")
        } catch (e: StillImageException) {
            assertTrue(e.error is StillImageError.InvalidArgument)
        }

        try {
            engine.applyGlitch(
                width = 16,
                height = 16,
                rgba = rgba,
                recipeYaml = invertRecipe,
                seed = 1uL,
                filterOption = PngFilterOption.NONE,
                alphaMode = AlphaGlitchMode.PRESERVE_ALPHA,
                memoryClassMb = 0,
            )
            fail("Expected InvalidArgument for zero memoryClassMb")
        } catch (e: StillImageException) {
            assertTrue(e.error is StillImageError.InvalidArgument)
        }

        // Cancelled job exits via CancellationException and leaves engine usable for subsequent calls
        val started = CompletableDeferred<Unit>()
        val completionCause = CompletableDeferred<Throwable?>()
        val job = launch(Dispatchers.Default) {
            started.complete(Unit)
            repeat(50) {
                engine.applyGlitch(
                    width = 16,
                    height = 16,
                    rgba = rgba,
                    recipeYaml = RecipePresets.curated.first().yaml,
                    seed = it.toULong(),
                    filterOption = PngFilterOption.PAETH,
                    alphaMode = AlphaGlitchMode.PRESERVE_ALPHA,
                )
            }
        }
        job.invokeOnCompletion { cause -> completionCause.complete(cause) }
        started.await()
        job.cancel()
        val thrown = completionCause.await()
        assertTrue(thrown == null || thrown is CancellationException)

        val outputs = (0 until 4).map { idx ->
            async(Dispatchers.Default) {
                engine.applyGlitch(
                    width = 16,
                    height = 16,
                    rgba = rgba,
                    recipeYaml = RecipePresets.curated[idx % RecipePresets.curated.size].yaml,
                    seed = idx.toULong(),
                    filterOption = PngFilterOption.PAETH,
                    alphaMode = AlphaGlitchMode.PRESERVE_ALPHA,
                )
            }
        }.awaitAll()
        assertEquals(4, outputs.size)
        assertFalse(outputs.any { it.pngBytes.isEmpty() })
    }
}

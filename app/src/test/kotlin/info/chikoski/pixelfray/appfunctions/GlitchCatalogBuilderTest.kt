package info.chikoski.pixelfray.appfunctions

import info.chikoski.pixelfray.RecipePresets
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class GlitchCatalogBuilderTest {
    @Test
    fun `wire enum parsers accept canonical values and reject invalid variants`() {
        assertEquals(StillImageFilterStrategy.ADAPTIVE_FAST, StillImageFilterStrategy.fromWireValue("adaptive-fast"))
        assertEquals(AlphaGlitchMode.PRESERVE_ALPHA, AlphaGlitchMode.fromWireValue("preserve_alpha"))
        assertEquals(MaskTarget.BACKGROUND, MaskTarget.fromWireValue("background"))
        assertEquals(MaskSourceMode.LUMINANCE, MaskSourceMode.fromWireValue("luminance"))

        try {
            StillImageFilterStrategy.fromWireValue("adaptive_fast")
            fail("Expected InvalidArgument for underscore adaptive_fast")
        } catch (e: StillImageException) {
            assertTrue(e.error is StillImageError.InvalidArgument)
        }
    }

    @Test
    fun `RecipeResolution resolves defaults, presets, yaml, and rejects invalid combinations`() {
        val defaultResolved = RecipeResolution.resolve(presetId = null, recipeYaml = null, seed = 42L)
        assertEquals(RecipePresets.curated.first().id, defaultResolved.appliedPresetId)
        assertEquals(42uL, defaultResolved.seed)

        val customResolved = RecipeResolution.resolve(presetId = null, recipeYaml = "filters:\n  - type: Invert", seed = 0L)
        assertNull(customResolved.appliedPresetId)
        assertEquals(0uL, customResolved.seed)

        try {
            RecipeResolution.resolve(presetId = "rgb_drift", recipeYaml = "filters:\n  - type: Invert", seed = 1L)
            fail("Expected InvalidArgument when both presetId and recipeYaml are given")
        } catch (e: StillImageException) {
            assertTrue(e.error is StillImageError.InvalidArgument)
        }

        try {
            RecipeResolution.resolve(presetId = "unknown_preset", recipeYaml = null, seed = 1L)
            fail("Expected InvalidArgument for unknown preset")
        } catch (e: StillImageException) {
            assertTrue(e.error is StillImageError.InvalidArgument)
        }

        try {
            RecipeResolution.resolve(presetId = null, recipeYaml = "   \n\t ", seed = 1L)
            fail("Expected InvalidArgument for blank recipeYaml")
        } catch (e: StillImageException) {
            assertTrue(e.error is StillImageError.InvalidArgument)
        }

        try {
            RecipeResolution.resolve(presetId = null, recipeYaml = null, seed = -1L)
            fail("Expected InvalidArgument for negative seed")
        } catch (e: StillImageException) {
            assertTrue(e.error is StillImageError.InvalidArgument)
        }
    }

    @Test
    fun `StillImagePixelLimits enforces pixel limit, scanline byte limit, and memoryClass budget`() {
        // Passes under generous memoryClass
        StillImagePixelLimits.validateDimensions(width = 1920, height = 1080, memoryClassMb = 256, imageCount = 1)

        // Exact WASM_MAX_PIXELS (8000x8000 = 64_000_000) passes with generous memoryClass, +1 fails
        StillImagePixelLimits.validateDimensions(width = 8000, height = 8000, memoryClassMb = 65_536, imageCount = 1)
        try {
            StillImagePixelLimits.validateDimensions(width = 64_000_001, height = 1, memoryClassMb = 65_536, imageCount = 1)
            fail("Expected WASM_MAX_PIXELS rejection")
        } catch (e: StillImageException) {
            assertTrue(e.error is StillImageError.InvalidArgument)
        }

        // Scanline limit exact boundary: (1*4 + 1) * 53_687_091 = 268,435,455 <= 268,435,456 passes
        StillImagePixelLimits.validateDimensions(
            width = 1,
            height = 53_687_091,
            memoryClassMb = 65_536,
            imageCount = 1,
        )

        // Scanline limit edge case: 1x53_687_092 has < 64M pixels, but (1*4 + 1) * 53_687_092 = 268,435,460 > 268,435,456
        try {
            StillImagePixelLimits.validateDimensions(
                width = 1,
                height = 53_687_092,
                memoryClassMb = 65_536,
                imageCount = 1,
            )
            fail("Expected scanline byte limit rejection")
        } catch (e: StillImageException) {
            assertTrue(e.error is StillImageError.InvalidArgument)
        }

        // Multi-image budget is strictly smaller than single-image budget
        val singleBudget = StillImagePixelLimits.computeSafePixelBudget(memoryClassMb = 256, imageCount = 1)
        val tripleBudget = StillImagePixelLimits.computeSafePixelBudget(memoryClassMb = 256, imageCount = 3)
        assertTrue(tripleBudget < singleBudget)
    }

    @Test
    fun `GlitchCatalogBuilder exposes all curated presets`() {
        val presets = GlitchCatalogBuilder.buildPresets()
        assertEquals(RecipePresets.curated.size, presets.size)
        assertEquals("rgb_drift", presets.first().id)
    }
}

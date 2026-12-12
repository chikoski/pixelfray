package info.chikoski.pixelfray.appfunctions

import androidx.appfunctions.metadata.AppFunctionObjectTypeMetadata
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AppFunctionInventoryContractTest {
    @Test
    fun `generated AppFunctionService exposes all 5 expected function IDs and schema metadata`() {
        assertEquals(
            "info.chikoski.pixelfray.appfunctions.BasePixelfrayAppFunctionService#listGlitchPresets",
            PixelfrayAppFunctionService.FUNCTION_ID_LIST_GLITCH_PRESETS,
        )
        assertEquals(
            "info.chikoski.pixelfray.appfunctions.BasePixelfrayAppFunctionService#listGlitchFilters",
            PixelfrayAppFunctionService.FUNCTION_ID_LIST_GLITCH_FILTERS,
        )
        assertEquals(
            "info.chikoski.pixelfray.appfunctions.BasePixelfrayAppFunctionService#applyGlitch",
            PixelfrayAppFunctionService.FUNCTION_ID_APPLY_GLITCH,
        )
        assertEquals(
            "info.chikoski.pixelfray.appfunctions.BasePixelfrayAppFunctionService#applyMaskedGlitch",
            PixelfrayAppFunctionService.FUNCTION_ID_APPLY_MASKED_GLITCH,
        )
        assertEquals(
            "info.chikoski.pixelfray.appfunctions.BasePixelfrayAppFunctionService#compositeGlitchedImage",
            PixelfrayAppFunctionService.FUNCTION_ID_COMPOSITE_GLITCHED_IMAGE,
        )

        val inventory = `$BasePixelfrayAppFunctionService_AppFunctionInventory`()
        assertEquals(
            setOf(
                PixelfrayAppFunctionService.FUNCTION_ID_LIST_GLITCH_PRESETS,
                PixelfrayAppFunctionService.FUNCTION_ID_LIST_GLITCH_FILTERS,
                PixelfrayAppFunctionService.FUNCTION_ID_APPLY_GLITCH,
                PixelfrayAppFunctionService.FUNCTION_ID_APPLY_MASKED_GLITCH,
                PixelfrayAppFunctionService.FUNCTION_ID_COMPOSITE_GLITCHED_IMAGE,
            ),
            inventory.functionIdToMetadataMap.keys,
        )

        val applyParamsObj = inventory.componentsMetadata.dataTypes[
            "info.chikoski.pixelfray.appfunctions.ApplyGlitchParams",
        ] as AppFunctionObjectTypeMetadata
        assertTrue(applyParamsObj.properties.getValue("seed").isNullable)
        assertFalse(applyParamsObj.required.contains("seed"))

        val applyMaskedObj = inventory.componentsMetadata.dataTypes[
            "info.chikoski.pixelfray.appfunctions.ApplyMaskedGlitchParams",
        ] as AppFunctionObjectTypeMetadata
        assertTrue(applyMaskedObj.properties.getValue("seed").isNullable)
        assertFalse(applyMaskedObj.required.contains("seed"))

        val filterItemObj = inventory.componentsMetadata.dataTypes[
            "info.chikoski.pixelfray.appfunctions.GlitchFilterItem",
        ] as AppFunctionObjectTypeMetadata
        assertTrue(filterItemObj.properties.containsKey("yamlExample"))
        assertTrue(filterItemObj.properties.containsKey("requiresUnfilteredRegenerate"))
    }
}

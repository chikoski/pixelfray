package info.chikoski.pixelfray.appfunctions

import info.chikoski.pixelfray.EffectTargetPass
import info.chikoski.pixelfray.PngFilterOption
import info.chikoski.pixelfray.RecipePresets
import info.chikoski.pixelfray.pngglitch.exports.chikoski.png_glitch.glitch.FilterInfo
import info.chikoski.pixelfray.pngglitch.exports.chikoski.png_glitch.glitch.ParamKind

enum class StillImageFilterStrategy(
    val wireValue: String,
    val option: PngFilterOption,
) {
    PAETH("paeth", PngFilterOption.PAETH),
    SUB("sub", PngFilterOption.SUB),
    UP("up", PngFilterOption.UP),
    AVERAGE("average", PngFilterOption.AVERAGE),
    NONE("none", PngFilterOption.NONE),
    ADAPTIVE_FAST("adaptive-fast", PngFilterOption.ADAPTIVE_FAST),
    ;

    companion object {
        fun fromWireValue(raw: String): StillImageFilterStrategy =
            entries.firstOrNull { it.wireValue == raw }
                ?: throw StillImageException(
                    StillImageError.InvalidArgument(
                        "Unsupported pngFilterStrategy '$raw'. Expected one of: ${entries.joinToString { it.wireValue }}",
                    ),
                )
    }
}

enum class AlphaGlitchMode(val wireValue: String) {
    PRESERVE_ALPHA("preserve_alpha"),
    GLITCH_RGBA("glitch_rgba"),
    ;

    companion object {
        fun fromWireValue(raw: String): AlphaGlitchMode =
            entries.firstOrNull { it.wireValue == raw }
                ?: throw StillImageException(
                    StillImageError.InvalidArgument(
                        "Unsupported alphaMode '$raw'. Expected one of: ${entries.joinToString { it.wireValue }}",
                    ),
                )
    }
}

enum class MaskTarget(
    val wireValue: String,
    val pass: EffectTargetPass,
) {
    FOREGROUND("foreground", EffectTargetPass.FOREGROUND),
    BACKGROUND("background", EffectTargetPass.BACKGROUND),
    ;

    companion object {
        fun fromWireValue(raw: String): MaskTarget =
            entries.firstOrNull { it.wireValue == raw }
                ?: throw StillImageException(
                    StillImageError.InvalidArgument(
                        "Unsupported target '$raw'. Expected one of: ${entries.joinToString { it.wireValue }}",
                    ),
                )
    }
}

enum class MaskSourceMode(val wireValue: String) {
    AUTO("auto"),
    ALPHA("alpha"),
    LUMINANCE("luminance"),
    ;

    companion object {
        fun fromWireValue(raw: String): MaskSourceMode =
            entries.firstOrNull { it.wireValue == raw }
                ?: throw StillImageException(
                    StillImageError.InvalidArgument(
                        "Unsupported maskSource '$raw'. Expected one of: ${entries.joinToString { it.wireValue }}",
                    ),
                )
    }
}

sealed interface StillImageError {
    val message: String

    data class InvalidArgument(override val message: String) : StillImageError
    data class PermissionDenied(override val message: String) : StillImageError
    data class NotFound(override val message: String) : StillImageError
    data class InternalError(override val message: String) : StillImageError
}

class StillImageException(
    val error: StillImageError,
    cause: Throwable? = null,
) : RuntimeException(error.message, cause)

object StillImagePixelLimits {
    const val WASM_MAX_PIXELS: Long = 64_000_000L
    const val WASM_MAX_SCANLINE_BYTES: Long = 268_435_456L
    const val DEFAULT_MEMORY_CLASS_MB: Int = 256
    private const val BASE_HEAP_BYTES_PER_PIXEL: Long = 36L
    private const val EXTRA_IMAGE_BYTES_PER_PIXEL: Long = 8L

    fun computeSafePixelBudget(memoryClassMb: Int, imageCount: Int = 1): Long {
        if (memoryClassMb <= 0) {
            throw StillImageException(
                StillImageError.InvalidArgument("Invalid memoryClassMb: $memoryClassMb"),
            )
        }
        val clampedCount = imageCount.coerceIn(1, 4)
        val perPixelBytes = BASE_HEAP_BYTES_PER_PIXEL + (clampedCount - 1) * EXTRA_IMAGE_BYTES_PER_PIXEL
        val usableHeapBytes = (memoryClassMb.toLong() * 1024L * 1024L * 3L) / 4L
        return (usableHeapBytes / perPixelBytes).coerceIn(1L, WASM_MAX_PIXELS)
    }

    fun validateDimensions(
        width: Int,
        height: Int,
        memoryClassMb: Int = DEFAULT_MEMORY_CLASS_MB,
        imageCount: Int = 1,
    ) {
        if (width <= 0 || height <= 0) {
            throw StillImageException(
                StillImageError.InvalidArgument("Invalid image dimensions ${width}x$height"),
            )
        }
        val pixelCount = width.toLong() * height.toLong()
        if (pixelCount > WASM_MAX_PIXELS) {
            throw StillImageException(
                StillImageError.InvalidArgument(
                    "Image pixel count $pixelCount (${width}x$height) exceeds Wasm limit of $WASM_MAX_PIXELS",
                ),
            )
        }
        val scanlineBytes = (width.toLong() * 4L + 1L) * height.toLong()
        if (scanlineBytes > WASM_MAX_SCANLINE_BYTES) {
            throw StillImageException(
                StillImageError.InvalidArgument(
                    "Image scanline byte size $scanlineBytes (${width}x$height) exceeds Wasm limit of $WASM_MAX_SCANLINE_BYTES",
                ),
            )
        }
        val safeBudget = computeSafePixelBudget(memoryClassMb, imageCount)
        if (pixelCount > safeBudget) {
            throw StillImageException(
                StillImageError.InvalidArgument(
                    "Image pixel count $pixelCount (${width}x$height) exceeds safe memory budget $safeBudget for ${memoryClassMb}MB heap",
                ),
            )
        }
    }
}

data class ResolvedRecipe(
    val yaml: String,
    val seed: ULong,
    val appliedPresetId: String?,
)

object RecipeResolution {
    fun resolve(
        presetId: String?,
        recipeYaml: String?,
        seed: Long,
    ): ResolvedRecipe {
        if (seed < 0L) {
            throw StillImageException(
                StillImageError.InvalidArgument("seed must be >= 0, got $seed"),
            )
        }
        if (presetId != null && recipeYaml != null) {
            throw StillImageException(
                StillImageError.InvalidArgument("Specify either presetId or recipeYaml, not both"),
            )
        }
        if (recipeYaml != null) {
            if (recipeYaml.isBlank()) {
                throw StillImageException(
                    StillImageError.InvalidArgument("recipeYaml must not be blank"),
                )
            }
            return ResolvedRecipe(
                yaml = recipeYaml,
                seed = seed.toULong(),
                appliedPresetId = null,
            )
        }
        val targetId = presetId ?: RecipePresets.curated.first().id
        val preset = RecipePresets.curated.firstOrNull { it.id == targetId }
            ?: throw StillImageException(
                StillImageError.InvalidArgument(
                    "Unknown presetId '$targetId'. Available presets: ${RecipePresets.curated.joinToString { it.id }}",
                ),
            )
        return ResolvedRecipe(
            yaml = preset.yaml,
            seed = seed.toULong(),
            appliedPresetId = preset.id,
        )
    }
}

data class PresetCatalogEntry(
    val id: String,
    val title: String,
    val subtitle: String,
    val yaml: String,
)

data class FilterParamSpec(
    val name: String,
    val kind: String,
    val min: Double?,
    val max: Double?,
    val defaultValue: String?,
    val choices: List<String>,
    val doc: String,
)

data class FilterCatalogEntry(
    val name: String,
    val yamlType: String,
    val doc: String,
    val yamlExample: String,
    val requiresUnfilteredRegenerate: Boolean,
    val params: List<FilterParamSpec>,
)

object GlitchCatalogBuilder {
    fun buildPresets(): List<PresetCatalogEntry> =
        RecipePresets.curated.map { preset ->
            PresetCatalogEntry(
                id = preset.id,
                title = preset.title,
                subtitle = preset.subtitle,
                yaml = preset.yaml,
            )
        }

    fun buildFilters(filters: List<FilterInfo>): List<FilterCatalogEntry> =
        filters.map { filter ->
            val defaults = RecipePresets.defaultParamsFor(filter)
            FilterCatalogEntry(
                name = filter.name,
                yamlType = filter.yamlType,
                doc = filter.doc,
                yamlExample = RecipePresets.buildSingleFilterYaml(filter, defaults),
                requiresUnfilteredRegenerate = filter.name in RecipePresets.PIXEL_DOMAIN_FILTERS,
                params = filter.params.map { param ->
                    FilterParamSpec(
                        name = param.name,
                        kind = when (param.kind) {
                            ParamKind.FLOAT -> "float"
                            ParamKind.INT -> "int"
                            ParamKind.ENUM -> "enum"
                            ParamKind.STRATEGY -> "strategy"
                        },
                        min = param.min,
                        max = param.max,
                        defaultValue = param.default,
                        choices = param.choices,
                        doc = param.doc,
                    )
                },
            )
        }
}

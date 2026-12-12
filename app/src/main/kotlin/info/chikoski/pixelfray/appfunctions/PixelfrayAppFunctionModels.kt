package info.chikoski.pixelfray.appfunctions

import android.net.Uri
import androidx.appfunctions.AppFunctionSerializable
import androidx.appfunctions.AppFunctionStringValueConstraint
import androidx.appfunctions.AppFunctionUriGrant

/**
 * Curated glitch preset definition for Pixelfray.
 */
@AppFunctionSerializable(isDescribedByKDoc = true)
data class GlitchPresetItem(
    /** Preset identifier passed to `applyGlitch` or `applyMaskedGlitch` as `presetId`. */
    val id: String,
    /** Human-readable preset title. */
    val title: String,
    /** Short description of the visual effect. */
    val subtitle: String,
    /** Complete YAML recipe string corresponding to this preset. */
    val yaml: String,
)

/**
 * Result of `listGlitchPresets`.
 */
@AppFunctionSerializable(isDescribedByKDoc = true)
data class GlitchPresetCatalogResult(
    /** List of curated Pixelfray glitch presets. */
    val presets: List<GlitchPresetItem>,
)

/**
 * Parameter specification for a PNG glitch filter.
 */
@AppFunctionSerializable(isDescribedByKDoc = true)
data class GlitchFilterParamInfo(
    /** Parameter key used in YAML recipes. */
    val name: String,
    /** Parameter type: `float`, `int`, `enum`, or `strategy`. */
    val kind: String,
    /** Inclusive minimum value when applicable. */
    val min: Double? = null,
    /** Inclusive maximum value when applicable. */
    val max: Double? = null,
    /** Default value encoded as string when applicable. */
    val defaultValue: String? = null,
    /** Allowed enum choices when `kind` is `enum`. */
    val choices: List<String> = emptyList(),
    /** Description of the parameter behavior. */
    val doc: String,
)

/**
 * Metadata and YAML usage example for a PNG-compatible glitch filter.
 */
@AppFunctionSerializable(isDescribedByKDoc = true)
data class GlitchFilterItem(
    /** Kebab-case filter name. */
    val name: String,
    /** PascalCase `type` name required inside YAML `filters` entries. */
    val yamlType: String,
    /** Description of what the filter does. */
    val doc: String,
    /** Valid single-filter YAML recipe example using default parameter values. */
    val yamlExample: String,
    /** True when the filter operates on raw pixels and requires `Regenerate` with `fixed: none` before it in Paeth sessions. */
    val requiresUnfilteredRegenerate: Boolean,
    /** Supported parameters for this filter. */
    val params: List<GlitchFilterParamInfo>,
)

/**
 * Result of `listGlitchFilters`.
 */
@AppFunctionSerializable(isDescribedByKDoc = true)
data class GlitchFilterCatalogResult(
    /** List of non-deprecated PNG-compatible glitch filters. */
    val filters: List<GlitchFilterItem>,
)

/**
 * Parameters for `applyGlitch`.
 */
@AppFunctionSerializable(isDescribedByKDoc = true)
data class ApplyGlitchParams(
    /** Content URI of the input image (`content://` scheme; PNG, JPEG, or WebP). */
    val imageUri: Uri,
    /** Optional curated preset ID from `listGlitchPresets`. Mutually exclusive with `recipeYaml`. Defaults to `rgb_drift` when both are omitted. */
    val presetId: String? = null,
    /** Optional custom YAML glitch recipe. Mutually exclusive with `presetId`. */
    val recipeYaml: String? = null,
    /** Non-negative deterministic RNG seed (`>= 0`). Defaults to `42` when omitted. */
    val seed: Long? = null,
    /** PNG prediction filter strategy (`paeth`, `sub`, `up`, `average`, `none`, or `adaptive-fast`). Defaults to `paeth` when omitted. */
    @property:AppFunctionStringValueConstraint(
        enumValues = ["paeth", "sub", "up", "average", "none", "adaptive-fast"],
    )
    val pngFilterStrategy: String? = null,
    /** Alpha channel handling (`preserve_alpha` glitches RGB and restores original alpha; `glitch_rgba` glitches all 4 channels). Defaults to `preserve_alpha` when omitted. */
    @property:AppFunctionStringValueConstraint(
        enumValues = ["preserve_alpha", "glitch_rgba"],
    )
    val alphaMode: String? = null,
    /** When true, also saves the output PNG to `Pictures/Pixelfray` via MediaStore. */
    val saveToGallery: Boolean = false,
)

/**
 * Parameters for `applyMaskedGlitch`.
 */
@AppFunctionSerializable(isDescribedByKDoc = true)
data class ApplyMaskedGlitchParams(
    /** Content URI of the base image whose resolution defines the output dimensions. */
    val baseImageUri: Uri,
    /** Content URI of the mask or transparent cutout image selecting the target region. */
    val maskImageUri: Uri,
    /** Optional curated preset ID from `listGlitchPresets`. Mutually exclusive with `recipeYaml`. Defaults to `rgb_drift` when both are omitted. */
    val presetId: String? = null,
    /** Optional custom YAML glitch recipe. Mutually exclusive with `presetId`. */
    val recipeYaml: String? = null,
    /** Region to glitch: `foreground` (high mask weight) or `background` (low mask weight). Defaults to `foreground` when omitted. */
    @property:AppFunctionStringValueConstraint(
        enumValues = ["foreground", "background"],
    )
    val target: String? = null,
    /** How mask weights are extracted: `auto` (alpha if transparent, else luminance), `alpha`, or `luminance`. Defaults to `auto` when omitted. */
    @property:AppFunctionStringValueConstraint(
        enumValues = ["auto", "alpha", "luminance"],
    )
    val maskSource: String? = null,
    /** When true, inverts mask weights (`255 - weight`). */
    val invertMask: Boolean = false,
    /** Non-negative deterministic RNG seed (`>= 0`). Defaults to `42` when omitted. */
    val seed: Long? = null,
    /** PNG prediction filter strategy (`paeth`, `sub`, `up`, `average`, `none`, or `adaptive-fast`). Defaults to `paeth` when omitted. */
    @property:AppFunctionStringValueConstraint(
        enumValues = ["paeth", "sub", "up", "average", "none", "adaptive-fast"],
    )
    val pngFilterStrategy: String? = null,
    /** When true, also saves the output PNG to `Pictures/Pixelfray` via MediaStore. */
    val saveToGallery: Boolean = false,
)

/**
 * Parameters for `compositeGlitchedImage`.
 */
@AppFunctionSerializable(isDescribedByKDoc = true)
data class CompositeGlitchedImageParams(
    /** Content URI of the base image whose resolution defines the output dimensions. */
    val baseImageUri: Uri,
    /** Content URI of the foreground/overlay image (for example, a glitched transparent cutout). */
    val overlayImageUri: Uri,
    /** Optional content URI of a separate mask image. When omitted, the overlay image alpha channel is used. */
    val maskImageUri: Uri? = null,
    /** How mask weights are extracted when `maskImageUri` is provided: `auto`, `alpha`, or `luminance`. Defaults to `auto` when omitted. */
    @property:AppFunctionStringValueConstraint(
        enumValues = ["auto", "alpha", "luminance"],
    )
    val maskSource: String? = null,
    /** When true, inverts the effective mask weights (or overlay alpha when `maskImageUri` is omitted). */
    val invertMask: Boolean = false,
    /** When true, also saves the output PNG to `Pictures/Pixelfray` via MediaStore. */
    val saveToGallery: Boolean = false,
)

/**
 * Output image result returned by `applyGlitch`, `applyMaskedGlitch`, and `compositeGlitchedImage`.
 */
@AppFunctionSerializable(isDescribedByKDoc = true)
data class GlitchImageResult(
    /** Content URI of the generated PNG stored in temporary AppFunctions cache. */
    val outputImageUri: Uri,
    /** Read permission grant for `outputImageUri` for the calling agent. */
    val uriGrant: AppFunctionUriGrant,
    /** Content URI in MediaStore `Pictures/Pixelfray` when `saveToGallery` was true, otherwise null. */
    val galleryImageUri: Uri? = null,
    /** Output image width in pixels. */
    val width: Int,
    /** Output image height in pixels. */
    val height: Int,
    /** Curated preset ID applied, or null for custom YAML / standalone compositing. */
    val appliedPresetId: String? = null,
    /** Resolved region target (`foreground` or `background`) for `applyMaskedGlitch`, otherwise null. */
    val resolvedTarget: String? = null,
    /** Resolved mask source (`alpha` or `luminance`) when applicable, otherwise null. */
    val resolvedMaskSource: String? = null,
    /** Total processing time in milliseconds. */
    val processingTimeMs: Long,
)

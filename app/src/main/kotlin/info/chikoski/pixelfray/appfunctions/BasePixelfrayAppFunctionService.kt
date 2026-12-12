package info.chikoski.pixelfray.appfunctions

import android.content.Intent
import androidx.annotation.RequiresApi
import androidx.appfunctions.AppFunctionAppUnknownException
import androidx.appfunctions.AppFunctionDeclaration
import androidx.appfunctions.AppFunctionException
import androidx.appfunctions.AppFunctionInvalidArgumentException
import androidx.appfunctions.AppFunctionPermissionRequiredException
import androidx.appfunctions.AppFunctionService
import androidx.appfunctions.AppFunctionServiceEntryPoint
import androidx.appfunctions.AppFunctionUriGrant
import info.chikoski.pixelfray.PngFilterOption
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * AppFunctions entry point exposing Pixelfray headless still-image glitch and compositing tools
 * in the dedicated `:appfunctions` process.
 */
@RequiresApi(36)
@AppFunctionServiceEntryPoint(
    serviceName = "PixelfrayAppFunctionService",
    appFunctionXmlFileName = "pixelfray_app_function_service",
)
abstract class BasePixelfrayAppFunctionService : AppFunctionService() {
    /**
     * Lists curated Pixelfray glitch presets with IDs, titles, descriptions, and YAML recipes.
     *
     * @return The curated preset catalog.
     */
    @AppFunctionDeclaration(isDescribedByKDoc = true)
    suspend fun listGlitchPresets(): GlitchPresetCatalogResult = runMapped {
        withContext(Dispatchers.Default) {
            val presets = GlitchCatalogBuilder.buildPresets().map { entry ->
                GlitchPresetItem(
                    id = entry.id,
                    title = entry.title,
                    subtitle = entry.subtitle,
                    yaml = entry.yaml,
                )
            }
            GlitchPresetCatalogResult(presets = presets)
        }
    }

    /**
     * Lists non-deprecated PNG-compatible glitch filters, parameter schemas, and YAML recipe examples.
     * Filters with `requiresUnfilteredRegenerate == true` must be preceded by a `Regenerate` step
     * with `fixed: none` when used in a Paeth session.
     *
     * @return The PNG glitch filter catalog.
     */
    @AppFunctionDeclaration(isDescribedByKDoc = true)
    suspend fun listGlitchFilters(): GlitchFilterCatalogResult = runMapped {
        withContext(Dispatchers.Default) {
            val rawFilters = engine.availablePngFilters()
            val items = GlitchCatalogBuilder.buildFilters(rawFilters).map { entry ->
                GlitchFilterItem(
                    name = entry.name,
                    yamlType = entry.yamlType,
                    doc = entry.doc,
                    yamlExample = entry.yamlExample,
                    requiresUnfilteredRegenerate = entry.requiresUnfilteredRegenerate,
                    params = entry.params.map { param ->
                        GlitchFilterParamInfo(
                            name = param.name,
                            kind = param.kind,
                            min = param.min,
                            max = param.max,
                            defaultValue = param.defaultValue,
                            choices = param.choices,
                            doc = param.doc,
                        )
                    },
                )
            }
            GlitchFilterCatalogResult(filters = items)
        }
    }

    /**
     * Applies a Pixelfray PNG glitch recipe to a single still image (`content://` URI) and returns
     * a PNG output URI with read permission granted.
     *
     * @param params Glitch parameters including input URI, preset or YAML recipe, and alpha mode.
     * @return Output PNG metadata and read permission grant.
     */
    @AppFunctionDeclaration(isDescribedByKDoc = true)
    suspend fun applyGlitch(params: ApplyGlitchParams): GlitchImageResult = runMapped {
        val startNanos = System.nanoTime()
        val resolved = RecipeResolution.resolve(
            presetId = params.presetId,
            recipeYaml = params.recipeYaml,
            seed = params.seed ?: DEFAULT_SEED,
        )
        val filterStrategy = StillImageFilterStrategy.fromWireValue(params.pngFilterStrategy ?: "paeth")
        val alphaMode = AlphaGlitchMode.fromWireValue(params.alphaMode ?: "preserve_alpha")
        val memoryClassMb = UriImageDecoder.resolveMemoryClassMb(this@BasePixelfrayAppFunctionService)

        val output = decodeAndGlitchSingle(
            params = params,
            resolved = resolved,
            filterOption = filterStrategy.option,
            alphaMode = alphaMode,
            memoryClassMb = memoryClassMb,
        )
        persistResult(
            output = output,
            saveToGallery = params.saveToGallery,
            appliedPresetId = resolved.appliedPresetId,
            startNanos = startNanos,
        )
    }

    /**
     * Applies a glitch recipe selectively to the foreground or background of `baseImageUri` using
     * a transparent cutout or grayscale mask from `maskImageUri`, preserving unglitched regions.
     *
     * @param params Masked glitch parameters including base image, mask image, target, and recipe.
     * @return Composited PNG output metadata and read permission grant.
     */
    @AppFunctionDeclaration(isDescribedByKDoc = true)
    suspend fun applyMaskedGlitch(params: ApplyMaskedGlitchParams): GlitchImageResult = runMapped {
        val startNanos = System.nanoTime()
        val resolved = RecipeResolution.resolve(
            presetId = params.presetId,
            recipeYaml = params.recipeYaml,
            seed = params.seed ?: DEFAULT_SEED,
        )
        val filterStrategy = StillImageFilterStrategy.fromWireValue(params.pngFilterStrategy ?: "paeth")
        val target = MaskTarget.fromWireValue(params.target ?: "foreground")
        val maskSource = MaskSourceMode.fromWireValue(params.maskSource ?: "auto")
        val memoryClassMb = UriImageDecoder.resolveMemoryClassMb(this@BasePixelfrayAppFunctionService)

        val output = decodeAndGlitchMasked(
            params = params,
            resolved = resolved,
            target = target,
            maskSource = maskSource,
            filterOption = filterStrategy.option,
            memoryClassMb = memoryClassMb,
        )
        persistResult(
            output = output,
            saveToGallery = params.saveToGallery,
            appliedPresetId = resolved.appliedPresetId,
            startNanos = startNanos,
        )
    }

    /**
     * Composites `overlayImageUri` onto `baseImageUri` using Porter-Duff Source-Over blending.
     * Uses `maskImageUri` weights when supplied, or the overlay image alpha channel otherwise.
     *
     * @param params Compositing parameters including base image, overlay image, and optional mask.
     * @return Composited PNG output metadata and read permission grant.
     */
    @AppFunctionDeclaration(isDescribedByKDoc = true)
    suspend fun compositeGlitchedImage(params: CompositeGlitchedImageParams): GlitchImageResult = runMapped {
        val startNanos = System.nanoTime()
        val maskSource = MaskSourceMode.fromWireValue(params.maskSource ?: "auto")
        if (params.maskImageUri == null && maskSource == MaskSourceMode.LUMINANCE) {
            throw StillImageException(
                StillImageError.InvalidArgument(
                    "maskSource 'luminance' requires maskImageUri; omit maskSource or pass 'auto'/'alpha' when maskImageUri is null",
                ),
            )
        }
        val memoryClassMb = UriImageDecoder.resolveMemoryClassMb(this@BasePixelfrayAppFunctionService)

        val output = decodeAndComposite(
            params = params,
            maskSource = maskSource,
            memoryClassMb = memoryClassMb,
        )
        persistResult(
            output = output,
            saveToGallery = params.saveToGallery,
            appliedPresetId = null,
            startNanos = startNanos,
        )
    }

    private suspend fun decodeAndGlitchSingle(
        params: ApplyGlitchParams,
        resolved: ResolvedRecipe,
        filterOption: PngFilterOption,
        alphaMode: AlphaGlitchMode,
        memoryClassMb: Int,
    ): StillImageOutput {
        val decoded = withContext(Dispatchers.IO) {
            UriImageDecoder.decodeContentUri(
                context = this@BasePixelfrayAppFunctionService,
                uri = params.imageUri,
                imageCount = 1,
                memoryClassMb = memoryClassMb,
            )
        }
        return withContext(Dispatchers.Default) {
            engine.applyGlitch(
                width = decoded.width,
                height = decoded.height,
                rgba = decoded.rgbaBytes,
                recipeYaml = resolved.yaml,
                seed = resolved.seed,
                filterOption = filterOption,
                alphaMode = alphaMode,
                memoryClassMb = memoryClassMb,
            )
        }
    }

    private suspend fun decodeAndGlitchMasked(
        params: ApplyMaskedGlitchParams,
        resolved: ResolvedRecipe,
        target: MaskTarget,
        maskSource: MaskSourceMode,
        filterOption: PngFilterOption,
        memoryClassMb: Int,
    ): StillImageOutput {
        val (baseImage, maskImage) = withContext(Dispatchers.IO) {
            val base = UriImageDecoder.decodeContentUri(
                context = this@BasePixelfrayAppFunctionService,
                uri = params.baseImageUri,
                imageCount = 2,
                memoryClassMb = memoryClassMb,
            )
            val mask = UriImageDecoder.decodeContentUri(
                context = this@BasePixelfrayAppFunctionService,
                uri = params.maskImageUri,
                imageCount = 2,
                memoryClassMb = memoryClassMb,
            )
            base to mask
        }
        return withContext(Dispatchers.Default) {
            engine.applyMaskedGlitch(
                baseWidth = baseImage.width,
                baseHeight = baseImage.height,
                baseRgba = baseImage.rgbaBytes,
                maskWidth = maskImage.width,
                maskHeight = maskImage.height,
                maskRgba = maskImage.rgbaBytes,
                target = target,
                maskSource = maskSource,
                invertMask = params.invertMask,
                recipeYaml = resolved.yaml,
                seed = resolved.seed,
                filterOption = filterOption,
                memoryClassMb = memoryClassMb,
            )
        }
    }

    private suspend fun decodeAndComposite(
        params: CompositeGlitchedImageParams,
        maskSource: MaskSourceMode,
        memoryClassMb: Int,
    ): StillImageOutput {
        val imageCount = if (params.maskImageUri != null) 3 else 2
        val (baseImage, overlayImage, maskImage) = withContext(Dispatchers.IO) {
            val base = UriImageDecoder.decodeContentUri(
                context = this@BasePixelfrayAppFunctionService,
                uri = params.baseImageUri,
                imageCount = imageCount,
                memoryClassMb = memoryClassMb,
            )
            val overlay = UriImageDecoder.decodeContentUri(
                context = this@BasePixelfrayAppFunctionService,
                uri = params.overlayImageUri,
                imageCount = imageCount,
                memoryClassMb = memoryClassMb,
            )
            val mask = params.maskImageUri?.let { maskUri ->
                UriImageDecoder.decodeContentUri(
                    context = this@BasePixelfrayAppFunctionService,
                    uri = maskUri,
                    imageCount = imageCount,
                    memoryClassMb = memoryClassMb,
                )
            }
            Triple(base, overlay, mask)
        }
        return withContext(Dispatchers.Default) {
            engine.compositeImages(
                baseWidth = baseImage.width,
                baseHeight = baseImage.height,
                baseRgba = baseImage.rgbaBytes,
                overlayWidth = overlayImage.width,
                overlayHeight = overlayImage.height,
                overlayRgba = overlayImage.rgbaBytes,
                maskWidth = maskImage?.width,
                maskHeight = maskImage?.height,
                maskRgba = maskImage?.rgbaBytes,
                maskSource = maskSource,
                invertMask = params.invertMask,
                memoryClassMb = memoryClassMb,
            )
        }
    }

    private suspend fun persistResult(
        output: StillImageOutput,
        saveToGallery: Boolean,
        appliedPresetId: String?,
        startNanos: Long,
    ): GlitchImageResult {
        val stored = withContext(Dispatchers.IO) {
            AppFunctionOutputStore.persistOutputPng(
                context = this@BasePixelfrayAppFunctionService,
                pngBytes = output.pngBytes,
                saveToGallery = saveToGallery,
            )
        }
        val elapsedMs = (System.nanoTime() - startNanos) / 1_000_000L
        return GlitchImageResult(
            outputImageUri = stored.outputUri,
            uriGrant = AppFunctionUriGrant(
                uri = stored.outputUri,
                modeFlags = Intent.FLAG_GRANT_READ_URI_PERMISSION,
            ),
            galleryImageUri = stored.galleryUri,
            width = output.width,
            height = output.height,
            appliedPresetId = appliedPresetId,
            resolvedTarget = output.resolvedTarget?.wireValue,
            resolvedMaskSource = output.resolvedMaskSource?.wireValue,
            processingTimeMs = elapsedMs,
        )
    }

    private suspend inline fun <T> runMapped(block: () -> T): T {
        return try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (e: AppFunctionException) {
            throw e
        } catch (e: StillImageException) {
            throw AppFunctionExceptionMapper.toAppFunctionException(e.error)
        } catch (e: SecurityException) {
            throw AppFunctionPermissionRequiredException(e.message ?: "Permission denied")
        } catch (e: IllegalArgumentException) {
            throw AppFunctionInvalidArgumentException(e.message ?: "Invalid argument")
        } catch (e: Exception) {
            throw AppFunctionAppUnknownException(e.message ?: "Unexpected error processing still image")
        }
    }

    companion object {
        const val DEFAULT_SEED: Long = 42L
        private val engine = StillImageGlitchEngine()
    }
}

package info.chikoski.pixelfray.appfunctions

import info.chikoski.pixelfray.FrameMaskCompositor
import info.chikoski.pixelfray.FrameTrace
import info.chikoski.pixelfray.PngFilterOption
import info.chikoski.pixelfray.pngglitch.PngglitchComponent
import info.chikoski.pixelfray.pngglitch.Session as WorldSession
import info.chikoski.pixelfray.pngglitch.WitResult
import info.chikoski.pixelfray.pngglitch.exports.chikoski.png_glitch.glitch.FilterInfo
import info.chikoski.pixelfray.pngglitch.exports.chikoski.png_glitch.glitch.Format
import info.chikoski.pixelfray.pngglitch.exports.chikoski.png_glitch.glitch.GlitchError
import info.chikoski.pixelfray.pngglitch.exports.chikoski.png_glitch.glitch.listFilters
import info.chikoski.pixelfray.pngglitch.exports.chikoski.png_glitch.glitch.validateRecipe
import info.chikoski.pixelfray.pngglitch.exports.chikoski.png_glitch.live.ColorType
import info.chikoski.pixelfray.pngglitch.exports.chikoski.png_glitch.live.Encoding
import info.chikoski.pixelfray.pngglitch.exports.chikoski.png_glitch.live.SeedMode
import info.chikoski.pixelfray.pngglitch.exports.chikoski.png_glitch.live.Session as LiveSession
import info.chikoski.pixelfray.pngglitch.openSession
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

data class StillImageOutput(
    val pngBytes: ByteArray,
    val width: Int,
    val height: Int,
    val resolvedTarget: MaskTarget? = null,
    val resolvedMaskSource: MaskSourceMode? = null,
)

/**
 * Headless still-image glitch and compositor engine isolated from the live camera [GlitchEngine]
 * and 3-stage preview pipeline. Serializes operations via [mutex] and opens/closes a bounded
 * per-call [WorldSession] and [LiveSession], closing [LiveSession] before [WorldSession].
 */
class StillImageGlitchEngine {
    private val mutex = Mutex()

    suspend fun availablePngFilters(): List<FilterInfo> = mutex.withLock {
        withWorldSession {
            listFilters().filter { info ->
                !info.deprecated && info.formats.contains(Format.PNG)
            }
        }
    }

    suspend fun applyGlitch(
        width: Int,
        height: Int,
        rgba: ByteArray,
        recipeYaml: String,
        seed: ULong,
        filterOption: PngFilterOption,
        alphaMode: AlphaGlitchMode,
        memoryClassMb: Int = StillImagePixelLimits.DEFAULT_MEMORY_CLASS_MB,
    ): StillImageOutput = mutex.withLock {
        validateRgbaInput(width, height, rgba, memoryClassMb, imageCount = 1)
        withWorldSession { worldSession ->
            validateRecipeOrThrow(worldSession, recipeYaml)
            when (alphaMode) {
                AlphaGlitchMode.PRESERVE_ALPHA -> {
                    if (!StillImageCompositor.hasTransparency(rgba)) {
                        val pngBytes = runSingleSessionSnapshot(
                            worldSession = worldSession,
                            width = width,
                            height = height,
                            rgba = rgba,
                            colorType = ColorType.RGB,
                            filterOption = filterOption,
                            recipeYaml = recipeYaml,
                            seed = seed,
                        )
                        StillImageOutput(pngBytes = pngBytes, width = width, height = height)
                    } else {
                        val alphaBackup = StillImageCompositor.extractAlphaChannel(rgba)
                        val glitchedRgba = runSingleSessionRenderRgba(
                            worldSession = worldSession,
                            width = width,
                            height = height,
                            rgba = rgba,
                            colorType = ColorType.RGB,
                            filterOption = filterOption,
                            recipeYaml = recipeYaml,
                            seed = seed,
                        )
                        StillImageCompositor.applyAlphaChannelInPlace(glitchedRgba, alphaBackup)
                        val pngBytes = encodePixelsToPng(
                            worldSession = worldSession,
                            width = width,
                            height = height,
                            rgba = glitchedRgba,
                            colorType = ColorType.RGBA,
                            filterOption = PngFilterOption.ADAPTIVE_FAST,
                        )
                        StillImageOutput(pngBytes = pngBytes, width = width, height = height)
                    }
                }
                AlphaGlitchMode.GLITCH_RGBA -> {
                    val pngBytes = runSingleSessionSnapshot(
                        worldSession = worldSession,
                        width = width,
                        height = height,
                        rgba = rgba,
                        colorType = ColorType.RGBA,
                        filterOption = filterOption,
                        recipeYaml = recipeYaml,
                        seed = seed,
                    )
                    StillImageOutput(pngBytes = pngBytes, width = width, height = height)
                }
            }
        }
    }

    suspend fun applyMaskedGlitch(
        baseWidth: Int,
        baseHeight: Int,
        baseRgba: ByteArray,
        maskWidth: Int,
        maskHeight: Int,
        maskRgba: ByteArray,
        target: MaskTarget,
        maskSource: MaskSourceMode,
        invertMask: Boolean,
        recipeYaml: String,
        seed: ULong,
        filterOption: PngFilterOption,
        memoryClassMb: Int = StillImagePixelLimits.DEFAULT_MEMORY_CLASS_MB,
    ): StillImageOutput = mutex.withLock {
        validateRgbaInput(baseWidth, baseHeight, baseRgba, memoryClassMb, imageCount = 2)
        validateRgbaInput(maskWidth, maskHeight, maskRgba, memoryClassMb, imageCount = 2)
        StillImageCompositor.validateAspectRatio(baseWidth, baseHeight, maskWidth, maskHeight)

        val extracted = StillImageCompositor.extractMask(
            width = maskWidth,
            height = maskHeight,
            rgba = maskRgba,
            mode = maskSource,
            invert = invertMask,
        )
        val resizedMask = StillImageCompositor.resizeMaskBilinear(
            mask = extracted.mask,
            targetWidth = baseWidth,
            targetHeight = baseHeight,
        )
        val baseHasTransparency = StillImageCompositor.hasTransparency(baseRgba)
        val alphaBackup = if (baseHasTransparency) StillImageCompositor.extractAlphaChannel(baseRgba) else null

        withWorldSession { worldSession ->
            validateRecipeOrThrow(worldSession, recipeYaml)
            val glitchedRgba = runSingleSessionRenderRgba(
                worldSession = worldSession,
                width = baseWidth,
                height = baseHeight,
                rgba = baseRgba,
                colorType = ColorType.RGB,
                filterOption = filterOption,
                recipeYaml = recipeYaml,
                seed = seed,
            )
            FrameMaskCompositor.blendInPlace(
                originalRgba = baseRgba,
                glitchedRgba = glitchedRgba,
                frameWidth = baseWidth,
                frameHeight = baseHeight,
                mask = resizedMask,
                pass = target.pass,
            )
            if (alphaBackup != null) {
                StillImageCompositor.applyAlphaChannelInPlace(glitchedRgba, alphaBackup)
            }
            val pngBytes = encodePixelsToPng(
                worldSession = worldSession,
                width = baseWidth,
                height = baseHeight,
                rgba = glitchedRgba,
                colorType = if (baseHasTransparency) ColorType.RGBA else ColorType.RGB,
                filterOption = PngFilterOption.ADAPTIVE_FAST,
            )
            StillImageOutput(
                pngBytes = pngBytes,
                width = baseWidth,
                height = baseHeight,
                resolvedTarget = target,
                resolvedMaskSource = extracted.resolvedSource,
            )
        }
    }

    suspend fun compositeImages(
        baseWidth: Int,
        baseHeight: Int,
        baseRgba: ByteArray,
        overlayWidth: Int,
        overlayHeight: Int,
        overlayRgba: ByteArray,
        maskWidth: Int?,
        maskHeight: Int?,
        maskRgba: ByteArray?,
        maskSource: MaskSourceMode,
        invertMask: Boolean,
        memoryClassMb: Int = StillImagePixelLimits.DEFAULT_MEMORY_CLASS_MB,
    ): StillImageOutput = mutex.withLock {
        val imageCount = if (maskRgba != null) 3 else 2
        validateRgbaInput(baseWidth, baseHeight, baseRgba, memoryClassMb, imageCount)
        validateRgbaInput(overlayWidth, overlayHeight, overlayRgba, memoryClassMb, imageCount)
        StillImageCompositor.validateAspectRatio(baseWidth, baseHeight, overlayWidth, overlayHeight)

        val resizedOverlay = if (overlayWidth == baseWidth && overlayHeight == baseHeight) {
            overlayRgba
        } else {
            StillImageCompositor.resizeRgbaPremultipliedBilinear(
                rgba = overlayRgba,
                srcWidth = overlayWidth,
                srcHeight = overlayHeight,
                targetWidth = baseWidth,
                targetHeight = baseHeight,
            )
        }

        val resolvedSource: MaskSourceMode
        val resizedMask = if (maskRgba == null) {
            if (maskSource == MaskSourceMode.LUMINANCE) {
                throw StillImageException(
                    StillImageError.InvalidArgument(
                        "maskSource 'luminance' requires maskImageUri; omit maskSource or pass 'auto'/'alpha' when compositing without a separate mask",
                    ),
                )
            }
            resolvedSource = MaskSourceMode.ALPHA
            null
        } else {
            require(maskWidth != null && maskHeight != null)
            validateRgbaInput(maskWidth, maskHeight, maskRgba, memoryClassMb, imageCount)
            StillImageCompositor.validateAspectRatio(baseWidth, baseHeight, maskWidth, maskHeight)
            val extracted = StillImageCompositor.extractMask(
                width = maskWidth,
                height = maskHeight,
                rgba = maskRgba,
                mode = maskSource,
                invert = invertMask,
            )
            resolvedSource = extracted.resolvedSource
            StillImageCompositor.resizeMaskBilinear(
                mask = extracted.mask,
                targetWidth = baseWidth,
                targetHeight = baseHeight,
            )
        }

        val compositedRgba = StillImageCompositor.compositeSourceOver(
            width = baseWidth,
            height = baseHeight,
            baseRgba = baseRgba,
            overlayRgba = resizedOverlay,
            mask = resizedMask,
            invertOverlayAlphaWhenNoMask = invertMask,
        )
        val hasAlpha = StillImageCompositor.hasTransparency(compositedRgba)
        withWorldSession { worldSession ->
            val pngBytes = encodePixelsToPng(
                worldSession = worldSession,
                width = baseWidth,
                height = baseHeight,
                rgba = compositedRgba,
                colorType = if (hasAlpha) ColorType.RGBA else ColorType.RGB,
                filterOption = PngFilterOption.ADAPTIVE_FAST,
            )
            StillImageOutput(
                pngBytes = pngBytes,
                width = baseWidth,
                height = baseHeight,
                resolvedMaskSource = resolvedSource,
            )
        }
    }

    private suspend inline fun <T> withWorldSession(block: context(WorldSession) (WorldSession) -> T): T {
        val worldSession = openSession(PngglitchComponent)
        return try {
            context(worldSession) {
                block(worldSession)
            }
        } finally {
            worldSession.close()
        }
    }

    private suspend fun validateRecipeOrThrow(worldSession: WorldSession, recipeYaml: String) {
        val res = context(worldSession) {
            validateRecipe(recipeYaml)
        }
        if (res is WitResult.Err) {
            throw mapGlitchError(res.error)
        }
    }

    private suspend fun runSingleSessionSnapshot(
        worldSession: WorldSession,
        width: Int,
        height: Int,
        rgba: ByteArray,
        colorType: ColorType,
        filterOption: PngFilterOption,
        recipeYaml: String,
        seed: ULong,
    ): ByteArray {
        val encoding = Encoding(
            colorType = colorType,
            bitDepth = 8u,
            filter = filterOption.strategy,
        )
        val session = createLiveSession(worldSession, width, height, rgba, encoding)
        return try {
            applyRecipeToSession(session, recipeYaml, seed)
            when (val snap = session.snapshot()) {
                is WitResult.Ok -> snap.value
                is WitResult.Err -> throw mapGlitchError(snap.error)
            }
        } finally {
            session.close()
        }
    }

    private suspend fun runSingleSessionRenderRgba(
        worldSession: WorldSession,
        width: Int,
        height: Int,
        rgba: ByteArray,
        colorType: ColorType,
        filterOption: PngFilterOption,
        recipeYaml: String,
        seed: ULong,
    ): ByteArray {
        val encoding = Encoding(
            colorType = colorType,
            bitDepth = 8u,
            filter = filterOption.strategy,
        )
        val session = createLiveSession(worldSession, width, height, rgba, encoding)
        return try {
            applyRecipeToSession(session, recipeYaml, seed)
            when (val rendered = session.renderRgba()) {
                is WitResult.Ok -> rendered.value
                is WitResult.Err -> throw mapGlitchError(rendered.error)
            }
        } finally {
            session.close()
        }
    }

    private suspend fun encodePixelsToPng(
        worldSession: WorldSession,
        width: Int,
        height: Int,
        rgba: ByteArray,
        colorType: ColorType,
        filterOption: PngFilterOption,
    ): ByteArray {
        val encoding = Encoding(
            colorType = colorType,
            bitDepth = 8u,
            filter = filterOption.strategy,
        )
        val session = createLiveSession(worldSession, width, height, rgba, encoding)
        return try {
            when (val snap = session.snapshot()) {
                is WitResult.Ok -> snap.value
                is WitResult.Err -> throw mapGlitchError(snap.error)
            }
        } finally {
            session.close()
        }
    }

    private suspend fun createLiveSession(
        worldSession: WorldSession,
        width: Int,
        height: Int,
        rgba: ByteArray,
        encoding: Encoding,
    ): LiveSession {
        val created = FrameTrace.asyncSection(FrameTrace.FROM_PIXELS) {
            context(worldSession) {
                LiveSession.fromPixels(width.toUInt(), height.toUInt(), rgba, encoding)
            }
        }
        return when (created) {
            is WitResult.Ok -> created.value
            is WitResult.Err -> throw mapGlitchError(created.error)
        }
    }

    private suspend fun applyRecipeToSession(
        session: LiveSession,
        recipeYaml: String,
        seed: ULong,
    ) {
        val setRes = FrameTrace.asyncSection(FrameTrace.SET_RECIPE) {
            session.setRecipe(recipeYaml, seed, SeedMode.FIXED)
        }
        if (setRes is WitResult.Err) {
            throw mapGlitchError(setRes.error)
        }
        val applyRes = FrameTrace.asyncSection(FrameTrace.PROCESS_FRAME) {
            session.apply()
        }
        if (applyRes is WitResult.Err) {
            throw mapGlitchError(applyRes.error)
        }
    }

    private fun validateRgbaInput(
        width: Int,
        height: Int,
        rgba: ByteArray,
        memoryClassMb: Int,
        imageCount: Int,
    ) {
        StillImagePixelLimits.validateDimensions(
            width = width,
            height = height,
            memoryClassMb = memoryClassMb,
            imageCount = imageCount,
        )
        val expected = width.toLong() * height.toLong() * 4L
        if (rgba.size.toLong() != expected) {
            throw StillImageException(
                StillImageError.InvalidArgument(
                    "Expected $expected RGBA bytes for ${width}x$height, got ${rgba.size}",
                ),
            )
        }
    }

    private fun mapGlitchError(error: GlitchError): StillImageException = when (error) {
        is GlitchError.InvalidImage ->
            StillImageException(StillImageError.InvalidArgument("Invalid image: ${error.value}"))
        is GlitchError.InvalidRecipe ->
            StillImageException(StillImageError.InvalidArgument("Invalid recipe: ${error.value}"))
        GlitchError.TooLarge ->
            StillImageException(StillImageError.InvalidArgument("Image exceeds Wasm component size limit"))
        GlitchError.UnsupportedEncoding ->
            StillImageException(StillImageError.InvalidArgument("Unsupported PNG encoding"))
        GlitchError.UnsupportedFormat ->
            StillImageException(StillImageError.InvalidArgument("Unsupported image format"))
        GlitchError.NoRecipe ->
            StillImageException(StillImageError.InternalError("No recipe configured"))
    }
}

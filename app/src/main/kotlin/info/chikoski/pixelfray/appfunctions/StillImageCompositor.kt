package info.chikoski.pixelfray.appfunctions

import info.chikoski.pixelfray.ForegroundMask
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.max

data class ExtractedMask(
    val mask: ForegroundMask,
    val resolvedSource: MaskSourceMode,
)

object StillImageCompositor {
    const val DEFAULT_MAX_ASPECT_RATIO_DIFF: Double = 0.05

    fun hasTransparency(rgba: ByteArray): Boolean {
        requireRgbaMultipleOf4(rgba)
        for (i in 3 until rgba.size step 4) {
            if ((rgba[i].toInt() and 0xFF) < 255) {
                return true
            }
        }
        return false
    }

    fun extractAlphaChannel(rgba: ByteArray): ByteArray {
        requireRgbaMultipleOf4(rgba)
        val pixelCount = rgba.size / 4
        val alpha = ByteArray(pixelCount)
        var offset = 3
        for (i in 0 until pixelCount) {
            alpha[i] = rgba[offset]
            offset += 4
        }
        return alpha
    }

    fun applyAlphaChannelInPlace(rgba: ByteArray, alpha: ByteArray) {
        requireRgbaMultipleOf4(rgba)
        require(rgba.size == alpha.size * 4) {
            "Expected ${alpha.size * 4} RGBA bytes for alpha length ${alpha.size}, got ${rgba.size}"
        }
        var offset = 3
        for (i in alpha.indices) {
            rgba[offset] = alpha[i]
            offset += 4
        }
    }

    fun validateAspectRatio(
        baseWidth: Int,
        baseHeight: Int,
        otherWidth: Int,
        otherHeight: Int,
        maxRelativeDiff: Double = DEFAULT_MAX_ASPECT_RATIO_DIFF,
    ) {
        if (baseWidth <= 0 || baseHeight <= 0 || otherWidth <= 0 || otherHeight <= 0) {
            throw StillImageException(
                StillImageError.InvalidArgument(
                    "Invalid dimensions for aspect ratio check: ${baseWidth}x$baseHeight vs ${otherWidth}x$otherHeight",
                ),
            )
        }
        val crossA = baseWidth.toDouble() * otherHeight.toDouble()
        val crossB = otherWidth.toDouble() * baseHeight.toDouble()
        val diff = abs(crossA - crossB)
        val maxCross = max(crossA, crossB)
        if (diff > maxRelativeDiff * maxCross + 1e-9) {
            val relDiff = diff / maxCross
            throw StillImageException(
                StillImageError.InvalidArgument(
                    "Aspect ratio mismatch: ${baseWidth}x$baseHeight vs ${otherWidth}x$otherHeight (relative diff ${"%.4f".format(relDiff)} > $maxRelativeDiff)",
                ),
            )
        }
    }

    fun extractMask(
        width: Int,
        height: Int,
        rgba: ByteArray,
        mode: MaskSourceMode,
        invert: Boolean,
    ): ExtractedMask {
        validateRgbaSize(width, height, rgba)
        val resolvedMode = when (mode) {
            MaskSourceMode.AUTO -> if (hasTransparency(rgba)) MaskSourceMode.ALPHA else MaskSourceMode.LUMINANCE
            MaskSourceMode.ALPHA -> MaskSourceMode.ALPHA
            MaskSourceMode.LUMINANCE -> MaskSourceMode.LUMINANCE
        }
        val pixelCount = width * height
        val weights = ByteArray(pixelCount)
        var offset = 0
        when (resolvedMode) {
            MaskSourceMode.ALPHA -> {
                for (i in 0 until pixelCount) {
                    val raw = rgba[offset + 3].toInt() and 0xFF
                    weights[i] = (if (invert) 255 - raw else raw).toByte()
                    offset += 4
                }
            }
            MaskSourceMode.LUMINANCE -> {
                for (i in 0 until pixelCount) {
                    val r = rgba[offset].toInt() and 0xFF
                    val g = rgba[offset + 1].toInt() and 0xFF
                    val b = rgba[offset + 2].toInt() and 0xFF
                    val a = rgba[offset + 3].toInt() and 0xFF
                    val pr = if (a == 255) r else (r * a + 127) / 255
                    val pg = if (a == 255) g else (g * a + 127) / 255
                    val pb = if (a == 255) b else (b * a + 127) / 255
                    val lum = ((54 * pr + 183 * pg + 19 * pb + 128) shr 8).coerceIn(0, 255)
                    weights[i] = (if (invert) 255 - lum else lum).toByte()
                    offset += 4
                }
            }
            MaskSourceMode.AUTO -> error("Unreachable")
        }
        return ExtractedMask(
            mask = ForegroundMask(width = width, height = height, weights = weights),
            resolvedSource = resolvedMode,
        )
    }

    fun resizeMaskBilinear(
        mask: ForegroundMask,
        targetWidth: Int,
        targetHeight: Int,
    ): ForegroundMask {
        require(targetWidth > 0 && targetHeight > 0) {
            "Invalid target mask dimensions ${targetWidth}x$targetHeight"
        }
        if (mask.width == targetWidth && mask.height == targetHeight) {
            return mask
        }
        val srcW = mask.width
        val srcH = mask.height
        val src = mask.weights
        val dst = ByteArray(targetWidth * targetHeight)
        val maxSrcX = srcW - 1
        val maxSrcY = srcH - 1

        val x0s = IntArray(targetWidth)
        val x1s = IntArray(targetWidth)
        val fxs = DoubleArray(targetWidth)
        for (x in 0 until targetWidth) {
            val sx = if (srcW == 1) {
                0.0
            } else {
                ((x + 0.5) * srcW.toDouble() / targetWidth.toDouble() - 0.5)
                    .coerceIn(0.0, maxSrcX.toDouble())
            }
            val x0 = floor(sx).toInt().coerceIn(0, maxSrcX)
            x0s[x] = x0
            x1s[x] = (x0 + 1).coerceAtMost(maxSrcX)
            fxs[x] = sx - x0
        }

        var dstOffset = 0
        for (y in 0 until targetHeight) {
            val sy = if (srcH == 1) {
                0.0
            } else {
                ((y + 0.5) * srcH.toDouble() / targetHeight.toDouble() - 0.5)
                    .coerceIn(0.0, maxSrcY.toDouble())
            }
            val y0 = floor(sy).toInt().coerceIn(0, maxSrcY)
            val y1 = (y0 + 1).coerceAtMost(maxSrcY)
            val fy = sy - y0
            val oneMinusFy = 1.0 - fy
            val row0 = y0 * srcW
            val row1 = y1 * srcW

            for (x in 0 until targetWidth) {
                val x0 = x0s[x]
                val x1 = x1s[x]
                val fx = fxs[x]
                val oneMinusFx = 1.0 - fx

                val w00 = (src[row0 + x0].toInt() and 0xFF).toDouble()
                val w10 = (src[row0 + x1].toInt() and 0xFF).toDouble()
                val w01 = (src[row1 + x0].toInt() and 0xFF).toDouble()
                val w11 = (src[row1 + x1].toInt() and 0xFF).toDouble()

                val top = w00 * oneMinusFx + w10 * fx
                val bottom = w01 * oneMinusFx + w11 * fx
                val value = (top * oneMinusFy + bottom * fy + 0.5).toInt().coerceIn(0, 255)
                dst[dstOffset++] = value.toByte()
            }
        }
        return ForegroundMask(width = targetWidth, height = targetHeight, weights = dst)
    }

    fun resizeRgbaPremultipliedBilinear(
        rgba: ByteArray,
        srcWidth: Int,
        srcHeight: Int,
        targetWidth: Int,
        targetHeight: Int,
    ): ByteArray {
        validateRgbaSize(srcWidth, srcHeight, rgba)
        require(targetWidth > 0 && targetHeight > 0) {
            "Invalid target dimensions ${targetWidth}x$targetHeight"
        }
        if (srcWidth == targetWidth && srcHeight == targetHeight) {
            return rgba.copyOf()
        }

        val maxSrcX = srcWidth - 1
        val maxSrcY = srcHeight - 1
        val x0s = IntArray(targetWidth)
        val x1s = IntArray(targetWidth)
        val fxs = DoubleArray(targetWidth)
        for (x in 0 until targetWidth) {
            val sx = if (srcWidth == 1) {
                0.0
            } else {
                ((x + 0.5) * srcWidth.toDouble() / targetWidth.toDouble() - 0.5)
                    .coerceIn(0.0, maxSrcX.toDouble())
            }
            val x0 = floor(sx).toInt().coerceIn(0, maxSrcX)
            x0s[x] = x0
            x1s[x] = (x0 + 1).coerceAtMost(maxSrcX)
            fxs[x] = sx - x0
        }

        val dst = ByteArray(targetWidth * targetHeight * 4)
        var dstOffset = 0
        for (y in 0 until targetHeight) {
            val sy = if (srcHeight == 1) {
                0.0
            } else {
                ((y + 0.5) * srcHeight.toDouble() / targetHeight.toDouble() - 0.5)
                    .coerceIn(0.0, maxSrcY.toDouble())
            }
            val y0 = floor(sy).toInt().coerceIn(0, maxSrcY)
            val y1 = (y0 + 1).coerceAtMost(maxSrcY)
            val fy = sy - y0
            val oneMinusFy = 1.0 - fy
            val row0 = y0 * srcWidth
            val row1 = y1 * srcWidth

            for (x in 0 until targetWidth) {
                val x0 = x0s[x]
                val x1 = x1s[x]
                val fx = fxs[x]
                val oneMinusFx = 1.0 - fx

                val w00 = oneMinusFx * oneMinusFy
                val w10 = fx * oneMinusFy
                val w01 = oneMinusFx * fy
                val w11 = fx * fy

                val i00 = (row0 + x0) * 4
                val i10 = (row0 + x1) * 4
                val i01 = (row1 + x0) * 4
                val i11 = (row1 + x1) * 4

                val a00 = (rgba[i00 + 3].toInt() and 0xFF) / 255.0
                val a10 = (rgba[i10 + 3].toInt() and 0xFF) / 255.0
                val a01 = (rgba[i01 + 3].toInt() and 0xFF) / 255.0
                val a11 = (rgba[i11 + 3].toInt() and 0xFF) / 255.0

                val preA = a00 * w00 + a10 * w10 + a01 * w01 + a11 * w11
                val outA = (preA * 255.0 + 0.5).toInt().coerceIn(0, 255)
                if (outA == 0 || preA <= 0.0) {
                    dst[dstOffset++] = 0
                    dst[dstOffset++] = 0
                    dst[dstOffset++] = 0
                    dst[dstOffset++] = 0
                } else {
                    val preR =
                        (rgba[i00].toInt() and 0xFF) * a00 * w00 +
                            (rgba[i10].toInt() and 0xFF) * a10 * w10 +
                            (rgba[i01].toInt() and 0xFF) * a01 * w01 +
                            (rgba[i11].toInt() and 0xFF) * a11 * w11
                    val preG =
                        (rgba[i00 + 1].toInt() and 0xFF) * a00 * w00 +
                            (rgba[i10 + 1].toInt() and 0xFF) * a10 * w10 +
                            (rgba[i01 + 1].toInt() and 0xFF) * a01 * w01 +
                            (rgba[i11 + 1].toInt() and 0xFF) * a11 * w11
                    val preB =
                        (rgba[i00 + 2].toInt() and 0xFF) * a00 * w00 +
                            (rgba[i10 + 2].toInt() and 0xFF) * a10 * w10 +
                            (rgba[i01 + 2].toInt() and 0xFF) * a01 * w01 +
                            (rgba[i11 + 2].toInt() and 0xFF) * a11 * w11

                    dst[dstOffset++] = ((preR / preA) + 0.5).toInt().coerceIn(0, 255).toByte()
                    dst[dstOffset++] = ((preG / preA) + 0.5).toInt().coerceIn(0, 255).toByte()
                    dst[dstOffset++] = ((preB / preA) + 0.5).toInt().coerceIn(0, 255).toByte()
                    dst[dstOffset++] = outA.toByte()
                }
            }
        }
        return dst
    }

    fun compositeSourceOver(
        width: Int,
        height: Int,
        baseRgba: ByteArray,
        overlayRgba: ByteArray,
        mask: ForegroundMask?,
        invertOverlayAlphaWhenNoMask: Boolean,
    ): ByteArray {
        validateRgbaSize(width, height, baseRgba)
        validateRgbaSize(width, height, overlayRgba)
        if (mask != null) {
            require(mask.width == width && mask.height == height) {
                "Expected mask dimensions ${width}x$height, got ${mask.width}x${mask.height}"
            }
        }
        val pixelCount = width * height
        val out = ByteArray(pixelCount * 4)
        val maskWeights = mask?.weights

        var offset = 0
        for (p in 0 until pixelCount) {
            val baseA = (baseRgba[offset + 3].toInt() and 0xFF) / 255.0
            val overlayAInt = overlayRgba[offset + 3].toInt() and 0xFF
            val effA = if (maskWeights == null) {
                val effectiveInt = if (invertOverlayAlphaWhenNoMask) 255 - overlayAInt else overlayAInt
                effectiveInt / 255.0
            } else {
                val maskW = (maskWeights[p].toInt() and 0xFF) / 255.0
                (overlayAInt / 255.0) * maskW
            }

            val outAF = effA + baseA * (1.0 - effA)
            val outA = (outAF * 255.0 + 0.5).toInt().coerceIn(0, 255)
            if (outA == 0 || outAF <= 0.0) {
                out[offset] = 0
                out[offset + 1] = 0
                out[offset + 2] = 0
                out[offset + 3] = 0
            } else {
                val baseFactor = baseA * (1.0 - effA)
                val outPreR = (overlayRgba[offset].toInt() and 0xFF) * effA +
                    (baseRgba[offset].toInt() and 0xFF) * baseFactor
                val outPreG = (overlayRgba[offset + 1].toInt() and 0xFF) * effA +
                    (baseRgba[offset + 1].toInt() and 0xFF) * baseFactor
                val outPreB = (overlayRgba[offset + 2].toInt() and 0xFF) * effA +
                    (baseRgba[offset + 2].toInt() and 0xFF) * baseFactor

                out[offset] = ((outPreR / outAF) + 0.5).toInt().coerceIn(0, 255).toByte()
                out[offset + 1] = ((outPreG / outAF) + 0.5).toInt().coerceIn(0, 255).toByte()
                out[offset + 2] = ((outPreB / outAF) + 0.5).toInt().coerceIn(0, 255).toByte()
                out[offset + 3] = outA.toByte()
            }
            offset += 4
        }
        return out
    }

    private fun requireRgbaMultipleOf4(rgba: ByteArray) {
        require(rgba.size % 4 == 0) {
            "Expected RGBA byte length multiple of 4, got ${rgba.size}"
        }
    }

    private fun validateRgbaSize(width: Int, height: Int, rgba: ByteArray) {
        require(width > 0 && height > 0) {
            "Invalid image dimensions ${width}x$height"
        }
        val expected = width.toLong() * height.toLong() * 4L
        require(expected <= Int.MAX_VALUE.toLong() && rgba.size.toLong() == expected) {
            "Expected $expected RGBA bytes for ${width}x$height, got ${rgba.size}"
        }
    }
}

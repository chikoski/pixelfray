package info.chikoski.pixelfray.appfunctions

import android.app.ActivityManager
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ColorSpace
import android.graphics.ImageDecoder
import android.net.Uri
import android.os.Build
import java.io.FileNotFoundException
import java.io.IOException
import java.nio.ByteBuffer

data class DecodedRgbaImage(
    val width: Int,
    val height: Int,
    val rgbaBytes: ByteArray,
)

object UriImageDecoder {
    fun resolveMemoryClassMb(context: Context): Int {
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
        return am?.memoryClass?.takeIf { it > 0 } ?: StillImagePixelLimits.DEFAULT_MEMORY_CLASS_MB
    }

    fun decodeContentUri(
        context: Context,
        uri: Uri,
        imageCount: Int = 1,
        memoryClassMb: Int = resolveMemoryClassMb(context),
    ): DecodedRgbaImage {
        if (uri.scheme != "content") {
            throw StillImageException(
                StillImageError.InvalidArgument(
                    "Only content:// URIs are supported, got scheme '${uri.scheme}'",
                ),
            )
        }
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                decodeWithImageDecoder(context, uri, imageCount, memoryClassMb)
            } else {
                decodeWithBitmapFactory(context, uri, imageCount, memoryClassMb)
            }
        } catch (e: StillImageException) {
            throw e
        } catch (e: SecurityException) {
            throw StillImageException(
                StillImageError.PermissionDenied("Permission denied reading URI: $uri"),
                e,
            )
        } catch (e: FileNotFoundException) {
            throw StillImageException(
                StillImageError.NotFound("Image not found at URI: $uri"),
                e,
            )
        } catch (e: ImageDecoder.DecodeException) {
            throw StillImageException(
                StillImageError.InvalidArgument("Failed to decode image at URI: $uri (${e.message})"),
                e,
            )
        } catch (e: IOException) {
            throw StillImageException(
                StillImageError.InternalError("I/O error reading image at URI: $uri (${e.message})"),
                e,
            )
        }
    }

    private fun decodeWithImageDecoder(
        context: Context,
        uri: Uri,
        imageCount: Int,
        memoryClassMb: Int,
    ): DecodedRgbaImage {
        val source = ImageDecoder.createSource(context.contentResolver, uri)
        val rawBitmap = ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
            val size = info.size
            StillImagePixelLimits.validateDimensions(
                width = size.width,
                height = size.height,
                memoryClassMb = memoryClassMb,
                imageCount = imageCount,
            )
            decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            decoder.isUnpremultipliedRequired = true
            decoder.setTargetColorSpace(ColorSpace.get(ColorSpace.Named.SRGB))
        }
        return extractRgbaFromBitmap(rawBitmap)
    }

    @Suppress("DEPRECATION")
    private fun decodeWithBitmapFactory(
        context: Context,
        uri: Uri,
        imageCount: Int,
        memoryClassMb: Int,
    ): DecodedRgbaImage {
        val resolver = context.contentResolver
        val bounds = BitmapFactory.Options().apply {
            inJustDecodeBounds = true
        }
        resolver.openInputStream(uri)?.use { stream ->
            BitmapFactory.decodeStream(stream, null, bounds)
        } ?: throw FileNotFoundException("Unable to open input stream for $uri")

        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) {
            throw StillImageException(
                StillImageError.InvalidArgument("Unsupported or corrupt image at URI: $uri"),
            )
        }
        StillImagePixelLimits.validateDimensions(
            width = bounds.outWidth,
            height = bounds.outHeight,
            memoryClassMb = memoryClassMb,
            imageCount = imageCount,
        )

        val options = BitmapFactory.Options().apply {
            inPreferredConfig = Bitmap.Config.ARGB_8888
            inPremultiplied = false
            inScaled = false
        }
        val decoded = resolver.openInputStream(uri)?.use { stream ->
            BitmapFactory.decodeStream(stream, null, options)
        } ?: throw StillImageException(
            StillImageError.InvalidArgument("Failed to decode image stream at URI: $uri"),
        )
        return extractRgbaFromBitmap(decoded)
    }

    private fun extractRgbaFromBitmap(initialBitmap: Bitmap): DecodedRgbaImage {
        var bitmapToRead: Bitmap = initialBitmap
        var convertedBitmap: Bitmap? = null
        try {
            if (bitmapToRead.config != Bitmap.Config.ARGB_8888) {
                val copied = bitmapToRead.copy(Bitmap.Config.ARGB_8888, false)
                    ?: throw StillImageException(
                        StillImageError.InvalidArgument(
                            "Unsupported pixel config ${bitmapToRead.config}; unable to normalize to ARGB_8888",
                        ),
                    )
                convertedBitmap = copied
                bitmapToRead = copied
            }
            if (bitmapToRead.width <= 0 || bitmapToRead.height <= 0) {
                throw StillImageException(
                    StillImageError.InvalidArgument(
                        "Invalid decoded dimensions ${bitmapToRead.width}x${bitmapToRead.height}",
                    ),
                )
            }
            val width = bitmapToRead.width
            val height = bitmapToRead.height
            val rgbaBytes = ByteArray(width * height * 4)
            bitmapToRead.copyPixelsToBuffer(ByteBuffer.wrap(rgbaBytes))
            return DecodedRgbaImage(width = width, height = height, rgbaBytes = rgbaBytes)
        } finally {
            convertedBitmap?.recycle()
            initialBitmap.recycle()
        }
    }
}

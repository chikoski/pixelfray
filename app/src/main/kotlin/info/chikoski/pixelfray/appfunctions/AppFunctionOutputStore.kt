package info.chikoski.pixelfray.appfunctions

import android.content.Context
import android.net.Uri
import androidx.core.content.FileProvider
import info.chikoski.pixelfray.MediaStoreHelper
import java.io.File
import java.util.UUID

data class StoredAppFunctionOutput<U>(
    val outputUri: U,
    val galleryUri: U?,
)

object AppFunctionOutputStore {
    fun fileProviderAuthority(context: Context): String =
        "${context.packageName}.appfunctions.fileprovider"

    fun cacheDirectory(context: Context): File =
        File(context.cacheDir, AppFunctionCacheCleaner.CACHE_SUBDIR_NAME)

    fun persistOutputPng(
        context: Context,
        pngBytes: ByteArray,
        saveToGallery: Boolean,
        nowMillis: Long = System.currentTimeMillis(),
    ): StoredAppFunctionOutput<Uri> {
        val dir = cacheDirectory(context)
        val suffix = UUID.randomUUID().toString().replace("-", "").take(12)
        return persistOutputPngWithSeams(
            cacheDir = dir,
            pngBytes = pngBytes,
            saveToGallery = saveToGallery,
            nowMillis = nowMillis,
            uniqueSuffix = suffix,
            saveToGalleryFn = { bytes -> MediaStoreHelper.savePngSnapshot(context, bytes) },
            resolveOutputUriFn = { file ->
                FileProvider.getUriForFile(context, fileProviderAuthority(context), file)
            },
        )
    }

    internal inline fun <U> persistOutputPngWithSeams(
        cacheDir: File,
        pngBytes: ByteArray,
        saveToGallery: Boolean,
        nowMillis: Long,
        uniqueSuffix: String,
        saveToGalleryFn: (ByteArray) -> Result<U>,
        resolveOutputUriFn: (File) -> U,
    ): StoredAppFunctionOutput<U> {
        val cacheFile = try {
            AppFunctionCacheCleaner.writePngAtomically(
                dir = cacheDir,
                pngBytes = pngBytes,
                nowMillis = nowMillis,
                uniqueSuffix = uniqueSuffix,
            )
        } catch (t: Throwable) {
            throw StillImageException(
                StillImageError.InternalError("Failed to write AppFunction cache file: ${t.message}"),
                t,
            )
        }

        val galleryUri = if (saveToGallery) {
            val saved = saveToGalleryFn(pngBytes)
            if (saved.isFailure) {
                runCatching { cacheFile.delete() }
                val err = saved.exceptionOrNull()
                throw StillImageException(
                    StillImageError.InternalError(
                        "Failed to save PNG to gallery: ${err?.message ?: "unknown error"}",
                    ),
                    err,
                )
            }
            saved.getOrNull()
        } else {
            null
        }

        val outputUri = try {
            resolveOutputUriFn(cacheFile)
        } catch (e: Exception) {
            runCatching { cacheFile.delete() }
            throw StillImageException(
                StillImageError.InternalError(
                    "Failed to resolve FileProvider URI for ${cacheFile.name}: ${e.message}",
                ),
                e,
            )
        }

        AppFunctionCacheCleaner.cleanup(
            dir = cacheDir,
            protectedFile = cacheFile,
            nowMillis = nowMillis,
        )

        return StoredAppFunctionOutput(
            outputUri = outputUri,
            galleryUri = galleryUri,
        )
    }
}

package info.chikoski.pixelfray.appfunctions

import java.io.File
import java.io.IOException

object AppFunctionCacheCleaner {
    const val CACHE_SUBDIR_NAME: String = "appfunctions"
    const val TMP_EXPIRY_MILLIS: Long = 10L * 60L * 1000L
    const val MAX_AGE_MILLIS: Long = 24L * 60L * 60L * 1000L
    const val MAX_FILES: Int = 20
    const val MAX_TOTAL_BYTES: Long = 200L * 1024L * 1024L

    fun writePngAtomically(
        dir: File,
        pngBytes: ByteArray,
        nowMillis: Long,
        uniqueSuffix: String,
    ): File {
        if (!dir.exists() && !dir.mkdirs()) {
            throw IOException("Failed to create cache directory: ${dir.absolutePath}")
        }
        val baseName = "PIXELFRAY_AF_${nowMillis}_$uniqueSuffix"
        val finalFile = File(dir, "$baseName.png")
        val tmpFile = File(dir, "$baseName.png.tmp")
        try {
            tmpFile.outputStream().use { output ->
                output.write(pngBytes)
                output.flush()
            }
            if (!tmpFile.renameTo(finalFile)) {
                tmpFile.copyTo(finalFile, overwrite = true)
                tmpFile.delete()
            }
            finalFile.setLastModified(nowMillis)
            return finalFile
        } catch (t: Throwable) {
            runCatching { tmpFile.delete() }
            runCatching { finalFile.delete() }
            throw t
        }
    }

    fun cleanup(
        dir: File,
        protectedFile: File?,
        nowMillis: Long,
        maxAgeMillis: Long = MAX_AGE_MILLIS,
        tmpExpiryMillis: Long = TMP_EXPIRY_MILLIS,
        maxFiles: Int = MAX_FILES,
        maxTotalBytes: Long = MAX_TOTAL_BYTES,
    ) {
        if (!dir.isDirectory) return
        val entries = dir.listFiles() ?: return
        val protectedPath = protectedFile?.absolutePath

        val remainingOutputs = ArrayList<File>()
        for (file in entries) {
            if (!file.isFile) continue
            val name = file.name
            if (name.endsWith(".tmp")) {
                if (nowMillis - file.lastModified() >= tmpExpiryMillis) {
                    file.delete()
                }
                continue
            }
            if (!name.endsWith(".png")) {
                continue
            }
            if (file.absolutePath != protectedPath && nowMillis - file.lastModified() >= maxAgeMillis) {
                file.delete()
                continue
            }
            remainingOutputs.add(file)
        }

        val evictable = remainingOutputs
            .filter { it.absolutePath != protectedPath }
            .sortedBy { it.lastModified() }
            .toMutableList()

        var totalCount = remainingOutputs.size
        var totalBytes = remainingOutputs.sumOf { it.length() }

        while (evictable.isNotEmpty() && (totalCount > maxFiles || totalBytes > maxTotalBytes)) {
            val oldest = evictable.removeAt(0)
            val len = oldest.length()
            if (oldest.delete()) {
                totalCount--
                totalBytes -= len
            }
        }
    }
}

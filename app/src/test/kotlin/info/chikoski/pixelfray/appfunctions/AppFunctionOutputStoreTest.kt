package info.chikoski.pixelfray.appfunctions

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class AppFunctionOutputStoreTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun `persistOutputPngWithSeams writes cache file, returns URIs, and invokes cleanup`() {
        val cacheDir = tempFolder.newFolder("appfunctions")
        val now = 2_000_000_000L
        val oldPng = File(cacheDir, "old.png").apply {
            writeBytes(byteArrayOf(9))
            setLastModified(now - AppFunctionCacheCleaner.MAX_AGE_MILLIS - 1_000L)
        }
        val payload = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47)

        val cacheOnly = AppFunctionOutputStore.persistOutputPngWithSeams(
            cacheDir = cacheDir,
            pngBytes = payload,
            saveToGallery = false,
            nowMillis = now,
            uniqueSuffix = "cacheonly",
            saveToGalleryFn = { error("Should not save to gallery when saveToGallery=false") },
            resolveOutputUriFn = { file -> "content://test/${file.name}" },
        )
        assertNull(cacheOnly.galleryUri)
        assertTrue(cacheOnly.outputUri.startsWith("content://test/PIXELFRAY_AF_"))
        assertTrue("Expired PNG should have been cleaned up", !oldPng.exists())

        val withGallery = AppFunctionOutputStore.persistOutputPngWithSeams(
            cacheDir = cacheDir,
            pngBytes = payload,
            saveToGallery = true,
            nowMillis = now + 100L,
            uniqueSuffix = "withgallery",
            saveToGalleryFn = { bytes ->
                assertArrayEquals(payload, bytes)
                Result.success("content://media/external/images/media/42")
            },
            resolveOutputUriFn = { file -> "content://test/${file.name}" },
        )
        assertEquals("content://media/external/images/media/42", withGallery.galleryUri)
    }

    @Test
    fun `gallery failure deletes only the newly created file and preserves existing valid cache`() {
        val cacheDir = tempFolder.newFolder("appfunctions")
        val now = 2_000_000_000L
        val existingCache = File(cacheDir, "existing_valid.png").apply {
            writeBytes(byteArrayOf(1, 2, 3))
            setLastModified(now - 60_000L)
        }
        val expiredCache = File(cacheDir, "expired_valid.png").apply {
            writeBytes(byteArrayOf(4, 5, 6))
            setLastModified(now - AppFunctionCacheCleaner.MAX_AGE_MILLIS - 1_000L)
        }

        try {
            AppFunctionOutputStore.persistOutputPngWithSeams(
                cacheDir = cacheDir,
                pngBytes = byteArrayOf(7, 8, 9),
                saveToGallery = true,
                nowMillis = now,
                uniqueSuffix = "galleryfail",
                saveToGalleryFn = { Result.failure(IllegalStateException("MediaStore disk full")) },
                resolveOutputUriFn = { file -> "content://test/${file.name}" },
            )
            fail("Expected StillImageException when gallery save fails")
        } catch (e: StillImageException) {
            assertTrue(e.error is StillImageError.InternalError)
        }

        assertTrue("Existing cache must survive failed call", existingCache.exists())
        assertTrue("Cleanup should not run on failed call", expiredCache.exists())
        assertTrue(
            "Newly written cache file must be deleted on gallery failure",
            cacheDir.listFiles()?.none { it.name.contains("galleryfail") } == true,
        )
    }

    @Test
    fun `FileProvider URI resolution failure deletes only the newly created file and maps to InternalError`() {
        val cacheDir = tempFolder.newFolder("appfunctions")
        val now = 2_000_000_000L
        val existingCache = File(cacheDir, "existing.png").apply {
            writeBytes(byteArrayOf(1, 2, 3))
            setLastModified(now - 60_000L)
        }

        try {
            AppFunctionOutputStore.persistOutputPngWithSeams(
                cacheDir = cacheDir,
                pngBytes = byteArrayOf(7, 8, 9),
                saveToGallery = false,
                nowMillis = now,
                uniqueSuffix = "urifail",
                saveToGalleryFn = { Result.success("unused") },
                resolveOutputUriFn = { throw IllegalArgumentException("Missing FileProvider path") },
            )
            fail("Expected StillImageException when FileProvider fails")
        } catch (e: StillImageException) {
            assertTrue(e.error is StillImageError.InternalError)
        }

        assertTrue(existingCache.exists())
        assertTrue(
            "Newly written cache file must be deleted on FileProvider failure",
            cacheDir.listFiles()?.none { it.name.contains("urifail") } == true,
        )
    }
}

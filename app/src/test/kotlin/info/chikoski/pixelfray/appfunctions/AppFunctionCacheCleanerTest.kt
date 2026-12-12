package info.chikoski.pixelfray.appfunctions

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class AppFunctionCacheCleanerTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun `writePngAtomically creates target without leaving tmp file`() {
        val dir = tempFolder.newFolder("appfunctions")
        val payload = byteArrayOf(1, 2, 3, 4, 5)
        val out = AppFunctionCacheCleaner.writePngAtomically(
            dir = dir,
            pngBytes = payload,
            nowMillis = 1_000_000L,
            uniqueSuffix = "abc",
        )
        assertTrue(out.isFile)
        assertArrayEquals(payload, out.readBytes())
        assertTrue(dir.listFiles()?.none { it.name.endsWith(".tmp") } == true)
    }

    @Test
    fun `cleanup removes expired tmp and png files and enforces count and size caps while protecting newest`() {
        val dir = tempFolder.newFolder("appfunctions")
        val now = 1_000_000_000L

        // Stale .tmp (11 minutes old) -> deleted; fresh .tmp (2 minutes old) -> kept
        val staleTmp = File(dir, "stale.png.tmp").apply {
            writeBytes(byteArrayOf(1))
            setLastModified(now - 11 * 60 * 1000L)
        }
        val freshTmp = File(dir, "fresh.png.tmp").apply {
            writeBytes(byteArrayOf(2))
            setLastModified(now - 2 * 60 * 1000L)
        }

        // Expired PNG (25 hours old) -> deleted
        val expiredPng = File(dir, "expired.png").apply {
            writeBytes(ByteArray(10))
            setLastModified(now - 25 * 60 * 60 * 1000L)
        }

        // 22 recent PNGs of 100 bytes each; protected file is artificially oversized (1500 bytes)
        // With maxFiles = 20 and maxTotalBytes = 2000, protected must survive even though total > maxTotalBytes
        val recentFiles = (0 until 22).map { idx ->
            File(dir, "recent_$idx.png").apply {
                writeBytes(ByteArray(100))
                setLastModified(now - (22 - idx) * 1_000L)
            }
        }
        val protectedFile = File(dir, "newest_protected.png").apply {
            writeBytes(ByteArray(1500))
            setLastModified(now)
        }

        AppFunctionCacheCleaner.cleanup(
            dir = dir,
            protectedFile = protectedFile,
            nowMillis = now,
            maxFiles = 20,
            maxTotalBytes = 2000L,
        )

        assertFalse(staleTmp.exists())
        assertTrue(freshTmp.exists())
        assertFalse(expiredPng.exists())
        assertTrue("Protected newest file must always survive", protectedFile.exists())

        val remainingRecent = recentFiles.filter { it.exists() }
        // Protected file is 1500 bytes, leaving budget for at most 5 x 100-byte recent files (<= 2000 bytes)
        assertTrue("Expected at most 5 recent files within 2000B cap, got ${remainingRecent.size}", remainingRecent.size <= 5)
        // And the surviving recent files must be the newest ones
        assertTrue(recentFiles.last().exists())
        assertFalse(recentFiles.first().exists())
    }
}

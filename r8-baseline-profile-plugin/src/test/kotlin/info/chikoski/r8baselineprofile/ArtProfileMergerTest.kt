package info.chikoski.r8baselineprofile

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ArtProfileMergerTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun `merges library profile with generated DEX entries and combines flags via bitwise OR`() {
        val mappingFile = tempFolder.newFile("mapping.txt")
        mappingFile.writeText(
            """
            info.chikoski.pixelfray.MainActivity -> a1:
                1:2:void onCreate():10:10 -> a
            info.chikoski.pixelfray.Engine -> b1:
                1:2:void process():20:20 -> p
            """.trimIndent(),
        )

        val upstreamProfile = tempFolder.newFile("upstream-baseline.txt")
        upstreamProfile.writeText(
            """
            # library profile comment
            Landroidx/core/CoreClass;
            PLandroidx/core/CoreClass;->helper()V
            PLa1;->a()V
            """.trimIndent(),
        )

        val filter = ProfileRulesFilter(
            includePackages = listOf("info.chikoski.pixelfray"),
            includeClasses = emptyList(),
            excludePackages = emptyList(),
            excludeClasses = emptyList(),
            startupPackages = emptyList(),
            startupClasses = listOf("info.chikoski.pixelfray.MainActivity"),
        )
        val mappingIndex = R8MappingParser.parse(mappingFile, filter)

        val dexClasses = listOf(
            DexClassInfo(
                classDescriptor = "La1;",
                methods = listOf(
                    DexMethodInfo("a", "()V", hasCode = true, accessFlags = 1),
                    DexMethodInfo("nativeStub", "()V", hasCode = false, accessFlags = 0x100),
                ),
            ),
            DexClassInfo(
                classDescriptor = "Lb1;",
                methods = listOf(
                    DexMethodInfo("p", "()V", hasCode = true, accessFlags = 1),
                ),
            ),
            DexClassInfo(
                classDescriptor = "Lj\$/time/Instant;",
                methods = listOf(
                    DexMethodInfo("now", "()Lj\$/time/Instant;", hasCode = true, accessFlags = 1),
                ),
            ),
        )

        val merged = ArtProfileMerger.merge(
            upstreamProfileFile = upstreamProfile,
            mappingIndex = mappingIndex,
            dexClasses = dexClasses,
            defaultFlagsMask = ProfileFlags.parseMethodFlags("HPL"),
            startupFlagsMask = ProfileFlags.parseMethodFlags("HSPL"),
            includeLibraryProfiles = true,
            includeAbstractOrNativeMethods = false,
        )

        val expectedObf = """
            La1;
            HSPLa1;->a()V
            Landroidx/core/CoreClass;
            PLandroidx/core/CoreClass;->helper()V
            Lb1;
            HPLb1;->p()V
            """.trimIndent() + "\n"
        assertEquals(expectedObf, merged.obfuscatedHrf)

        assertTrue(merged.readableHrf.contains("Linfo/chikoski/pixelfray/MainActivity;"))
        assertTrue(merged.readableHrf.contains("HSPLinfo/chikoski/pixelfray/MainActivity;->onCreate()V"))
        assertTrue(merged.readableHrf.contains("HPLinfo/chikoski/pixelfray/Engine;->process()V"))
        assertFalse(merged.readableHrf.contains("nativeStub"))
        assertFalse(merged.readableHrf.contains("j\$/time/Instant"))

        assertEquals(1, merged.stats.libraryClassCount)
        assertEquals(2, merged.stats.libraryMethodCount)
        assertEquals(2, merged.stats.generatedClassCount)
        assertEquals(2, merged.stats.generatedMethodCount)
        assertEquals(1, merged.stats.startupMethodCount)
        assertEquals(3, merged.stats.totalClassCount)
        assertEquals(3, merged.stats.totalMethodCount)
    }

    @Test
    fun `continues cleanly when upstream profile file does not exist or includeLibraryProfiles is false`() {
        val mappingFile = tempFolder.newFile("mapping.txt")
        mappingFile.writeText("info.chikoski.pixelfray.Engine -> b1:\n")
        val missingUpstream = tempFolder.root.resolve("does-not-exist.txt")

        val filter = ProfileRulesFilter(
            includePackages = listOf("info.chikoski.pixelfray"),
            includeClasses = emptyList(),
            excludePackages = emptyList(),
            excludeClasses = emptyList(),
            startupPackages = emptyList(),
            startupClasses = emptyList(),
        )
        val mappingIndex = R8MappingParser.parse(mappingFile, filter)
        val dexClasses = listOf(
            DexClassInfo(
                classDescriptor = "Lb1;",
                methods = listOf(
                    DexMethodInfo("abstractRun", "()V", hasCode = false, accessFlags = 0x400),
                ),
            ),
        )

        val merged = ArtProfileMerger.merge(
            upstreamProfileFile = missingUpstream,
            mappingIndex = mappingIndex,
            dexClasses = dexClasses,
            defaultFlagsMask = ProfileFlags.parseMethodFlags("HPL"),
            startupFlagsMask = ProfileFlags.parseMethodFlags("HSPL"),
            includeLibraryProfiles = false,
            includeAbstractOrNativeMethods = true,
        )

        assertEquals("Lb1;\nHPLb1;->abstractRun()V\n", merged.obfuscatedHrf)
    }

    @Test
    fun `preserves array descriptor method lines from upstream library profiles`() {
        val mappingFile = tempFolder.newFile("mapping.txt")
        mappingFile.writeText("info.chikoski.pixelfray.Engine -> b1:\n")

        val upstreamProfile = tempFolder.newFile("upstream-baseline.txt")
        upstreamProfile.writeText(
            """
            HSP[Ljava/lang/String;->clone()Ljava/lang/Object;
            H[I;->clone()Ljava/lang/Object;
            """.trimIndent(),
        )

        val filter = ProfileRulesFilter(
            includePackages = listOf("info.chikoski.pixelfray"),
            includeClasses = emptyList(),
            excludePackages = emptyList(),
            excludeClasses = emptyList(),
            startupPackages = emptyList(),
            startupClasses = emptyList(),
        )
        val merged = ArtProfileMerger.merge(
            upstreamProfileFile = upstreamProfile,
            mappingIndex = R8MappingParser.parse(mappingFile, filter),
            dexClasses = emptyList(),
            defaultFlagsMask = ProfileFlags.parseMethodFlags("HPL"),
            startupFlagsMask = ProfileFlags.parseMethodFlags("HSPL"),
            includeLibraryProfiles = true,
            includeAbstractOrNativeMethods = false,
        )

        assertTrue(merged.obfuscatedHrf.contains("H[I;->clone()Ljava/lang/Object;"))
        assertTrue(merged.obfuscatedHrf.contains("HSP[Ljava/lang/String;->clone()Ljava/lang/Object;"))
        assertEquals(2, merged.stats.libraryMethodCount)
    }
}

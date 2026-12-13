package info.chikoski.r8baselineprofile

import org.gradle.testkit.runner.GradleRunner
import org.gradle.testkit.runner.TaskOutcome
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

class GenerateR8BaselineProfileTaskTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun `executes with missing upstream input, supports configuration cache, and hits build cache`() {
        val projectDir = tempFolder.newFolder("consumer")
        val dexDir = projectDir.resolve("dex").apply { mkdirs() }
        dexDir.resolve("classes.dex").writeBytes(buildSingleMethodDex("La1;", "run"))
        projectDir.resolve("mapping.txt").writeText(
            """
            info.chikoski.sample.MainActivity -> a1:
                1:2:void onCreate():10:10 -> run
            """.trimIndent(),
        )
        projectDir.resolve("settings.gradle.kts").writeText(
            """
            rootProject.name = "task-test"
            """.trimIndent(),
        )
        projectDir.resolve("build.gradle.kts").writeText(
            """
            import info.chikoski.r8baselineprofile.GenerateR8BaselineProfileTask

            plugins {
                id("info.chikoski.r8-baseline-profile")
            }

            tasks.register<GenerateR8BaselineProfileTask>("generateTestProfile") {
                inputArtProfile.set(layout.buildDirectory.file("missing-upstream.txt"))
                mappingFile.set(layout.projectDirectory.file("mapping.txt"))
                dexDirectories.from(layout.projectDirectory.dir("dex"))
                includePackages.set(listOf("info.chikoski.sample"))
                includeClasses.set(emptyList())
                excludePackages.set(emptyList())
                excludeClasses.set(emptyList())
                startupPackages.set(emptyList())
                startupClasses.set(listOf("info.chikoski.sample.MainActivity"))
                defaultMethodFlags.set("HPL")
                startupMethodFlags.set("HSPL")
                includeLibraryProfiles.set(true)
                includeAbstractOrNativeMethods.set(false)
                outputArtProfile.set(layout.buildDirectory.file("out/baseline-prof.txt"))
                readableProfileOutput.set(layout.buildDirectory.file("out/baseline-prof-readable.txt"))
            }
            """.trimIndent(),
        )

        val firstRun = GradleRunner.create()
            .withProjectDir(projectDir)
            .withPluginClasspath()
            .withArguments("generateTestProfile", "--configuration-cache", "--build-cache")
            .build()

        assertEquals(TaskOutcome.SUCCESS, firstRun.task(":generateTestProfile")?.outcome)
        val outFile = projectDir.resolve("build/out/baseline-prof.txt")
        val readableFile = projectDir.resolve("build/out/baseline-prof-readable.txt")
        assertEquals("La1;\nHSPLa1;->run()V\n", outFile.readText())
        assertTrue(readableFile.readText().contains("HSPLinfo/chikoski/sample/MainActivity;->onCreate()V"))

        // Second run reuses configuration cache and clean build hits build cache.
        projectDir.resolve("build/out").deleteRecursively()
        val cachedRun = GradleRunner.create()
            .withProjectDir(projectDir)
            .withPluginClasspath()
            .withArguments("generateTestProfile", "--configuration-cache", "--build-cache")
            .build()

        assertTrue(cachedRun.output.contains("Reusing configuration cache."))
        assertEquals(TaskOutcome.FROM_CACHE, cachedRun.task(":generateTestProfile")?.outcome)
        assertTrue(outFile.isFile)
    }

    @Test
    fun `respects enabled flag and default extension conventions`() {
        val projectDir = tempFolder.newFolder("extension-test")
        projectDir.resolve("settings.gradle.kts").writeText("rootProject.name = \"ext-test\"")
        projectDir.resolve("build.gradle.kts").writeText(
            """
            plugins {
                id("info.chikoski.r8-baseline-profile")
            }

            r8BaselineProfile {
                enabled.set(false)
            }

            tasks.register("verifyExtension") {
                val ext = r8BaselineProfile
                doLast {
                    check(!ext.enabled.get())
                    check(ext.defaultMethodFlags.get() == "HPL")
                    check(ext.startupMethodFlags.get() == "HSPL")
                    check(ext.includeLibraryProfiles.get())
                    check(!ext.includeAbstractOrNativeMethods.get())
                }
            }
            """.trimIndent(),
        )

        val result = GradleRunner.create()
            .withProjectDir(projectDir)
            .withPluginClasspath()
            .withArguments("verifyExtension")
            .build()

        assertEquals(TaskOutcome.SUCCESS, result.task(":verifyExtension")?.outcome)
        assertFalse(result.output.contains("FAILED"))
    }

    private fun buildSingleMethodDex(classDesc: String, methodName: String): ByteArray {
        val strings = listOf(classDesc, "V", methodName)
        val types = listOf(classDesc, "V")
        val headerSize = 112
        val stringIdsOff = headerSize
        val typeIdsOff = stringIdsOff + strings.size * 4
        val protoIdsOff = typeIdsOff + types.size * 4
        val methodIdsOff = protoIdsOff + 12
        val classDefsOff = methodIdsOff + 8
        val dataStart = classDefsOff + 32

        val dataOut = ByteArrayOutputStream()
        fun off(): Int = dataStart + dataOut.size()
        val stringOffs = IntArray(strings.size)
        for ((i, s) in strings.withIndex()) {
            stringOffs[i] = off()
            dataOut.write(s.length)
            dataOut.write(s.toByteArray(Charsets.UTF_8))
            dataOut.write(0)
        }
        val classDataOff = off()
        dataOut.write(0) // static fields
        dataOut.write(0) // instance fields
        dataOut.write(1) // direct methods
        dataOut.write(0) // virtual methods
        dataOut.write(0) // method_idx_diff = 0
        dataOut.write(1) // ACC_PUBLIC
        // code_off = 0x200 (2 bytes ULEB128: 0x80, 0x04)
        dataOut.write(0x80)
        dataOut.write(0x04)

        val dataBytes = dataOut.toByteArray()
        val buf = ByteBuffer.allocate(dataStart + dataBytes.size).order(ByteOrder.LITTLE_ENDIAN)
        buf.put("dex\n039\u0000".toByteArray(Charsets.US_ASCII))
        buf.putInt(0x20, dataStart + dataBytes.size)
        buf.putInt(0x24, headerSize)
        buf.putInt(0x28, 0x12345678)
        buf.putInt(0x38, strings.size)
        buf.putInt(0x3C, stringIdsOff)
        buf.putInt(0x40, types.size)
        buf.putInt(0x44, typeIdsOff)
        buf.putInt(0x48, 1)
        buf.putInt(0x4C, protoIdsOff)
        buf.putInt(0x58, 1)
        buf.putInt(0x5C, methodIdsOff)
        buf.putInt(0x60, 1)
        buf.putInt(0x64, classDefsOff)
        for ((i, o) in stringOffs.withIndex()) buf.putInt(stringIdsOff + i * 4, o)
        buf.putInt(typeIdsOff, 0)
        buf.putInt(typeIdsOff + 4, 1)
        buf.putInt(protoIdsOff, 1)
        buf.putInt(protoIdsOff + 4, 1)
        buf.putInt(protoIdsOff + 8, 0)
        buf.putShort(methodIdsOff, 0)
        buf.putShort(methodIdsOff + 2, 0)
        buf.putInt(methodIdsOff + 4, 2)
        buf.putInt(classDefsOff, 0)
        buf.putInt(classDefsOff + 24, classDataOff)
        buf.position(dataStart)
        buf.put(dataBytes)
        return buf.array()
    }
}

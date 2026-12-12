package info.chikoski.r8baselineprofile

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class R8MappingParserTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun `parses matched classes, skips removed classes, and tracks moved methods across merged classes`() {
        val mappingFile = tempFolder.newFile("mapping.txt")
        mappingFile.writeText(
            """
            # compiler: R8
            info.chikoski.pixelfray.RemovedHelper -> R8${'$'}${'$'}REMOVED${'$'}${'$'}CLASS${'$'}${'$'}1:
                1:5:void unused():10:10 -> a
            info.chikoski.pixelfray.MainActivity -> info.chikoski.pixelfray.MainActivity:
            # {"id":"sourceFile","fileName":"MainActivity.kt"}
                1:5:void <init>():12:12 -> <init>
                1:3:void androidx.activity.ComponentActivity.helper():40:40 -> onCreate
                1:3:void onCreate(android.os.Bundle):20 -> onCreate
                1:4:void com.unrelated.MergedLib.foreignStatic(int):55:55 -> x
            _COROUTINE._BOUNDARY -> kt1:
                1:8:void androidx.compose.runtime.Helper.noop():12:12 -> <clinit>
                1:4:void androidx.compose.runtime.InlineTarget.inner():10:10 -> O
                1:4:java.lang.Object info.chikoski.pixelfray.MediaStoreHelper.saveMp4Video(android.content.Context,java.io.File):71 -> O
                  # {"id":"com.android.tools.r8.residualsignature","signature":"(Landroid/content/Context;Ljava/io/File;)Ljava/lang/Object;"}
            info.chikoski.pixelfray.GlitchEngine -> mb0:
                1:10:void processFrame(info.chikoski.pixelfray.ExtractedFrame):88:88 -> a
                  # {"id":"com.android.tools.r8.residualsignature","signature":"(Lv20;)V"}
                1:5:int getWidth():12:12 -> b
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

        val index = R8MappingParser.parse(mappingFile, filter)

        assertNull(index.matchedHeaderClasses["LR8\$\$REMOVED\$\$CLASS\$\$1;"])
        assertNull(index.matchedHeaderClasses["Lkt1;"])
        assertEquals(
            MatchDecision.INCLUDED_STARTUP,
            index.matchedHeaderClasses["Linfo/chikoski/pixelfray/MainActivity;"]?.decision,
        )
        assertEquals(
            MatchDecision.INCLUDED_DEFAULT,
            index.matchedHeaderClasses["Lmb0;"]?.decision,
        )

        val onCreate = index.resolveMethod("Linfo/chikoski/pixelfray/MainActivity;", "onCreate", "(Landroid/os/Bundle;)V")
        assertNotNull(onCreate)
        assertEquals("info.chikoski.pixelfray.MainActivity", onCreate!!.originalClassName)
        assertEquals("onCreate", onCreate.originalMethodName)
        assertEquals(MatchDecision.INCLUDED_STARTUP, onCreate.decision)

        // Foreign method moved into MainActivity must be excluded.
        assertNull(index.resolveMethod("Linfo/chikoski/pixelfray/MainActivity;", "x", "(I)V"))

        // Method moved from MediaStoreHelper into _COROUTINE._BOUNDARY -> kt1 must be resolved.
        val movedMethod = index.resolveMethod("Lkt1;", "O", "(Landroid/content/Context;Ljava/io/File;)Ljava/lang/Object;")
        assertNotNull(movedMethod)
        assertEquals("info.chikoski.pixelfray.MediaStoreHelper", movedMethod!!.originalClassName)
        assertEquals("saveMp4Video", movedMethod.originalMethodName)
        assertEquals(MatchDecision.INCLUDED_DEFAULT, movedMethod.decision)

        // Unrelated method in kt1 must remain excluded.
        assertNull(index.resolveMethod("Lkt1;", "<clinit>", "()V"))

        // Residual signature disambiguation on GlitchEngine -> mb0.
        val engineMethod = index.resolveMethod("Lmb0;", "a", "(Lv20;)V")
        assertNotNull(engineMethod)
        assertEquals("info.chikoski.pixelfray.GlitchEngine", engineMethod!!.originalClassName)
        assertEquals("processFrame", engineMethod.originalMethodName)
    }

    @Test
    fun `handles method overloads with distinct residual signatures`() {
        val mappingFile = tempFolder.newFile("mapping.txt")
        mappingFile.writeText(
            """
            info.chikoski.pixelfray.Filter -> f1:
                1:2:void apply(int):10:10 -> a
                1:4:void apply(info.chikoski.pixelfray.Config):20:20 -> a
                  # {"id":"com.android.tools.r8.residualsignature","signature":"(Lc1;)V"}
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

        val index = R8MappingParser.parse(mappingFile, filter)
        assertEquals("apply", index.resolveMethod("Lf1;", "a", "(I)V")?.originalMethodName)
        assertEquals("apply", index.resolveMethod("Lf1;", "a", "(Lc1;)V")?.originalMethodName)
    }

    @Test
    fun `does not bleed residual signature across distinct overloads sharing obfuscated name`() {
        val mappingFile = tempFolder.newFile("mapping.txt")
        mappingFile.writeText(
            """
            info.chikoski.pixelfray.Target -> t1:
                1:5:void first(info.chikoski.pixelfray.Config):10:10 -> a
                  # {"id":"com.android.tools.r8.residualsignature","signature":"(Lc1;)V"}
                6:9:void first(info.chikoski.pixelfray.Config):15:15 -> a
                1:3:void second(int):20:20 -> a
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

        val index = R8MappingParser.parse(mappingFile, filter)
        assertEquals("first", index.resolveMethod("Lt1;", "a", "(Lc1;)V")?.originalMethodName)
        assertEquals("second", index.resolveMethod("Lt1;", "a", "(I)V")?.originalMethodName)
    }

    @Test
    fun `prevents fallback collision when foreign and included overloads share obfuscated name in merged class`() {
        val mappingFile = tempFolder.newFile("mapping.txt")
        mappingFile.writeText(
            """
            com.foreign.Container -> kt2:
                1:2:void info.chikoski.pixelfray.Helper.included(int):10:10 -> a
                1:2:void com.foreign.Other.excluded(java.lang.String):20:20 -> a
            com.foreign.Container2 -> kt3:
                1:2:void com.foreign.Other.excluded(java.lang.String):20:20 -> a
                1:2:void info.chikoski.pixelfray.Helper.included(int):10:10 -> a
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

        val index = R8MappingParser.parse(mappingFile, filter)
        assertEquals("included", index.resolveMethod("Lkt2;", "a", "(I)V")?.originalMethodName)
        assertNull(index.resolveMethod("Lkt2;", "a", "(Ljava/lang/String;)V"))
        assertNull(index.resolveMethod("Lkt2;", "a", "(Z)V"))

        assertEquals("included", index.resolveMethod("Lkt3;", "a", "(I)V")?.originalMethodName)
        assertNull(index.resolveMethod("Lkt3;", "a", "(Ljava/lang/String;)V"))
        assertNull(index.resolveMethod("Lkt3;", "a", "(Z)V"))
    }

    @Test
    fun `resolves unqualified simple class names and synthesized outer wrappers`() {
        val mappingFile = tempFolder.newFile("mapping.txt")
        mappingFile.writeText(
            """
            info.chikoski.pixelfray.FrameMaskCompositor -> fm0:
                24:42:void blendInPlace(byte[],info.chikoski.pixelfray.ForegroundMask):203:203 -> a
                24:42:void FrameMaskCompositor.blendInPlace(byte[],ForegroundMask):0 -> a
                  # {"id":"com.android.tools.r8.synthesized"}
                  # {"id":"com.android.tools.r8.residualsignature","signature":"([BLsl0;)V"}
                43:48:void blendInPlace(byte[],info.chikoski.pixelfray.ForegroundMask):208:208 -> a
                43:48:void FrameMaskCompositor.blendInPlace(byte[],ForegroundMask):0 -> a
            _COROUTINE._BOUNDARY -> fq2:
                5:14:void info.chikoski.pixelfray.pngglitch.wasm2kt.pngglitch.Core0FuncGroup_18.func_1466(int,info.chikoski.pixelfray.pngglitch.wasm2kt.pngglitch.Core0Instance):3:3 -> A
                5:14:void _BOUNDARY.func_1466(int,Core0Instance):0 -> A
                  # {"id":"com.android.tools.r8.synthesized"}
                  # {"id":"com.android.tools.r8.residualsignature","signature":"(ILk50;)V"}
                15:27:void info.chikoski.pixelfray.pngglitch.wasm2kt.pngglitch.Core0FuncGroup_18.func_1466(int,info.chikoski.pixelfray.pngglitch.wasm2kt.pngglitch.Core0Instance):10:10 -> A
                15:27:void _BOUNDARY.func_1466(int,Core0Instance):0 -> A
                1:3:void com.foreign.Other.excluded(int):10:10 -> z
                  # {"id":"com.android.tools.r8.residualsignature","signature":"(Lforeign;)V"}
            info.chikoski.pixelfray.MatchedWithForeign -> mw0:
                1:2:void com.foreign.Helper.moved(int):10:10 -> foreignMethod
                  # {"id":"com.android.tools.r8.residualsignature","signature":"(Lforeign;)V"}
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

        val index = R8MappingParser.parse(mappingFile, filter)

        val compositorMethod = index.resolveMethod("Lfm0;", "a", "([BLsl0;)V")
        assertNotNull(compositorMethod)
        assertEquals("info.chikoski.pixelfray.FrameMaskCompositor", compositorMethod!!.originalClassName)
        assertEquals("blendInPlace", compositorMethod.originalMethodName)

        val wasmMethod = index.resolveMethod("Lfq2;", "A", "(ILk50;)V")
        assertNotNull(wasmMethod)
        assertEquals(
            "info.chikoski.pixelfray.pngglitch.wasm2kt.pngglitch.Core0FuncGroup_18",
            wasmMethod!!.originalClassName,
        )
        assertEquals("func_1466", wasmMethod.originalMethodName)

        // Excluded foreign method inside matched header must not fall back to matched header class.
        assertNull(index.resolveMethod("Lmw0;", "foreignMethod", "(LdifferentObf;)V"))
    }
}

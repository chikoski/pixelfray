package info.chikoski.r8baselineprofile

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class ProfileRulesFilterTest {
    @Test
    fun `package matching respects dot boundaries and normalizes wildcard suffixes`() {
        val filter = ProfileRulesFilter(
            includePackages = listOf("info.chikoski.pixelfray.**", "wasm2kt.runtime.*"),
            includeClasses = emptyList(),
            excludePackages = emptyList(),
            excludeClasses = emptyList(),
            startupPackages = emptyList(),
            startupClasses = emptyList(),
        )

        assertEquals(MatchDecision.INCLUDED_DEFAULT, filter.evaluate("info.chikoski.pixelfray.MainActivity"))
        assertEquals(MatchDecision.INCLUDED_DEFAULT, filter.evaluate("info.chikoski.pixelfray.pngglitch.Core0Instance"))
        assertEquals(MatchDecision.INCLUDED_DEFAULT, filter.evaluate("wasm2kt.runtime.aot.LinearMemory"))
        assertEquals(MatchDecision.EXCLUDED, filter.evaluate("info.chikoski.pixelfray2.Other"))
        assertEquals(MatchDecision.EXCLUDED, filter.evaluate("io.github.wasm2kt.Plugin"))
    }

    @Test
    fun `class matching covers exact class and dollar inner or synthetic classes`() {
        val filter = ProfileRulesFilter(
            includePackages = emptyList(),
            includeClasses = listOf("com.google.mediapipe.tasks.core.CpuSelfieSegmenterGraph"),
            excludePackages = emptyList(),
            excludeClasses = emptyList(),
            startupPackages = emptyList(),
            startupClasses = emptyList(),
        )

        assertEquals(
            MatchDecision.INCLUDED_DEFAULT,
            filter.evaluate("com.google.mediapipe.tasks.core.CpuSelfieSegmenterGraph"),
        )
        assertEquals(
            MatchDecision.INCLUDED_DEFAULT,
            filter.evaluate("com.google.mediapipe.tasks.core.CpuSelfieSegmenterGraph\$Companion"),
        )
        assertEquals(
            MatchDecision.INCLUDED_DEFAULT,
            filter.evaluate("com.google.mediapipe.tasks.core.CpuSelfieSegmenterGraph$\$ExternalSyntheticLambda0"),
        )
        assertEquals(
            MatchDecision.EXCLUDED,
            filter.evaluate("com.google.mediapipe.tasks.core.CpuSelfieSegmenterGraphHelper"),
        )
    }

    @Test
    fun `exclude rules take precedence over include and startup rules`() {
        val filter = ProfileRulesFilter(
            includePackages = listOf("info.chikoski.pixelfray"),
            includeClasses = emptyList(),
            excludePackages = listOf("info.chikoski.pixelfray.debug"),
            excludeClasses = listOf("info.chikoski.pixelfray.UnusedHelper"),
            startupPackages = listOf("info.chikoski.pixelfray.debug"),
            startupClasses = listOf("info.chikoski.pixelfray.MainActivity", "info.chikoski.pixelfray.UnusedHelper"),
        )

        assertEquals(MatchDecision.EXCLUDED, filter.evaluate("info.chikoski.pixelfray.debug.DebugScreen"))
        assertEquals(MatchDecision.EXCLUDED, filter.evaluate("info.chikoski.pixelfray.UnusedHelper\$Companion"))
        assertEquals(MatchDecision.INCLUDED_STARTUP, filter.evaluate("info.chikoski.pixelfray.MainActivity"))
        assertEquals(MatchDecision.INCLUDED_STARTUP, filter.evaluate("info.chikoski.pixelfray.MainActivity$1"))
        assertEquals(MatchDecision.INCLUDED_DEFAULT, filter.evaluate("info.chikoski.pixelfray.FrameTrace"))
    }

    @Test
    fun `evaluate collection promotes to startup if any matched class is startup`() {
        val filter = ProfileRulesFilter(
            includePackages = listOf("info.chikoski.pixelfray"),
            includeClasses = emptyList(),
            excludePackages = emptyList(),
            excludeClasses = emptyList(),
            startupPackages = emptyList(),
            startupClasses = listOf("info.chikoski.pixelfray.MainActivity"),
        )

        assertEquals(
            MatchDecision.INCLUDED_STARTUP,
            filter.evaluate(listOf("info.chikoski.pixelfray.Other", "info.chikoski.pixelfray.MainActivity")),
        )
        assertEquals(
            MatchDecision.INCLUDED_DEFAULT,
            filter.evaluate(listOf("com.example.Unrelated", "info.chikoski.pixelfray.Other")),
        )
    }

    @Test
    fun `flag parsing and formatting normalizes canonical order and rejects invalid flags`() {
        assertEquals(ProfileFlags.HOT or ProfileFlags.POST_STARTUP, ProfileFlags.parseMethodFlags("HPL"))
        assertEquals(
            ProfileFlags.HOT or ProfileFlags.STARTUP or ProfileFlags.POST_STARTUP,
            ProfileFlags.parseMethodFlags("PSHL"),
        )
        assertEquals("HSP", ProfileFlags.formatMethodFlags(ProfileFlags.HOT or ProfileFlags.STARTUP or ProfileFlags.POST_STARTUP))
        assertEquals("HP", ProfileFlags.formatMethodFlags(ProfileFlags.HOT or ProfileFlags.POST_STARTUP))
        assertEquals("H", ProfileFlags.formatMethodFlags(ProfileFlags.HOT))

        assertThrows(IllegalArgumentException::class.java) { ProfileFlags.parseMethodFlags("") }
        assertThrows(IllegalArgumentException::class.java) { ProfileFlags.parseMethodFlags("L") }
        assertThrows(IllegalArgumentException::class.java) { ProfileFlags.parseMethodFlags("HXL") }
    }
}

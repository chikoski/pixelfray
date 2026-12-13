package info.chikoski.r8baselineprofile

internal enum class MatchDecision {
    EXCLUDED,
    INCLUDED_DEFAULT,
    INCLUDED_STARTUP,
}

internal object ProfileFlags {
    const val HOT: Int = 1
    const val STARTUP: Int = 2
    const val POST_STARTUP: Int = 4

    /**
     * Parses HRF method flags such as `HPL`, `HSPL`, `HP`, or `HSP` into a bitmask.
     */
    fun parseMethodFlags(raw: String): Int {
        val trimmed = raw.trim()
        require(trimmed.isNotEmpty()) { "Method flags must not be empty" }
        val withoutTrailingL = if (trimmed.endsWith('L')) trimmed.dropLast(1) else trimmed
        require(withoutTrailingL.isNotEmpty()) { "Method flags '$raw' must contain at least one of H, S, P" }
        var mask = 0
        for (ch in withoutTrailingL) {
            mask = when (ch) {
                'H' -> mask or HOT
                'S' -> mask or STARTUP
                'P' -> mask or POST_STARTUP
                else -> throw IllegalArgumentException(
                    "Invalid HRF method flag '$ch' in '$raw'. Expected H, S, P with optional trailing L."
                )
            }
        }
        return mask
    }

    /**
     * Formats a flag bitmask in canonical HRF prefix order (`H`, `S`, `P`).
     */
    fun formatMethodFlags(mask: Int): String {
        require(mask != 0) { "HRF method flag mask must be non-zero" }
        return buildString(3) {
            if ((mask and HOT) != 0) append('H')
            if ((mask and STARTUP) != 0) append('S')
            if ((mask and POST_STARTUP) != 0) append('P')
        }
    }
}

/**
 * Evaluates original JVM class names against include, exclude, and startup rules.
 */
internal class ProfileRulesFilter(
    includePackages: List<String>,
    includeClasses: List<String>,
    excludePackages: List<String>,
    excludeClasses: List<String>,
    startupPackages: List<String>,
    startupClasses: List<String>,
) {
    private val normalizedIncludePackages: List<String> = normalizePackages(includePackages)
    private val normalizedIncludeClasses: List<String> = normalizeClasses(includeClasses)
    private val normalizedExcludePackages: List<String> = normalizePackages(excludePackages)
    private val normalizedExcludeClasses: List<String> = normalizeClasses(excludeClasses)
    private val normalizedStartupPackages: List<String> = normalizePackages(startupPackages)
    private val normalizedStartupClasses: List<String> = normalizeClasses(startupClasses)

    fun evaluate(originalClassName: String): MatchDecision {
        val included = matchesPackageOrClass(originalClassName, normalizedIncludePackages, normalizedIncludeClasses)
        if (!included) return MatchDecision.EXCLUDED
        val excluded = matchesPackageOrClass(originalClassName, normalizedExcludePackages, normalizedExcludeClasses)
        if (excluded) return MatchDecision.EXCLUDED
        val isStartup = matchesPackageOrClass(originalClassName, normalizedStartupPackages, normalizedStartupClasses)
        return if (isStartup) MatchDecision.INCLUDED_STARTUP else MatchDecision.INCLUDED_DEFAULT
    }

    fun evaluate(originalClassNames: Collection<String>): MatchDecision {
        var result = MatchDecision.EXCLUDED
        for (name in originalClassNames) {
            when (evaluate(name)) {
                MatchDecision.INCLUDED_STARTUP -> return MatchDecision.INCLUDED_STARTUP
                MatchDecision.INCLUDED_DEFAULT -> result = MatchDecision.INCLUDED_DEFAULT
                MatchDecision.EXCLUDED -> Unit
            }
        }
        return result
    }

    companion object {
        fun descriptorToClassName(descriptor: String): String {
            if (descriptor.startsWith("L") && descriptor.endsWith(";") && descriptor.length > 2) {
                return descriptor.substring(1, descriptor.length - 1).replace('/', '.')
            }
            return descriptor.replace('/', '.')
        }

        fun classNameToDescriptor(className: String): String =
            "L${className.replace('.', '/')};"

        private fun normalizePackages(raw: List<String>): List<String> =
            raw.asSequence()
                .map { it.trim().removeSuffix(".**").removeSuffix(".*").removeSuffix(".") }
                .filter { it.isNotEmpty() }
                .distinct()
                .toList()

        private fun normalizeClasses(raw: List<String>): List<String> =
            raw.asSequence()
                .map { descriptorToClassName(it.trim()) }
                .filter { it.isNotEmpty() }
                .distinct()
                .toList()

        private fun matchesPackageOrClass(
            className: String,
            packages: List<String>,
            classes: List<String>,
        ): Boolean {
            for (pkg in packages) {
                if (className.startsWith(pkg) && className.length > pkg.length && className[pkg.length] == '.') {
                    return true
                }
            }
            for (cls in classes) {
                if (className == cls) return true
                if (className.startsWith(cls) && className.length > cls.length && className[cls.length] == '$') {
                    return true
                }
            }
            return false
        }
    }
}
